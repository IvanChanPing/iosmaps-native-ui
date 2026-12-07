package com.iosmaps.rea

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.os.Process
import androidx.lifecycle.AndroidViewModel
import com.google.android.libraries.navigation.ArrivalEvent
import com.google.android.libraries.navigation.NavigationApi
import com.google.android.libraries.navigation.Navigator
import com.google.android.libraries.navigation.RoutingOptions
import com.google.android.libraries.navigation.Waypoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Purpose: retain GO's value-only destination, mode and selected token across recreation.
 * Invocation: Directions GO -> MainActivity.startNavigation (same-screen nav, user 2026-12-01). Contract: no Intent/View/list alias retained; unknown mode stays unknown,
 * empty stop IDs use matching copied latitude/longitude entries; place IDs ignore coordinate entries.
 * never implicitly Drive. Opaque token must not be logged. Verification: source review; runtime pending. */
internal data class NavigationRequest(
    val placeId: String?, val name: String, val lat: Double, val lon: Double,
    val hasCoordinates: Boolean, val stopIds: List<String>, val stopNames: List<String>,
    val mode: TravelMode?, val routeToken: String?,
    val stopLats: List<Double>, val stopLons: List<Double>,
    val avoidTolls: Boolean = false, val avoidHighways: Boolean = false, // Directions Avoid pill (token path already encodes them)
) {
    companion object {
        /** Same validation the old Intent hand-off did: coordinates count only when finite and in range;
         * blank tokens are dropped; stop lists stay empty unless GO had more than one destination stop. */
        fun forGo(placeId: String?, name: String, coordinates: Pair<Double, Double>?, mode: TravelMode, routeToken: String?,
                  stopIds: List<String>, stopNames: List<String>, stopLats: List<Double>, stopLons: List<Double>,
                  avoidTolls: Boolean = false, avoidHighways: Boolean = false): NavigationRequest {
            val lat = coordinates?.first ?: Double.NaN
            val lon = coordinates?.second ?: Double.NaN
            return NavigationRequest(placeId, name, lat, lon,
                coordinates != null && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0,
                stopIds, stopNames, mode, routeToken?.takeIf { it.isNotBlank() }, stopLats, stopLons, avoidTolls, avoidHighways)
        }
    }
}

internal enum class NavigationRecovery { None, Initialize, Route, Permission, AppSettings, LocationSettings }
internal sealed interface NavigationUi {
    data object Idle : NavigationUi // no trip: the shared map is in browse mode
    data class Loading(val message: String) : NavigationUi
    data class Error(val message: String, val recovery: NavigationRecovery, val label: String? = null) : NavigationUi
    data object Guiding : NavigationUi
}

/**
 * Purpose: retain one navigation trip, async work and recovery state across Activity recreation.
 * Invocation: MainActivity obtains this through ViewModelProvider; SDK callbacks update StateFlow on the UI thread.
 * Contract: only Application context is retained. Activity is a transient getNavigator argument for terms.
 * The process-wide owner lease reflects the SDK singleton: a new explicit trip supersedes the old lease;
 * old callbacks and old onCleared cannot stop/clear/cleanup the newer trip. Config recreation keeps the same
 * ViewModel, navigator, listeners and route calculation. Explicit finish invalidates callbacks; final
 * onCleared stops guidance, clears destinations and cleans up only while holding the lease.
 * Visual: C10a recovery/guidance state is rebound unchanged to the recreated screen.
 * Verification: SDK/lifecycle/dependency contracts and source/syntax review; real recreation/handoff pending.
 */
internal class NavigationSession(application: Application) : AndroidViewModel(application) {
    private val state = MutableStateFlow<NavigationUi>(NavigationUi.Idle)
    val ui = state.asStateFlow()
    private var request: NavigationRequest? = null
    private var navigator: Navigator? = null
    private var generation = 0L
    private var closing = false
    private var cleared = false
    private var permissionPending = false
    private var skipToken = false // set when the token route failed: retry this trip by place/coordinates
    var busy = false; private set
    var initializing = false; private set
    var returningFromSettings = false
    val hasNavigator: Boolean get() = owner === this && navigator != null
    /** The live Navigator while this session owns it (for the nav footer card's ETA readout), else null. */
    val activeNavigator: Navigator? get() = if (owner === this) navigator else null

    /** Purpose: bind one trip at a time. Invocation: MainActivity.startNavigation (GO).
     * Contract: a live trip cannot be replaced; endTrip() frees the slot for the next GO on the same map.
     * Verification: caller/source review; process-recreation acceptance pending. */
    fun bindRequest(value: NavigationRequest): Boolean {
        DiagLog.post("DBG/nav bindRequest existing=${request != null} mode=${value.mode?.name} placeId=${value.placeId != null} coords=${value.hasCoordinates} stops=${value.stopIds.size} tokenLen=${value.routeToken?.length ?: 0}")
        if (request != null) return false
        request = value; skipToken = false
        claimOwnership()
        return true
    }

    private fun hasFineLocation() =
        getApplication<Application>().checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun current(g: Long) = !closing && !cleared && owner === this && generation == g

    /** Purpose: publish loading and create the sole current request identity.
     * Invocation: permission/init/route starts on UI thread. Contract: callbacks capture this generation.
     * Verification: all result paths inspected; real callback ordering pending. */
    private fun beginRequest(message: String): Long {
        generation++; busy = true
        state.value = NavigationUi.Loading(message)
        return generation
    }

    // Permission handoff: ActivityResult owns the prompt; retained busy/loading survives host recreation.
    // Only a still-owned pending result releases busy; superseded permission replies cannot reclaim a trip.
    fun permissionRequested() { permissionPending = true; beginRequest("Waiting for precise location permission…") }
    fun permissionFinished(): Boolean {
        if (!permissionPending || closing || cleared || owner !== this) return false
        permissionPending = false; busy = false
        return true
    }
    fun permissionDenied(canAskAgain: Boolean) {
        generation++
        fail("Precise location permission is needed for navigation.",
            if (canAskAgain) NavigationRecovery.Permission else NavigationRecovery.AppSettings)
    }

    /** Purpose: acquire/reacquire through the current UI host without retaining it.
     * Invocation: explicit GO, permission continuation, recovery or recreation of an in-flight request.
     * Contract: GO reuses the process singleton acquired by idle prewarm; only explicit trip work
     * publishes Loading, routes or starts guidance. The host chooses nonfollowing browse mode first.
     * Contract: recreation only replaces an in-flight acquisition, never an in-flight route/guidance.
     * Stale ready callbacks release resources only if no session owns the SDK singleton.
     * Verification: SDK callback and owner paths reviewed; terms-dialog recreation pending. */
    fun initialize(activity: Activity, replacePendingInitialization: Boolean = false) {
        if (!Slice1Deferred.navigation) return // TODO(slice 5): native navigation owns acquisition/routing.
        DiagLog.post("DBG/nav initialize closing=$closing cleared=$cleared finishing=${activity.isFinishing} busy=$busy initializing=$initializing replace=$replacePendingInitialization fine=${hasFineLocation()} owner=${if (owner === this) "this" else if (owner == null) "null" else "other"} hasNav=${navigator != null}")
        if (closing || cleared || activity.isFinishing || activity.isDestroyed ||
            (busy && !(replacePendingInitialization && initializing))) { DiagLog.post("DBG/nav initialize -> early return (gate)"); return }
        if (!hasFineLocation()) {
            permissionDenied(activity.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION))
            return
        }
        claimOwnership()
        val g = beginRequest("Preparing navigation…")
        initializing = true
        DiagLog.post("DBG/nav getNavigator call g=$g sdk=${NavigationApi.getNavSDKVersion()} env=${dbgEnv()}")
        val dbgT = android.os.SystemClock.elapsedRealtimeNanos() // DBG/frame
        NavigationApi.getNavigator(activity, object : NavigationApi.NavigatorListener {
            override fun onNavigatorReady(nav: Navigator) {
                DiagLog.post("DBG/nav onNavigatorReady g=$g gen=$generation current=${current(g)} owner=${if (owner === this@NavigationSession) "this" else if (owner == null) "null" else "other"} sameNav=${nav === navigator} guiding=${nav.isGuidanceRunning}")
                if (!current(g)) {
                    if (owner == null) releaseNavigator(nav)
                    return
                }
                FrameTrace.mark("onNavigatorReady after ${(android.os.SystemClock.elapsedRealtimeNanos() - dbgT) / 1_000_000}ms") // DBG/frame
                busy = false; initializing = false
                navigator?.removeArrivalListener(arrival)
                navigator = nav
                nav.addArrivalListener(arrival)
                DiagLog.post("nav navigator ready")
                route()
            }
            override fun onError(code: Int) {
                DiagLog.post("DBG/nav getNavigator onError code=$code current=${current(g)}")
                if (!current(g)) return
                DiagLog.post("nav navigator error code=$code")
                when (code) {
                    NavigationApi.ErrorCode.NOT_AUTHORIZED -> fail("Navigation isn't authorized for this app. Its Navigation SDK setup needs attention.")
                    NavigationApi.ErrorCode.TERMS_NOT_ACCEPTED -> fail("Accept the navigation terms to continue.", NavigationRecovery.Initialize, "Review terms")
                    NavigationApi.ErrorCode.LOCATION_PERMISSION_MISSING -> permissionDenied(true)
                    else -> fail("Navigation unavailable (code $code)", NavigationRecovery.Initialize)
                }
            }
        })
        FrameTrace.mark("getNavigator() returned after ${(android.os.SystemClock.elapsedRealtimeNanos() - dbgT) / 1_000_000}ms (main thread)") // DBG/frame
    }

    private var prewarmed = false
    /** Purpose: acquire the engine before GO without changing trip/UI state.
     * Invocation: MainActivity's continuous interaction-idle gate, after nonfollowing browse setup.
     * Contract: asynchronous Application overload never prompts; requires accepted terms and fine
     * location, no request and no competing owner. Ready results retain the existing session lease;
     * GO may race the callback and owns its own acquisition. Final disposal releases an unowned result.
     * Visual: no Loading, navigation chrome, route or camera operation is published by warm-up.
     * Verification: singleton/API and callback ownership reviewed; device latency/visual acceptance pending. */
    fun prewarm() {
        if (!Slice1Deferred.navigation) return // TODO(slice 5): native navigation owns acquisition/routing.
        if (prewarmed || closing || cleared || busy || request != null || navigator != null || (owner != null && owner !== this)) return
        val app = getApplication<Application>()
        val terms = NavigationApi.areTermsAccepted(app)
        if (!hasFineLocation() || !terms) { DiagLog.post("nav prewarm skipped fine=${hasFineLocation()} terms=$terms"); return }
        prewarmed = true
        val t0 = android.os.SystemClock.elapsedRealtime()
        NavigationApi.getNavigator(app, object : NavigationApi.NavigatorListener {
            override fun onNavigatorReady(nav: Navigator) {
                val readyStarted = android.os.SystemClock.elapsedRealtimeNanos()
                val idle = !closing && !cleared && request == null && navigator == null && owner == null
                DiagLog.post("nav prewarm ready after ${android.os.SystemClock.elapsedRealtime() - t0}ms keep=$idle")
                if (idle) { claimOwnership(); navigator = nav }
                else if (cleared && owner == null) releaseNavigator(nav)
                DiagLog.post("perf: nav prewarm ready wall=${android.os.SystemClock.elapsedRealtime() - t0}ms callback=${(android.os.SystemClock.elapsedRealtimeNanos() - readyStarted) / 1e6}ms keep=$idle")
            }
            override fun onError(code: Int) {
                DiagLog.post("nav prewarm error code=$code")
                prewarmed = false
            }
        })
        DiagLog.post("perf: nav prewarm getNavigator call=${android.os.SystemClock.elapsedRealtime() - t0}ms main=${android.os.Looper.myLooper() == android.os.Looper.getMainLooper()}")
        DiagLog.post("nav prewarm requested (browse nonfollowing)")
    }

    /** Purpose: transfer the singleton lease for idle warm-up, a newly bound explicit trip or recovery.
     * Contract: old listener/work is invalidated before installing the new owner; the existing Navigator
     * transfers with the lease, so permission/terms loading does not stop a working trip or orphan cleanup.
     * Verification: source ordering and all SDK call sites audited; concurrent-screen acceptance pending. */
    private fun claimOwnership() {
        DiagLog.post("DBG/nav claimOwnership ownerIsThis=${owner === this} ownerNull=${owner == null}")
        if (owner !== this) {
            val inherited = owner?.relinquish()
            owner = this
            navigator = inherited
            lastCleanedNavigator = null
        }
    }

    /** Purpose: end this trip's control when a newer explicit trip claims the singleton.
     * Invocation: claimOwnership on the new session, before installing its lease.
     * Contract: invalidate callbacks and remove only this listener; transfer the instance without stopping,
     * clearing or cleaning it. The new owner either routes or releases it at final exit.
     * Verification: ordered source audit; rapid multi-host handoff pending. */
    private fun relinquish(): Navigator? {
        generation++; busy = false; initializing = false
        permissionPending = false; returningFromSettings = false
        val inherited = navigator
        inherited?.removeArrivalListener(arrival)
        navigator = null
        fail("Another navigation trip was opened. Retry to use this destination again.", NavigationRecovery.Initialize)
        return inherited
    }

    /** Purpose: calculate the retained ordered destination request without any Activity-bound callback.
     * Invocation: navigator ready or explicit Retry. Contract: generation+owner gates every result; only
     * WAYPOINT_ERROR may fall back once to explicitly supplied valid coordinates, retaining travel mode.
     * Drive uses the selected token (including its stops); only confirmed token application auto-starts.
     * Every OK route starts guidance directly (no app-made review step). Unsupported modes never default to Drive.
     * Ordered stops include coordinate-based Your Location rows; absent/invalid coordinates cannot be skipped.
     * Verification: SDK8.1 token/options signatures and primary docs; SDK/network acceptance pending. */
    fun route() {
        if (!Slice1Deferred.navigation) return // TODO(slice 5): native navigation owns acquisition/routing.
        DiagLog.post("DBG/nav route entry closing=$closing cleared=$cleared busy=$busy ownerIsThis=${owner === this} hasNav=${navigator != null} skipToken=$skipToken mode=${request?.mode?.name} tokenLen=${request?.routeToken?.length ?: 0} placeId=${request?.placeId != null} env=${dbgEnv()}")
        if (closing || cleared || busy) { DiagLog.post("DBG/nav route -> early return (gate)"); return }
        val nav = navigator
        if (owner !== this || nav == null) {
            fail("Navigation is not ready.", NavigationRecovery.Initialize); return
        }
        if (!hasFineLocation()) { permissionDenied(true); return }
        val destination = request ?: run { fail("No navigation destination was supplied."); return }
        val mode = destination.mode
        val travelMode = when (mode) {
            TravelMode.Drive -> RoutingOptions.TravelMode.DRIVING
            TravelMode.Walk -> RoutingOptions.TravelMode.WALKING
            TravelMode.Cycle -> RoutingOptions.TravelMode.CYCLING
            else -> { fail("Turn-by-turn navigation isn't available for this travel mode."); return }
        }
        val g = beginRequest("Finding route…")
        if (destination.mode == TravelMode.Drive && destination.routeToken != null && !skipToken) {
            DiagLog.post("DBG/nav route -> setDestinationsWithToken g=$g")
            val dbgT = android.os.SystemClock.elapsedRealtimeNanos() // DBG/frame
            nav.setDestinationsWithToken(destination.routeToken) { result ->
                DiagLog.post("DBG/nav token callback g=$g current=${current(g)} status=${result.routeStatus} exec=${result.routeTokenExecutionDetails?.tokenExecutionStatus} thread=${Thread.currentThread().name}")
                if (!current(g)) dbgDumpLogcat("token-stale")
                if (current(g)) {
                    if (result.routeStatus != Navigator.RouteStatus.OK) dbgDumpLogcat("token-${result.routeStatus}")
                    DiagLog.post("nav token route status=${result.routeStatus} token=${result.routeTokenExecutionDetails?.tokenExecutionStatus}")
                    if (result.routeStatus != Navigator.RouteStatus.OK) {
                        // Token route failed -> same trip through the SDK's plain setDestination(s) path (Google API, no app UI).
                        DiagLog.post("nav token route failed status=${result.routeStatus} -> retry without token")
                        skipToken = true; busy = false; route()
                    } else startGuidance(nav) // token not applied -> SDK's own best route (Google docs: "retrieves the best matching route")
                }
            }
            FrameTrace.mark("setDestinationsWithToken() returned after ${(android.os.SystemClock.elapsedRealtimeNanos() - dbgT) / 1_000_000}ms (main thread)") // DBG/frame
            return
        }
        val options = RoutingOptions().travelMode(travelMode)
        if (travelMode == RoutingOptions.TravelMode.DRIVING) options.avoidTolls(destination.avoidTolls).avoidHighways(destination.avoidHighways)
        val placeId = destination.placeId
        val name = destination.name
        if (placeId == null && !destination.hasCoordinates) { fail("This destination has no usable location."); return }
        val waypoint = try {
            if (placeId != null) Waypoint.builder().setPlaceIdString(placeId).setTitle(name).build()
            else Waypoint.builder().setLatLng(destination.lat, destination.lon).setTitle(name).build()
        } catch (e: Exception) {
            DiagLog.post("nav waypoint failed ${e.javaClass.simpleName} ${e.message}")
            fail("Can't route to this place"); return
        }
        if (destination.stopIds.size > 1) {
            val waypoints = try {
                destination.stopIds.mapIndexed { i, id ->
                    val builder = Waypoint.builder().setTitle(destination.stopNames.getOrNull(i).orEmpty())
                    if (id.isNotEmpty()) builder.setPlaceIdString(id).build()
                    else {
                        val lat = destination.stopLats.getOrNull(i) ?: Double.NaN
                        val lon = destination.stopLons.getOrNull(i) ?: Double.NaN
                        require(lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) { "Stop has no usable coordinates" }
                        builder.setLatLng(lat, lon).build()
                    }
                }
            } catch (e: Exception) {
                DiagLog.post("nav stops waypoint failed ${e.javaClass.simpleName} ${e.message}")
                fail("Can't route to these stops"); return
            }
            DiagLog.post("nav set destinations n=${waypoints.size}")
            nav.setDestinations(waypoints, options).setOnResultListener { status ->
                if (!current(g)) return@setOnResultListener
                DiagLog.post("nav route status=$status stops=${waypoints.size}")
                if (status == Navigator.RouteStatus.OK) startGuidance(nav) else routeFailed(status)
            }
            return
        }
        DiagLog.post("nav set destination byPlaceId=${placeId != null}")
        DiagLog.post("DBG/nav route -> setDestination g=$g mode=${mode?.name} byPlaceId=${placeId != null} coords=${destination.hasCoordinates}")
        nav.setDestination(waypoint, options).setOnResultListener initial@{ status ->
            if (!current(g)) return@initial
            DiagLog.post("nav route status=$status byPlaceId=${placeId != null}")
            when {
                status == Navigator.RouteStatus.OK -> startGuidance(nav)
                placeId != null && destination.hasCoordinates && status?.name == "WAYPOINT_ERROR" -> {
                    val byLatLng = Waypoint.builder().setLatLng(destination.lat, destination.lon).setTitle(name).build()
                    nav.setDestination(byLatLng, options).setOnResultListener fallback@{ result ->
                        if (!current(g)) return@fallback
                        DiagLog.post("nav route status=$result byPlaceId=false (retry)")
                        if (result == Navigator.RouteStatus.OK) startGuidance(nav) else routeFailed(result)
                    }
                }
                else -> routeFailed(status)
            }
        }
    }

    /** Purpose: start the accepted current route and publish guidance UI.
     * Invocation: any OK route result (user 2026-12-01: Google-built UI only, no app-made review panel; GO = start). Contract: no Activity/UI references.
     * Verification: all callers guarded; SDK guidance acceptance pending. */
    private fun startGuidance(nav: Navigator) {
        nav.startGuidance()
        busy = false; initializing = false; state.value = NavigationUi.Guiding
        DiagLog.post("nav guidance started")
    }

    private val arrival = Navigator.ArrivalListener { e: ArrivalEvent ->
        if (!closing && !cleared && owner === this) {
            DiagLog.post("nav arrival final=${e.isFinalDestination}")
            if (e.isFinalDestination) navigator?.stopGuidance()
        }
    }

    /** Purpose: retain C10a's status-specific recovery without diagnosing NETWORK_ERROR.
     * Invocation: current route result. Contract: settings/permission/invalid-destination/quota stay distinct.
     * Verification: RouteStatus contract and moved branches reviewed; live failures pending. */
    private fun routeFailed(status: Navigator.RouteStatus?) {
        DiagLog.post("DBG/nav routeFailed status=$status env=${dbgEnv()}"); dbgDumpLogcat("routeFailed-$status")
        DiagLog.post("nav route failed status=$status hasToken=${request?.routeToken != null} mode=${request?.mode?.name}")
        dumpOwnLogcat()
        when (status?.name) {
            "LOCATION_DISABLED" -> fail("Turn on device location to calculate a route.", NavigationRecovery.LocationSettings)
            "LOCATION_UNKNOWN" -> fail("Your location isn't available yet. Try again when a location fix is available.", NavigationRecovery.Route)
            "QUOTA_CHECK_FAILED" -> fail("The navigation service quota is unavailable. The app's service setup needs attention.")
            "WAYPOINT_ERROR", "DUPLICATE_WAYPOINTS_ERROR" -> fail("These destinations couldn't be used for navigation ($status).")
            else -> fail("Couldn't calculate a route ($status).", NavigationRecovery.Route)
        }
    }

    /** Purpose: publish persistent recovery state to any current/recreated host.
     * Invocation: SDK errors or Activity UI-recovery failure. Contract: closed sessions reject publication;
     * no finish, Navigator teardown or automatic retry occurs here. Verification: source review, UI pending. */
    fun fail(message: String, next: NavigationRecovery = NavigationRecovery.None, label: String? = null) {
        DiagLog.post("DBG/nav fail msg='$message' next=$next closing=$closing cleared=$cleared")
        if (closing || cleared) return
        busy = false; initializing = false
        state.value = NavigationUi.Error(message, next, label)
    }

    /** Existing bounded own-process warning upload, moved unchanged from the Activity; no user repro ask. */
    private fun dumpOwnLogcat() {
        Thread {
            runCatching {
                val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "600", "--pid=${Process.myPid()}", "*:W"))
                // keep message lines (exception headlines / "Caused by"), drop "at ..." stack frames that hid them
                val lines = p.inputStream.bufferedReader().readLines()
                    .filterNot { it.contains("DiagLog") || it.substringAfter(": ", "").trimStart().startsWith("at ") }.takeLast(40)
                DiagLog.post("nav logcat lines=${lines.size}")
                lines.forEach { DiagLog.post("nav logcat ${it.take(280)}") }
            }.onFailure { DiagLog.post("nav logcat failed ${it.javaClass.simpleName} ${it.message}") }
        }.start()
    }

    /** Purpose: end the trip in place so the same map returns to browsing and a later GO can start a new trip.
     * Invocation: MainActivity End button / Back / Close. Contract: invalidates pending callbacks (generation),
     * stops guidance and clears destinations on the held navigator but keeps it and the lease for reuse;
     * final cleanup stays in onCleared. Verification: source review + compile; device run pending. */
    fun endTrip() {
        generation++; busy = false; initializing = false
        permissionPending = false; returningFromSettings = false
        // X tap: SDK stop runs one main-loop turn later so the tap frame only swaps the UI (trace: teardown in the tap frame = 92 ms frame)
        if (owner === this) navigator?.let { n -> val g = generation; android.os.Handler(android.os.Looper.getMainLooper()).post { DiagLog.post("DBG/exit stopGuidance run=${g == generation}"); if (g == generation) { n.stopGuidance(); n.clearDestinations() }; DiagLog.post("DBG/exit stopGuidance done") } }
        request = null; skipToken = false
        state.value = NavigationUi.Idle
        DiagLog.post("nav trip ended")
    }

    /** Purpose: final trip cleanup, distinct from Activity recreation.
     * Invocation: ViewModelStore permanent disposal. Contract: an older session never cleans a newer lease.
     * Verification: source ordering reviewed; real recreation/end-session acceptance pending. */
    override fun onCleared() {
        cleared = true; generation++; busy = false; initializing = false
        permissionPending = false; returningFromSettings = false
        navigator?.removeArrivalListener(arrival)
        if (owner === this) {
            owner = null
            navigator?.let(::releaseNavigator)
            DiagLog.post("nav closed")
        }
        navigator = null
        super.onCleared()
    }

    /** DBG/nav (debug session 2026-12-01, strip after): network + location snapshot at the moment of the call. */
    private fun dbgEnv(): String = runCatching {
        val app = getApplication<Application>()
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = if (caps == null) "none" else "inet=${caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)} validated=${caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)} wifi=${caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)} cell=${caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)} vpn=${caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)}"
        val lm = app.getSystemService(android.location.LocationManager::class.java)
        @Suppress("MissingPermission")
        val last = if (hasFineLocation()) lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time } else null
        val loc = if (last == null) "noFix" else "fix=${last.provider} ageS=${(System.currentTimeMillis() - last.time) / 1000} acc=${last.accuracy}"
        "[$net gpsOn=${lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)} $loc]"
    }.getOrElse { "[envErr ${it.javaClass.simpleName}]" }

    /** DBG/nav: own-process logcat (Info+, last 400 lines) so the Navigation SDK's own failure reason reaches the box. */
    private fun dbgDumpLogcat(why: String) {
        Thread {
            runCatching {
                val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "400", "--pid=${Process.myPid()}", "*:I"))
                val lines = p.inputStream.bufferedReader().readLines()
                    .filterNot { it.contains("DiagLog") || it.contains("SchedAssist") || it.contains("VRI[") }.takeLast(150)
                DiagLog.post("DBG/nav logcat[$why] lines=${lines.size}")
                lines.forEach { DiagLog.post("DBG/nav lc ${it.take(290)}") }
            }.onFailure { DiagLog.post("DBG/nav logcat failed ${it.javaClass.simpleName} ${it.message}") }
        }.start()
    }

    private companion object {
        // UI-thread-only lease for the SDK's documented process singleton.
        var owner: NavigationSession? = null
        var lastCleanedNavigator: Navigator? = null
        /** Purpose: release final unowned SDK state once per acquired navigator identity.
         * Invocation: current owner's onCleared or a late ready callback with no owner.
         * Contract: callers prove no newer lease; UI-thread stop then clear then cleanup; duplicate late
         * callbacks cannot repeat cleanup. Verification: call-site/source review; SDK lifecycle pending. */
        fun releaseNavigator(nav: Navigator) {
            if (lastCleanedNavigator === nav) return
            nav.stopGuidance(); nav.clearDestinations(); nav.cleanup()
            lastCleanedNavigator = nav
        }
    }
}
