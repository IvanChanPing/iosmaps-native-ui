package com.iosmaps.rea

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.lifecycle.ViewModelProvider
import com.google.android.libraries.navigation.NavigationApi
import com.google.android.libraries.navigation.NavigationView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt
import androidx.core.content.ContextCompat
import com.iosmaps.rea.Slice1CameraUpdates as CameraUpdateFactory
import com.iosmaps.renderer.demo.NativeMapHost
import com.iosmaps.renderer.demo.NativeMarkerLayer.Marker as NativeMarker
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.BitmapDescriptor
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.Polyline
import com.google.android.gms.maps.model.PolylineOptions
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.layout
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.viewinterop.AndroidView

/**
 * MainActivity — iOS Maps prototype home screen (launcher label "Maps").
 *
 * Slice 1b: the full-bleed browse surface is one NativeMapHost. NativeSlice1Map delegates camera,
 * projection, padding, listeners and location centering to it; Compose retains the existing chrome.
 * Slice 2b: result/marked/favourite/Home/Work pins use native markers. TODO(slice 2): POI clicks and location artwork.
 * TODO(slice 3): route lines and time labels.
 * TODO(slice 4): map modes/styles/traffic/colour scheme and glass snapshots.
 * TODO(slice 5): native turn-by-turn UI/session. SDK implementations remain behind explicit guards;
 * GO reports that deferral and does not create Google navigation or hide the browse screen.
 *
 * Diagnostics: every map stage auto-uploads to the box collector via [DiagLog]
 * (namespace iosmaps-map). Status: compile-only until built; on-device UNVERIFIED.
 */
class MainActivity : ComponentActivity() {
    private var mapView: NativeMapHost? = null
    // TODO(slice 5): retained Google nav branches compile, but no NavigationView is ever created.
    private val deferredNavigationView: NavigationView? = null
    private var mapContainer: android.widget.FrameLayout? = null
    private var mapCallbacksCleanup: (() -> Unit)? = null
    private var cameraRoutes = emptyList<RouteOption>()
    private var systemBarInsets = listOf(0, 0, 0, 0)
    private var appliedGuidanceInsets: List<Int>? = null
    private var guidanceFrameAt = 0L
    private val navSession by lazy { ViewModelProvider(this)[NavigationSession::class.java] }
    private var navUi by mutableStateOf<NavigationUi>(NavigationUi.Idle) // last rendered trip state
    private var navigating by mutableStateOf(false) // any trip state -> iOS chrome hidden
    private var browseIdle by mutableStateOf(false)
    private var mapTilesLoaded by mutableStateOf(false)
    private var mapMoving by mutableStateOf(false)
    private val goHandler: (NavigationRequest) -> Unit = { startNavigation(it) }
    private var navLayout: NavLayout? = null
    private var lastSdkNight = false // listener reports current state on registration, including before a trip
    // End/X: Google's nav-UI teardown (13-23 ms main thread) is deferred until the tilt-back camera move settles, so it never lands mid-animation.
    private var uiTeardownPending = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var boundsSettle: Runnable? = null
    private fun teardownNavUi() {
        val mv = deferredNavigationView ?: return // TODO(slice 5): native nav teardown.
        DiagLog.post("DBG/exit teardown pending=$uiTeardownPending navigating=$navigating sdkUi=${mv.isNavigationUiEnabled}")
        if (!uiTeardownPending || navigating) return
        uiTeardownPending = false
        val started = System.nanoTime()
        if (mv.isNavigationUiEnabled) FrameTrace.timed("setNavigationUiEnabled(false) deferred") { mv.setNavigationUiEnabled(false) } // DBG/frame
        DiagLog.post("perf: guidance deferred SDK teardown=${(System.nanoTime() - started) / 1e6}ms")
        if (navNight.resetAfterTeardown) { navNight.resetAfterTeardown = false; applyAppearance() }
    }


    private val navLocationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        DiagLog.post("nav location permission result=$r")
        if (isFinishing || isDestroyed) return@registerForActivityResult
        if (!navSession.permissionFinished()) return@registerForActivityResult
        if (hasFineLocation()) navSession.initialize(this)
        else navSession.permissionDenied(shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION))
    }
    private var googleMap: NativeSlice1Map? = null // temporary field name; every camera call is native
    private var mapMode by mutableStateOf(MapMode.Explore)
    private var pannedResults = false // a user pan/zoom started while search results were on the map
    private var trafficOn by mutableStateOf(false) // Map Modes panel Traffic switch
    private var labelsOn by mutableStateOf(true)   // Map Modes panel Labels switch
    private var locationState by mutableStateOf(LocationState.Off)
    private var weather by mutableStateOf<WeatherNow?>(null) // HomeExtras weather badge
    private var weatherAt: LatLng? = null
    // [C4/B03] Main-thread request ownership: stale success AND failure must leave newer weather untouched.
    private var weatherGeneration = 0L
    private var weatherDisposed = false
    // [C3/B02] One foreground cache; composition reads position without LocationManager/Binder calls.
    private val userPositionCache by lazy { UserPositionCache(applicationContext) }
    private val cachedUserProvider: () -> Pair<Double, Double>? = { userPositionCache.position }
    private val directionsLocationOwner = Any()
    private var returningFromLocationSettings = false
    private var resultPinMotion: ResultPinMotion? = null // owns result-pin entrance, retention and fade-out
    private var markedPinsChanged: (() -> Unit)? = null // identity-protected callback, released with this map host
    // [C5/B12] Each immutable route owns its retained white casing, clickable stroke and converted points.
    private data class RouteLabelIcon(val image: BitmapDescriptor, val width: Int, val height: Int)
    private data class RouteLabelTag(val route: RouteOption)
    // Perf (Codex list #1, 2026-12-01): label bitmaps are made on first placement (after the reveal), not in the
    // drawRoutes frame, and reused across route sets via routeLabelCache.
    private inner class RouteVisual(var route: RouteOption, val points: List<LatLng>, val casing: Polyline, val stroke: Polyline,
        val labelText: String, var label: Marker? = null, var labelSelected: Boolean? = null) {
        val normalLabel by lazy { routeLabelIcon(labelText, false) }
        val selectedLabel by lazy { routeLabelIcon(labelText, true) }
    }
    private val routeLabelCache = HashMap<String, RouteLabelIcon>()
    private var routeLabelKey: List<Any?>? = null // last placement inputs; same inputs -> skip (Codex list #5)
    private val routeLines = mutableListOf<RouteVisual>()
    private var routesHidden = false
    private val routeMotion = RouteLineMotion { alpha -> routeLines.forEach { it.label?.alpha = alpha } }
    private var routeMotionToken = 0L
    private var styledRoute = -1
    private var routeFitPending = false // retain initial fit across deferred panel/MapView measurement
    // Reveal timing fix (trace 2026-12-01: "dir drawn" logs twice per open): every route fit gets a sequence number.
    // A fit that a newer fit cancels must NOT start the reveal (it used to start it mid-flight); only the newest fit
    // starts it, and the already-visible path waits while a fit is still flying.
    private var routeFitSeq = 0
    private var routeFitInFlight = 0
    private var lastBottomInsetPx = 0 // home-card map padding, restored when Directions closes
    private var directionsPanelBounds: Rect? = null
    private var ignoredCardBounds: Rect? = null // DBG/exit: last off-screen card bounds ignored during a trip (log once per change)
    private var leadingControlBounds: Rect? = null
    private var appliedMapPadding: List<Int>? = null

    /** Location button (C02) asks for location the first time; on grant it centres the map. */
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        DiagLog.post("location permission result=$r")
        userPositionCache.refreshPermission()
        if (r.values.any { it }) centerOnUser()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagLog.enabled = BuildConfig.DIAG && getSharedPreferences("diag", MODE_PRIVATE).getBoolean("enabled", true) // 3D-hold switch
        DiagLog.init(this); Outbox.kick(this) // durable log/trace delivery (Outbox.kt), resends anything left from earlier runs
        MapModeArt.preload(resources) // decode the Map Modes tile pictures off the main thread (IosChrome.kt MapModeArt)
        window.decorView.post { FrameTrace.startAlways(window) } // DBG/jank always-on slow-frame log
        AppTrace.start(this, "onCreate") // full system trace of the app, auto-uploaded (AppTrace.kt)
        MethodTrace.start(this, "onCreate") // Java method sampling (MethodTrace.kt): no rate limit, no redaction
        enableEdgeToEdge() // full-bleed map; card top gap uses the real status-bar inset (topEdgePadding)
        DiagLog.post("onCreate")
        CrashTrace.install(this) // DBG: crash stack + unsent lines survive the process death
        MapsAppearance.load(this)
        // Restore the two blur comparison choices before either card or photo dialog composes.
        BlurPreferences.load(this)
        DevFlags.load(this); RecentSearches.load(this); PlaceSearch.init(this)
        RoutePrefs.load(this) // Profile > Preferences: Directions default mode + avoids (ProfileSheet.kt)
        FavouritePlaces.load(this) // local favourite IDs/records are ready before either card layout composes
        PlaceSearch.loadMarked(this) // worker reads preferences; main only redraws the pin, without opening its card
        HomeWorkPlaces.load(this)
        PlaceCollections.load(this) // collection names and stable membership IDs populate Your Guides
        bindDirectionsLocation()
        Directions.onStartNavigation = goHandler
        val mv = NativeMapHost(this).also { mapView = it }
        val map = NativeSlice1Map(mv).also { googleMap = it }
        map.onUserTouch = { cancelPlaceFlight("gesture") }
        map.restoreCamera(savedInstanceState)
        mv.attachTiles()
        val host = android.widget.FrameLayout(this).also { container ->
            mapContainer = container
            container.addView(mv, android.widget.FrameLayout.LayoutParams(-1, -1))
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
                val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                systemBarInsets = listOf(bars.left, bars.top, bars.right, bars.bottom)
                applyGuidanceFrame()
                insets
            }
        }
        mv.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                drawRoutes(map, viewportChanged = true)
            }
        }
        mv.setCameraListener(object : NativeMapHost.CameraListener {
            override fun onMoveStarted(reason: Int) {
                mapMoving = true
                JankTrace.state("camera", when (reason) { NativeMapHost.REASON_GESTURE -> "gesture"; NativeMapHost.REASON_API_ANIMATION -> "api"; else -> "dev" }) // DBG/jankstats
                if (reason == NativeMapHost.REASON_GESTURE) cancelPlaceFlight("gesture") // other animations: per-frame check in flyCameraTo
                // MapChrome: a user drag while results are shown offers "Search here".
                if (reason == NativeMapHost.REASON_GESTURE && PlaceSearch.results.isNotEmpty()) { MapChromeState.showSearchHere = true; pannedResults = true }
                if (reason == NativeMapHost.REASON_GESTURE && locationState != LocationState.Off) {
                    locationState = LocationState.Off
                    MapChromeState.showRecenter = true // MapChrome: panned away from the followed location
                    DiagLog.post("location state -> Off (user panned)")
                }
            }
            override fun onMove() {
                android.os.Trace.beginSection("iosmaps:cameraMove")
                try { FrameTrace.accTimed("cameraMove") { publishCamera(map); trackGlass(map, mv) } }
                finally { android.os.Trace.endSection() }
            }
            override fun onIdle() {
                mapMoving = false
                JankTrace.clear("camera") // DBG/jankstats
                if (placeFlight != null) return // flying: skip weather/labels/glass snapshot until the last frame
                refreshWeather(map.cameraPosition.target); publishCamera(map)
                // Refresh results for the new area when a pan/zoom by the user ends (user 2026-12-05 "refresh when pan").
                // Not while a place card is open (a new search would close it). LiveTune.searchAreaAuto=false = pill only.
                if (pannedResults) {
                    pannedResults = false
                    if (LiveTune.searchAreaAuto && PlaceSearch.results.isNotEmpty() && PlaceSearch.selectedId == null) {
                        DiagLog.post("search area auto-refresh"); MapChromeState.showSearchHere = false; PlaceSearch.searchHere()
                    }
                }
                updateRouteLabels(map)
                snapshotGlassBackdrop(map, mv)
                // Look Around pre-download for the user's CURRENT LOCATION when no place is selected (user 2026-11-30:
                // "if no place selected it should download for cur loc"); a selected place pre-downloads in PlaceSearch.select.
                // prefetch() skips when the ~11 m key is unchanged, so this is a no-op until the user moves.
                if (PlaceSearch.selectedId == null) PlaceSearch.userProvider()?.let { (lat, lon) -> LookAroundState.prefetch(lat, lon) }
            }
        })
        // TODO(slice 2/3/4/5): POI/location artwork, route lines/labels, modes/snapshots and nav readiness stay deferred.
        // Do not fake Google's map-loaded callback from construction, layout, camera idle or tile arrival.
        GlassBackdrop.onImage = { trackGlass(map, mv) }
        wireMapChrome(map)
        wirePlaceSearch(map)
        Directions.onRoutesChanged = { drawRoutes(map) }
        val areaOwner = PlaceSearch.areaProvider; val biasOwner = PlaceSearch.biasProvider
        val resultsOwner = PlaceSearch.onResultsShown; val selectedOwner = PlaceSearch.onPlaceSelected
        val clearedOwner = PlaceSearch.onCleared; val deselectedOwner = PlaceSearch.onPlaceDeselected
        val routesOwner = Directions.onRoutesChanged; val imageOwner = GlassBackdrop.onImage
        mapCallbacksCleanup = {
            if (PlaceSearch.areaProvider === areaOwner) PlaceSearch.areaProvider = { null }
            if (PlaceSearch.biasProvider === biasOwner) PlaceSearch.biasProvider = { null }
            if (PlaceSearch.onResultsShown === resultsOwner) PlaceSearch.onResultsShown = { _, _ -> }
            if (PlaceSearch.onPlaceSelected === selectedOwner) PlaceSearch.onPlaceSelected = {}
            if (PlaceSearch.onCleared === clearedOwner) PlaceSearch.onCleared = {}
            if (PlaceSearch.onPlaceDeselected === deselectedOwner) PlaceSearch.onPlaceDeselected = {}
            if (Directions.onRoutesChanged === routesOwner) Directions.onRoutesChanged = {}
            if (GlassBackdrop.onImage === imageOwner) GlassBackdrop.onImage = {}
        }
        drawRoutes(map, viewportChanged = true)
        if (hasLocationPermission()) enableMyLocation()
        if (savedInstanceState == null) startOnUser(map)
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { navSession.ui.collect { renderNav(it) } } }
        // Purpose/Invocation: mapLoaded permits warm-up only after a continuous interaction-free browse interval.
        // Contract: collectLatest cancels the quiet window for search/IME/drag/fling/camera/lifecycle changes;
        // SDK acquisition and existing singleton/lease checks remain on main. No trip state is published.
        // Visual: same browse UI and motion. Verification: PSI/caller review; perf: acquisition/ready spans await phone use.
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { mapTilesLoaded && browseIdle && !mapMoving && !navigating }.collectLatest { idle ->
                if (idle && Slice1Deferred.navigation) { // TODO(slice 5): no Google Navigator warm-up.
                    kotlinx.coroutines.delay(LiveTune.navPrewarmIdleMs.coerceAtLeast(0L))
                    if (!isFinishing && !isDestroyed && browseIdle && !mapMoving && !navigating) navSession.prewarm()
                }
            }
        } }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) {
            snapshotFlow { MapsAppearance.mode to MapsAppearance.systemNight }.collect { applyAppearance() }
        } }
        // TODO(slice 5): restore native trip UI after the native navigation host is exposed.
        if (Slice1Deferred.navigation && navSession.initializing) navSession.initialize(this, replacePendingInitialization = true)
        setContent {
            androidx.compose.material3.MaterialTheme(colorScheme = if (MapsAppearance.night)
                androidx.compose.material3.darkColorScheme() else androidx.compose.material3.lightColorScheme()) {
            // One map for browsing AND turn-by-turn; it is not inside MainScreen so hiding the chrome never re-parents it.
            Box(Modifier.fillMaxSize()) {
            // While navigating, Google's NavigationView (no inset handling of its own) is kept inside the system-bar safe area so the turn card is not under the status bar and the ETA footer is not under the navigation bar.
            AndroidView(factory = { host }, modifier = Modifier.fillMaxSize().dbgMeasure("mapView").dbgDraw("mapView"))
            // TODO(slice 4): native renderer owns Flyover; the old Google overlay and cache-clear path are removed.
            run { // MainScreen stays composed + measured during a trip, only UNPLACED (not drawn, not touchable): End no longer rebuilds it (trace 2026-12-01: 172 ms frame)
            val dbgBorn = remember { System.nanoTime() } // DBG/frame
            val dbgOnce = remember { booleanArrayOf(false) } // DBG/frame
            // During a trip MainScreen is placed off-screen (x = 2w): its drawing stays cached, so End only moves it back (trace: re-placing from unplaced = 51 ms draw in the X frame).
            Box(Modifier.fillMaxSize().dbgMeasure("MainScreen").dbgDraw("MainScreen").then(if (navigating) Modifier.layout { m, c -> val p = m.measure(c); layout(p.width, p.height) { p.place(p.width * 2, 0) } } else Modifier).onPlaced { if (!dbgOnce[0]) { dbgOnce[0] = true; FrameTrace.mark("MainScreen compose->first placed ${(System.nanoTime() - dbgBorn) / 1_000_000}ms") } }) { DbgCompose("MainScreen") { MainScreen(
                mapMode = mapMode,
                locationState = locationState,
                onMapModeSelected = { mapMode = it; if (it == MapMode.Driving) trafficOn = true; applyMapMode() },
                onLocationTap = ::onLocationTap,
                weather = weather,
                onInteractionIdle = { browseIdle = it },
                onDirectionsBounds = { bounds ->
                    // Trace 2026-12-01: during a trip MainScreen sits at x=2w, so boundsInWindow clips to an empty rect;
                    // storing it broke the exit fit (fell back to tilt-back) and re-fit the map again when the card returned.
                    // Keep the last on-screen card bounds while navigating.
                    if (navigating) { if (bounds != ignoredCardBounds) { ignoredCardBounds = bounds; DiagLog.post("DBG/exit ignore card bounds while navigating: $bounds") } }
                    else if (bounds != directionsPanelBounds) {
                        directionsPanelBounds = bounds
                        // Settle first: a mode switch changes the card height 2-3x (trace: 5-6 "dir drawn" + superseded fits per switch).
                        boundsSettle?.let { mainHandler.removeCallbacks(it) }
                        boundsSettle = Runnable { DiagLog.post("DBG/dir bounds settled"); googleMap?.let { drawRoutes(it, viewportChanged = true) } }.also { mainHandler.postDelayed(it, LiveTune.dirBoundsSettleMs) }
                    }
                },
                onMapLeadingBounds = { bounds ->
                    // Vertical following does not change horizontal logo clearance; avoid per-frame work.
                    if (bounds.right != leadingControlBounds?.right) {
                        leadingControlBounds = bounds
                        if (Directions.place == null && directionsPanelBounds == null) googleMap?.let { drawRoutes(it) }
                    }
                },
                trafficOn = trafficOn,
                labelsOn = labelsOn,
                onTrafficChange = { trafficOn = it; applyMapMode() },
                onLabelsChange = { labelsOn = it; applyMapMode() },
                // Left padding uses the measured binoculars column plus the existing 8 dp logo gap.
                onMapBottomInset = { dp ->
                    val d = resources.displayMetrics.density
                    val t0 = android.os.SystemClock.uptimeMillis()
                    lastBottomInsetPx = (dp * d).toInt()
                    if (!navigating && Directions.place == null && directionsPanelBounds == null) googleMap?.let { applyMapPadding(it, homeLeadingInset(), 0, 0, lastBottomInsetPx) }
                    DiagLog.post("DBG/jank setPadding bottom=${dp.toInt()}dp took=${android.os.SystemClock.uptimeMillis() - t0}ms") // DBG/jank — remove once lag is resolved
                },
            ) {} } } }
            // Trip Back: composed AFTER MainScreen and only while navigating, so it registers last and outranks MainScreen's own Back handlers.
            if (navigating) BackHandler { endNavigation() }
            }
            }
        }
        DiagLog.post("mainScreen set")
    }

    /** TODO(slice 5): preserve SDK-only setup until the native navigation UI/session bridge replaces it.
     * Not invoked by slice 1b; no NavigationView instance is constructed. */
    @Suppress("unused")
    private fun wireDeferredGoogleNavigation(mv: NavigationView, savedInstanceState: Bundle?) {
        if (!Slice1Deferred.navigation) return
        // Google's layout API (must be set before onCreate): X on Google's ETA card, expandable settings sheet,
        // volume button in the right column. See NavLayout.kt.
        mv.setLayoutDelegate(NavLayout(
            onRecenter = { googleMap?.deferredGoogleMap?.followMyLocation(GoogleMap.CameraPerspective.TILTED) },
            onExit = { endNavigation() },
            onReport = { if (mv.showReportIncidentsPanel() != true) DiagLog.post("nav report panel unavailable") },
            onAudio = { mode ->
                val gm = when (mode) {
                    com.google.android.libraries.navigation.Navigator.AudioGuidance.SILENT -> com.google.android.libraries.navigation.AudioGuidanceSettings.GuidanceMode.SILENT
                    com.google.android.libraries.navigation.Navigator.AudioGuidance.VOICE_ALERTS_ONLY -> com.google.android.libraries.navigation.AudioGuidanceSettings.GuidanceMode.VOICE_ALERTS_ONLY
                    else -> com.google.android.libraries.navigation.AudioGuidanceSettings.GuidanceMode.VOICE_ALERTS_AND_GUIDANCE
                }
                navSession.activeNavigator?.setAudioGuidanceSettings(com.google.android.libraries.navigation.AudioGuidanceSettings.builder().setGuidanceMode(gm).build())
            },
            trafficOn = { googleMap?.deferredGoogleMap?.isTrafficEnabled == true },
            onTraffic = { on -> googleMap?.deferredGoogleMap?.isTrafficEnabled = on },
            // Same state the Map Modes panel uses, so the choice carries over after the trip.
            satelliteOn = { mapMode == MapMode.Satellite },
            onSatellite = { on -> mapMode = if (on) MapMode.Satellite else MapMode.Explore; applyMapMode() },
            buildingsOn = { googleMap?.deferredGoogleMap?.isBuildingsEnabled == true },
            onBuildings = { on -> LiveTune.buildings3d = on; googleMap?.deferredGoogleMap?.isBuildingsEnabled = on },
        ).also { navLayout = it })
        // Purpose/Visual: warm the Navigator while the existing browse camera and chrome stay unchanged.
        // Invocation: before onCreate/attachment, only while the retained trip is Idle.
        // Contract: SDK 8.1.0 has independent pending UI and camera-follow defaults. Pending UI=false
        // suppresses navigation chrome; overview suppresses pending follow. With no SDK route loaded,
        // overview defers without moving the camera. GO's explicit followMyLocation leaves overview.
        // Verification: public API + SDK branches checked; cold-start/gesture/GO frame acceptance pending.
        mv.setNavigationUiEnabled(false) // renderNav restores active trips and enables navigation for GO
        if (navSession.ui.value == NavigationUi.Idle) mv.showRouteOverview()
        mv.onCreate(savedInstanceState)
        mv.addOnNightModeChangedListener { e ->
            lastSdkNight = e.inNightMode()
            if (navigating && MapsAppearance.mode == AppearanceMode.Auto) MapsAppearance.navigationNight = e.inNightMode()
            navLayout?.setNight(MapsAppearance.night)
            DiagLog.post("nav sdk nightMode=${e.inNightMode()} appearance=${MapsAppearance.mode}")
        }
        mv.setRecenterButtonEnabled(false) // rounded Re-center pill in NavLayout replaces Google's square one
        mv.getMapAsync { map ->
            map.setOnFollowMyLocationCallback(object : GoogleMap.OnCameraFollowLocationCallback {
                override fun onCameraStartedFollowingLocation() {
                    // Auto-uploaded acceptance signal; never repair the camera from this callback.
                    DiagLog.post("nav camera following started navigating=$navigating")
                    navLayout?.setRecenterVisible(false)
                }
                override fun onCameraStoppedFollowingLocation() { navLayout?.setRecenterVisible(navigating) }
            })
            map.uiSettings.isMyLocationButtonEnabled = false
            // TODO(slice 3): route-line hit selection awaits a native preview-line owner.
            map.setOnPolylineClickListener { pl -> (pl.tag as? Int)?.let { Directions.select(it) } }
            // TODO(slice 4/5): preserve rendered-ready semantics; never substitute camera idle.
            map.setOnMapLoadedCallback {
                DiagLog.post("google mapLoaded (tiles rendered)")
                googleMap?.let { snapshotGlassBackdrop(it, mv) }
                mapTilesLoaded = true
            }
        }
    }

    /** Map Modes → Google map stand-in: Satellite = hybrid imagery, Driving = traffic layer, others = normal. */
    private fun applyMapMode() {
        val map = googleMap?.deferredGoogleMap ?: run { applyAppearance(); return } // TODO(slice 4): native modes/styles/traffic.
        // Labels switch: Satellite → hybrid (labels) or plain satellite; other modes hide labels with a map style.
        map.mapType = when { mapMode != MapMode.Satellite -> GoogleMap.MAP_TYPE_NORMAL
            labelsOn -> GoogleMap.MAP_TYPE_HYBRID; else -> GoogleMap.MAP_TYPE_SATELLITE }
        // Map style = labels-off rule only. Buildings are NOT styled: landscape.man_made is "buildings and other
        // structures" (Android style reference), so hiding/recolouring it also erased crosswalks, sidewalks and urban
        // ground (user 2026-11-30). 2D/3D uses the documented setBuildingsEnabled ("turns the 3D buildings layer on or off").
        // Transit (user 2026-12-04 "Public Transport does nothing"): it used to fall through to the plain Explore map.
        // Maps SDK has no transit-layer switch on Android, so a JSON style emphasises transit: grey roads, no businesses,
        // transit lines/stations forced visible and heavier. Per-line agency colours are not styleable here.
        val rules = buildList {
            if (mapMode == MapMode.Transit) add(TRANSIT_RULES)
            if (!labelsOn && mapMode != MapMode.Satellite) add(NO_LABELS_RULE)
        }
        val styled = map.setMapStyle(if (rules.isEmpty()) null else MapStyleOptions(rules.joinToString(",", "[", "]")))
        map.isTrafficEnabled = trafficOn
        applyAppearance()
        DiagLog.post("applyMapMode ${mapMode.name} type=${map.mapType} traffic=${map.isTrafficEnabled} labels=$labelsOn buildings=${MapChromeState.buildings} styleOk=$styled")
    }

    /** Purpose: apply profile appearance to both SDK modes without replacing the map or moving its camera.
     * Invocation: profile preference/system changes, map readiness, navigation transition and resume/teardown.
     * Contract: main thread; Maps SDK 8.1 setMapColorScheme owns browse colors. Manual navigation choices
     * disable the light sensor; Auto preserves it. Auto reset waits for the existing nav teardown boundary.
     * Visual: map and retained navigation panels agree with the shared chrome palette.
     * Verification: SDK signatures/docs and Kotlin syntax; Android rendering/runtime still pending. */
    private fun applyAppearance() {
        val mode = MapsAppearance.mode
        if (!navigating || mode != AppearanceMode.Auto) MapsAppearance.navigationNight = null
        if (!navigating) googleMap?.deferredGoogleMap?.setMapColorScheme(when (mode) {
            AppearanceMode.Night -> com.google.android.gms.maps.model.MapColorScheme.DARK
            AppearanceMode.Day -> com.google.android.gms.maps.model.MapColorScheme.LIGHT
            AppearanceMode.Auto -> com.google.android.gms.maps.model.MapColorScheme.FOLLOW_SYSTEM
        })
        if (mode == AppearanceMode.Auto && navigating && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            MapsAppearance.navigationNight = lastSdkNight
            navNight.start()
        } else {
            navNight.stop()
            val mv = deferredNavigationView // TODO(slice 5): native force-night integration.
            if (mode != AppearanceMode.Auto || mv?.isNavigationUiEnabled == false) {
                navNight.resetAfterTeardown = false
                mv?.setForceNightMode(when (mode) {
                    AppearanceMode.Night -> com.google.android.libraries.navigation.ForceNightMode.FORCE_NIGHT
                    AppearanceMode.Day -> com.google.android.libraries.navigation.ForceNightMode.FORCE_DAY
                    AppearanceMode.Auto -> com.google.android.libraries.navigation.ForceNightMode.AUTO
                })
            }
        }
        navLayout?.setNight(MapsAppearance.night)
    }

    /**
     * Purpose/Invocation: PlaceSearch results and POI selections create Apple-style growing/swaying red pins.
     * Visual: retained results stay in place; removed results fade before removal, rather than popping.
     * Contract: ResultPinMotion owns marker lifetime on the main thread; camera fit and selection stay here.
     * Place-card dismissal suppresses only that result ID until reselected or a new result batch arrives;
     * the result list is retained. Full clear resets suppression and fades all app-owned result pins.
     * Verification: source-only; no Android compilation or device animation verification this turn.
     */
    // placeFlight — far-place camera flight (LiveTune.placeFlyArc). One TimeAnimator drives moveCamera per frame along the
    // van Wijk & Nuij 2003 optimal zoom/pan path (port of MapLibre flyTo, camera.ts 4.7.0 lines 1300-1405). TimeAnimator has
    // no duration, so the system animator-duration scale cannot collapse it. Cancelled by a finger gesture or any other
    // camera animation (onCameraMoveStarted), a new fly, or a map error. onCameraIdle work is skipped while flying.
    private var placeFlight: android.animation.TimeAnimator? = null
    private fun cancelPlaceFlight(why: String) {
        val a = placeFlight ?: return
        placeFlight = null; a.cancel(); JankTrace.clear("flight"); DiagLog.post("camera flight cancel why=$why")
    }
    private fun flyCameraTo(map: NativeSlice1Map, dest: LatLng, z1: Float, label: String) {
        cancelPlaceFlight("new fly")
        val start = map.cameraPosition
        val d = FloatArray(1); android.location.Location.distanceBetween(start.target.latitude, start.target.longitude, dest.latitude, dest.longitude, d)
        if (!LiveTune.placeFlyArc || d[0] / 1000f < LiveTune.placeFlyArcMinKm) {
            DiagLog.post("camera fly $label dist=${(d[0] / 1000).toInt()}km ms=${LiveTune.placeFlyMs} ease")
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(dest, z1), LiveTune.placeFlyMs, null); return
        }
        fun mx(lon: Double) = (lon + 180.0) / 360.0
        fun my(lat: Double) = 0.5 - kotlin.math.ln(kotlin.math.tan(Math.PI / 4 + Math.toRadians(lat) / 2)) / (2 * Math.PI)
        val z0 = start.zoom.toDouble()
        val w0World = 256.0 * Math.pow(2.0, z0)                       // world size in dp at the start zoom
        val x0 = mx(start.target.longitude); val y0 = my(start.target.latitude)
        var dx = mx(dest.longitude) - x0; if (dx > 0.5) dx -= 1.0; if (dx < -0.5) dx += 1.0   // shortest way round
        val dy = my(dest.latitude) - y0
        val dm = resources.displayMetrics
        val w0 = maxOf(dm.widthPixels, dm.heightPixels) / dm.density.toDouble() // w0: visible span (dp) at start scale
        val scale = Math.pow(2.0, z1 - z0); val w1 = w0 / scale              // w1: final span at start scale
        val u1 = kotlin.math.hypot(dx, dy) * w0World                        // u1: distance (dp) at start scale
        val rho = LiveTune.placeFlyCurve.toDouble(); val rho2 = rho * rho
        fun zoomOutFactor(descent: Boolean): Double {
            val b = (w1 * w1 - w0 * w0 + (if (descent) -1 else 1) * rho2 * rho2 * u1 * u1) / (2 * (if (descent) w1 else w0) * rho2 * u1)
            return kotlin.math.ln(kotlin.math.sqrt(b * b + 1) - b)
        }
        val r0 = zoomOutFactor(false)
        val sTotal = (zoomOutFactor(true) - r0) / rho
        if (u1 < 1e-6 || !sTotal.isFinite()) { map.animateCamera(CameraUpdateFactory.newLatLngZoom(dest, z1), LiveTune.placeFlyMs, null); return }
        fun w(s: Double) = kotlin.math.cosh(r0) / kotlin.math.cosh(r0 + rho * s)
        fun u(s: Double) = w0 * ((kotlin.math.cosh(r0) * kotlin.math.tanh(r0 + rho * s) - kotlin.math.sinh(r0)) / rho2) / u1
        val durMs = (1000.0 * sTotal / LiveTune.placeFlySpeed).toLong().coerceIn(LiveTune.placeFlyMinMs, LiveTune.placeFlyMaxMs)
        val ease = android.view.animation.PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
        val minZ = map.minZoomLevel.toDouble()
        // Fit-route path: peak span (dp at start scale, long side) so the route fits the short side with a margin.
        val shortSide = minOf(dm.widthPixels, dm.heightPixels) / dm.density.toDouble()
        val wPeak = maxOf(w0, w1, u1 * LiveTune.placeFlyFitMargin * w0 / shortSide)
        val zPeak = (z0 - kotlin.math.ln(wPeak / w0) / kotlin.math.ln(2.0)).coerceAtLeast(minZ)
        val outZ = z0 - zPeak; val inZ = z1 - zPeak
        val tp = if (outZ + inZ > 1e-6) outZ / (outZ + inZ) else 0.5
        val panA = tp * LiveTune.placeFlyPanStart; val panB = tp + (1 - tp) * LiveTune.placeFlyPanEnd
        fun sm(x: Double): Double { val c = x.coerceIn(0.0, 1.0); return c * c * (3 - 2 * c) }
        val fit = LiveTune.placeFlyFitRoute
        DiagLog.post("camera flight $label dist=${(d[0] / 1000).toInt()}km z ${"%.1f".format(z0)}->$z1 S=${"%.2f".format(sTotal)} ms=$durMs fit=$fit peakZ=${"%.1f".format(zPeak)}")
        // Tile timing: the existing map-loaded callback logs "google mapLoaded (tiles rendered)" (not replaced here).
        var lastSet: CameraPosition? = null // moveCamera is instantaneous and getCameraPosition reflects it (GoogleMap reference)
        val anim = android.animation.TimeAnimator()
        anim.setTimeListener { a, total, _ ->
            if (placeFlight !== a) return@setTimeListener
            android.os.Trace.beginSection("iosmaps:flightFrame") // DBG/jankstats: named slice in the system trace
            try {
            val now = map.cameraPosition; val prev = lastSet
            if (prev != null && (kotlin.math.abs(now.zoom - prev.zoom) > 0.01f || kotlin.math.abs(now.target.latitude - prev.target.latitude) > 1e-5 ||
                    kotlin.math.abs(now.target.longitude - prev.target.longitude) > 1e-5)) { cancelPlaceFlight("camera moved by another animation"); return@setTimeListener }
            val k = ease.getInterpolation((total.toFloat() / durMs).coerceIn(0f, 1f)).toDouble()
            val done = total >= durMs
            val s = k * sTotal
            val t = (total.toDouble() / durMs).coerceIn(0.0, 1.0)
            val zoom = when {
                done -> z1.toDouble()
                fit -> if (t < tp) z0 - outZ * sm(t / tp) else zPeak + inZ * sm((t - tp) / (1 - tp))
                else -> (z0 + kotlin.math.ln(1.0 / w(s)) / kotlin.math.ln(2.0)).coerceAtLeast(minZ)
            }
            val f = if (done) 1.0 else if (fit) sm((t - panA) / (panB - panA)) else u(s)
            var nx = x0 + dx * f; nx -= kotlin.math.floor(nx)
            val ny = y0 + dy * f
            val lat = if (done) dest.latitude else Math.toDegrees(kotlin.math.atan(kotlin.math.sinh(Math.PI * (1 - 2 * ny))))
            val lon = if (done) dest.longitude else nx * 360.0 - 180.0
            if (done) placeFlight = null // idle work may run after the last frame
            try {
                map.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition(LatLng(lat, lon), zoom.toFloat(), start.tilt, start.bearing)))
                lastSet = map.cameraPosition
            } catch (t: Throwable) {
                DiagLog.post("camera flight error ${t.javaClass.simpleName}"); placeFlight = null; a.cancel(); return@setTimeListener
            }
            if (done) { a.cancel(); JankTrace.clear("flight"); DiagLog.post("camera flight end ms=$total") }
            } finally { android.os.Trace.endSection() }
        }
        placeFlight = anim
        JankTrace.state("flight", label) // DBG/jankstats
        anim.start()
    }

    /** Purpose: favourite places show a gold star badge on the map (user 2026-12-05 "favourite should have a gold star on the
     * map"). Invocation: wirePlaceSearch once per map. Contract: markers follow FavouritePlaces.items (add/remove diffed by
     * place ID, main thread via snapshotFlow); tag = the PlaceResult so the existing marker-click branch opens its card.
     * Visual: gold (iOS systemYellow) circle, white ring + white star, LiveTune.favouriteMarkerDp; drawn under result pins.
     * Badge look chosen to match our small result badges; the exact iOS favourite map glyph is not yet captured. */
    private fun wireFavouriteMarkers(map: NativeSlice1Map) {
        val shown = HashMap<String, NativeMarker>()
        val icon by lazy { favouriteStarIcon() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { if (LiveTune.favouriteMapStars) FavouritePlaces.items.toList() else emptyList() }.collect { favs ->
                    val ids = favs.map { it.id }.toSet()
                    shown.keys.filter { it !in ids }.forEach { shown.remove(it)?.remove() }
                    favs.filter { it.id !in shown }.forEach { p ->
                        map.addMarker(LatLng(p.lat, p.lon), icon).also { m ->
                            m.setAnchor(0.5f, 0.5f); m.zIndex = -1f; m.title = p.name
                            m.tag = p; shown[p.id] = m
                        }
                    }
                    DiagLog.post("favourite stars shown=${shown.size}")
                }
            }
        }
    }

    /** Purpose: saved Home/Work show on the main map (iOS sim 2026-12-06: simrc-2030 VKPointFeature 'Home' 30 pt point;
     * close-up balloon in simrc-2028). Invocation: wirePlaceSearch's map setup, once per map. Contract: follows
     * HomeWorkPlaces.home/work via snapshotFlow on the main thread (old markers removed, current ones added); tag = the
     * PlaceResult so the existing marker-click branch opens its card. Visual: homeWorkMarker — cyan (Home) / brown (Work)
     * round badge, white ring + white house/briefcase, LiveTune.homeWorkMarkerDp. iOS swaps to a big balloon when zoomed
     * close — not ported (one badge at every zoom). Logs: "home/work markers shown=N". Status: source only. */
    private fun wireHomeWorkMarkers(map: NativeSlice1Map) {
        val shown = ArrayList<NativeMarker>()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { HomeWorkPlaces.home to HomeWorkPlaces.work }.collect { (home, work) ->
                    shown.forEach { it.remove() }; shown.clear()
                    listOfNotNull(home?.let { "home" to it }, work?.let { "work" to it }).forEach { (slot, p) ->
                        map.addMarker(LatLng(p.lat, p.lon), homeWorkIcon(slot)).also { m ->
                            m.setAnchor(0.5f, 0.5f); m.zIndex = -0.5f; m.title = if (slot == "home") "Home" else "Work"
                            m.tag = p; shown += m
                        }
                    }
                    DiagLog.post("home/work markers shown=${shown.size}")
                }
            }
        }
    }

    /** Native marker snapshot: existing pixel geometry, immutable software storage, never recycled while shown. */
    private fun homeWorkIcon(slot: String): Bitmap {
        val d = resources.displayMetrics.density
        val px = (LiveTune.homeWorkMarkerDp * d).roundToInt().coerceAtLeast(8)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); val r = px / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = android.graphics.Color.WHITE; c.drawCircle(r, r, r, paint)
        val (top, bottom) = if (slot == "work") 0xFFAA8269.toInt() to 0xFF7B5844.toInt() else 0xFF30DBF9.toInt() to 0xFF059FB9.toInt()
        paint.shader = android.graphics.LinearGradient(0f, 0f, 0f, px.toFloat(), top, bottom, android.graphics.Shader.TileMode.CLAMP)
        c.drawCircle(r, r, r - 1.5f * d, paint); paint.shader = null
        androidx.core.content.ContextCompat.getDrawable(this, if (slot == "work") R.drawable.ic_work_glyph else R.drawable.ic_home_glyph)?.let { g ->
            val inset = (px * 0.22f).roundToInt()
            g.setBounds(inset, inset, px - inset, px - inset); g.draw(c)
        }
        return checkNotNull(bmp.copy(Bitmap.Config.ARGB_8888, false))
    }

    /** Shared native favourite snapshot: drawn once per map owner and retained unchanged by every star marker. */
    private fun favouriteStarIcon(): Bitmap {
        val d = resources.displayMetrics.density
        val px = (LiveTune.favouriteMarkerDp * d).roundToInt().coerceAtLeast(8)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); val r = px / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = android.graphics.Color.WHITE; c.drawCircle(r, r, r, paint)
        paint.color = android.graphics.Color.rgb(0xFF, 0xCC, 0x00); c.drawCircle(r, r, r - 1.5f * d, paint)
        androidx.core.content.ContextCompat.getDrawable(this, R.drawable.sf_star_fill)?.let { star ->
            val inset = (px * 0.24f).roundToInt()
            star.setBounds(inset, inset, px - inset, px - inset)
            star.setTint(android.graphics.Color.WHITE); star.draw(c)
        }
        return checkNotNull(bmp.copy(Bitmap.Config.ARGB_8888, false))
    }

    /** Purpose: reconcile the single retained mark through the existing result renderer, alongside search pins.
     * Invocation: search/clear/deselect, geocode completion, map recreation and map long-press.
     * Contract: filter stale marked results, add only PlaceSearch.markedPlace; search dismissal never owns it.
     * Long-press drops/moves only in browse mode, leaving Directions/navigation input ownership intact.
     * Visual: persistent red marked pin, tappable to reopen its card. Verification: source/PSI; device gestures pending. */
    private fun wirePlaceSearch(map: NativeSlice1Map) {
        resultPinMotion?.close()
        // Slice 2b: the retained worker, frame batches and animation samples now publish native bitmap markers.
        val pins = ResultPinMotion(map, resources.displayMetrics.density, resources).also { resultPinMotion = it }
        val dismissedPinIds = mutableSetOf<String>()
        fun showPins(places: List<PlaceResult> = PlaceSearch.results.toList(), onPublished: () -> Unit = {}) {
            pins.show(places.filterNot { isMarkedId(it.id) || it.id in dismissedPinIds } + listOfNotNull(PlaceSearch.markedPlace), onPublished)
        }
        val refreshMarkedPins: () -> Unit = { showPins() }
        markedPinsChanged = refreshMarkedPins
        PlaceSearch.onMarkedChanged = refreshMarkedPins
        PlaceSearch.areaProvider = {
            map.projection.visibleRegion.latLngBounds?.let { b -> doubleArrayOf(b.southwest.latitude, b.southwest.longitude, b.northeast.latitude, b.northeast.longitude) }
        }
        PlaceSearch.biasProvider = {
            map.cameraPosition.target.takeUnless { it.latitude == 0.0 && it.longitude == 0.0 }?.let { it.latitude to it.longitude }
        }
        PlaceSearch.onCleared = { dismissedPinIds.clear(); showPins(emptyList()) }
        PlaceSearch.onPlaceDeselected = { id ->
            if (!isMarkedId(id)) dismissedPinIds += id
            showPins()
        }
        PlaceSearch.onResultsShown = { places, flyCamera ->
            dismissedPinIds.clear()
            showPins(places) { DiagLog.post("search pins=${pins.markers.size}") }
            if (flyCamera) when (places.size) {
                0 -> Unit
                1 -> flyCameraTo(map, LatLng(places[0].lat, places[0].lon), 16f, "result")
                else -> {
                    val b = LatLngBounds.Builder().apply { places.forEach { include(LatLng(it.lat, it.lon)) } }.build()
                    map.animateCamera(CameraUpdateFactory.newLatLngBounds(b, (64 * resources.displayMetrics.density).toInt()), LiveTune.placeFlyMs, null)
                }
            }
        }
        PlaceSearch.onPlaceSelected = { p ->
            dismissedPinIds -= p.id
            showPins { pins.markers.firstOrNull { (it.tag as? PlaceResult)?.id == p.id }?.showInfoWindow() }
            val from = map.cameraPosition.target; val d = FloatArray(1); android.location.Location.distanceBetween(from.latitude, from.longitude, p.lat, p.lon, d)
            DiagLog.post("camera fly select dist=${(d[0] / 1000).toInt()}km ms=${LiveTune.placeFlyMs} pad=$appliedMapPadding") // padding changes during the fly are logged by DBG/jank setPadding
            FrameTrace.start(window, "placefly", 2500) // DBG/frame
            flyCameraTo(map, LatLng(p.lat, p.lon), 16f, "select")
            if (locationState != LocationState.Off) locationState = LocationState.Off
        }
        map.setOnMarkerClickListener { marker -> // Native host dispatch; route-label creation stays guarded for slice 3.
            val routeTag = marker.tag as? RouteLabelTag
            if (routeTag != null) {
                val index = Directions.routes.indexOfFirst { it === routeTag.route }
                if (index >= 0) Directions.select(index)
                true // route labels select without the default marker camera jump/info window
            } else {
                // Codex lag item 6: a result marker is selected by our own flight + showInfoWindow (onPlaceSelected);
                // returning false also ran the SDK's default camera move + info window (two camera owners). Consume ours.
                // Preserve false for other tags; the native host currently has no default click action.
                val result = marker.tag as? PlaceResult
                // favourite stars carry a PlaceResult that may not be in the current results: open it directly then.
                if (result != null) { if (PlaceSearch.results.any { it.id == result.id }) PlaceSearch.select(result) else PlaceSearch.openPlace(result); true } else false
            }
        }
        // Tap a place on the map → its place card. Only the ID crosses over, so a future engine plugs in here.
        map.deferredGoogleMap?.setOnPoiClickListener { poi -> // TODO(slice 2): native POI identities.
            DiagLog.post("map poi tap"); PlaceSearch.openPlaceId(poi.placeId) }
        map.setOnMapLongClickListener { position ->
            if (LiveTune.markMyLocation && !navigating && Directions.place == null) {
                PlaceSearch.markLocation(this, position.latitude, position.longitude)
            }
        }
        showPins() // retained mark/results must also reappear after Activity/map recreation
        wireFavouriteMarkers(map)
        wireHomeWorkMarkers(map)
    }

    /**
     * Purpose: retain route geometry when selecting alternatives instead of removing/reuploading every line.
     * Invocation: Directions open/fetch/select/close callback, on the main thread, including map-line taps.
     * Contract: unchanged geometry/label text retain each pair across fresh RouteOptions; metadata/tags update,
     * and obsolete/closed routes remove old pairs. Prepared value geometry arrives from the Routes worker.
     * Selection only restyles the old/new pair. Initial results fit; later selection preserves the camera
     * when every selected point is inside the padded viewport. Settled panel bounds determine bottom obstruction;
     * window origin is converted to MapView pixels. Missing/zero layout defers fitting, never guesses screen height.
     * Existing side/top chrome clearances remain; exit retains padding until the panel is actually gone.
     * Visual: retained thin blue stroke/casing reveals along the path after camera fit, then labels fade in.
     * RouteLineMotion owns timing/callback invalidation; car sheet, GO and SDK guidance remain unchanged.
     * Each route also owns cached selected/normal time-label icons and one marker; replacement/close removes all.
     * Verification: SDK setter/projection contracts and syntax review; real selection/close/camera tests pending.
     */
    private fun drawRoutes(map: NativeSlice1Map, viewportChanged: Boolean = false) {
        val d = resources.displayMetrics.density
        // Purpose/Invocation: retain unchanged native previews across refetch and GO/End, hidden while the SDK owns guidance.
        // Contract: points + displayed duration match visuals; metadata/tokens and marker tags always use the new RouteOption.
        // Geometry/distances arrive prepared by Routes' worker. Native calls remain main; close removes unused objects.
        // Visual: same styles/reveal/fit and stale-route hiding. Verification: PSI/source; perf: publication spans, GPU pending.
        if (navigating || Directions.hideStaleRoutes) {
            if (!routesHidden) {
                routeMotion.clear()
                routeLines.forEach { it.casing.isVisible = false; it.stroke.isVisible = false; it.label?.isVisible = false }
                routesHidden = true
            }
            return
        }
        val rs = if (Directions.place == null) emptyList() else Directions.routes.toList()
        val replaced = routesHidden || rs.size != cameraRoutes.size || rs.indices.any { rs[it] !== cameraRoutes[it] }
        cameraRoutes = rs
        val renderingMap = map.deferredGoogleMap // TODO(slice 3): retained SDK drawing is disabled.
        if (replaced) routeFitPending = rs.isNotEmpty()
        if (renderingMap == null) routesHidden = false // TODO(slice 3): camera identity survives stale-route hiding without visual handles.
        if (renderingMap != null && replaced) {
            routeMotion.clear() // invalidate old camera/animator callbacks before removing native objects
            routeFitPending = rs.isNotEmpty()
            val unused = routeLines.toMutableList()
            routeLines.clear(); routesHidden = false
            styledRoute = -1
            val dbgT = android.os.SystemClock.elapsedRealtimeNanos() // DBG/frame
            var reused = 0
            DiagLog.post("perf: route publication begin routes=${rs.size}")
            rs.forEachIndexed { i, r ->
                val text = durationText(r.seconds)
                val retained = unused.firstOrNull { it.route.points == r.points && it.labelText == text }
                if (retained != null) {
                    unused.remove(retained); reused++
                    retained.route = r; retained.stroke.tag = i; retained.stroke.isVisible = true
                    retained.casing.isVisible = false; retained.stroke.color = 0xFF9CC9F5.toInt(); retained.stroke.zIndex = 1f
                    retained.label?.tag = RouteLabelTag(r)
                    routeLines += retained
                    return@forEachIndexed
                }
                val points = r.geometry.points
                val casing = renderingMap.addPolyline(PolylineOptions().addAll(points.map { it.toGoogle() }).width(LiveTune.routeCasingDp * d).color(0xFF004DE9.toInt()).zIndex(2f).visible(false).startCap(com.google.android.gms.maps.model.RoundCap()).endCap(com.google.android.gms.maps.model.RoundCap()).jointType(com.google.android.gms.maps.model.JointType.ROUND))
                val stroke = renderingMap.addPolyline(PolylineOptions().addAll(points.map { it.toGoogle() }).width(LiveTune.routeStrokeDp * d).color(0xFF9CC9F5.toInt()).clickable(true).zIndex(1f).startCap(com.google.android.gms.maps.model.RoundCap()).endCap(com.google.android.gms.maps.model.RoundCap()).jointType(com.google.android.gms.maps.model.JointType.ROUND)).also { it.tag = i }
                routeLines += RouteVisual(r, points, casing, stroke, text)
            }
            unused.forEach { it.casing.remove(); it.stroke.remove(); it.label?.remove() }
            routeMotionToken = routeMotion.prepare(routeLines.map { RouteLineMotion.Track(it.route.geometry, it.casing, it.stroke) })
            DiagLog.post("perf: route publication end routes=${rs.size} reused=$reused added=${rs.size - reused} removed=${unused.size} main=${(android.os.SystemClock.elapsedRealtimeNanos() - dbgT) / 1e6}ms")
            if (Build.VERSION.SDK_INT >= 29) mapView?.viewTreeObserver?.registerFrameCommitCallback {
                DiagLog.post("perf: route publication frameCommit after=${(android.os.SystemClock.elapsedRealtimeNanos() - dbgT) / 1e6}ms")
            }
            ((android.os.SystemClock.elapsedRealtimeNanos() - dbgT) / 1_000_000).let { if (it >= 4) { FrameTrace.mark("drawRoutes add ${rs.size} routes took ${it}ms (main thread)"); DiagLog.post("DBG/frame drawRoutes add ${rs.size} routes took ${it}ms") } } // DBG/frame
        }
        if (navigating) return // map padding belongs to renderNav during a trip
        if (Directions.place == null) {
            if (directionsPanelBounds == null) applyMapPadding(map, homeLeadingInset(), 0, 0, lastBottomInsetPx)
            return
        }
        val mv = mapView ?: return
        val panel = directionsPanelBounds ?: return
        if (mv.width <= 0 || mv.height <= 0 || panel.height <= 0f) return
        val origin = IntArray(2); mv.getLocationInWindow(origin)
        val side = (24 * d).toInt(); val top = (100 * d).toInt()
        val bottom = (origin[1] + mv.height - panel.top).toInt().coerceIn(0, mv.height)
        val fitMargin = (32 * d).toInt()
        // Do not feed an empty viewport to newLatLngBounds on small/occluded windows.
        if (mv.width <= side * 2 + fitMargin * 2 || mv.height <= top + bottom + fitMargin * 2) return
        applyMapPadding(map, side, top, side, bottom)
        if (rs.isEmpty()) return
        val selected = Directions.selected.coerceIn(rs.indices)
        if (!replaced && selected == styledRoute && !viewportChanged) return
        routeLines.getOrNull(styledRoute)?.let {
            it.casing.isVisible = false; it.stroke.color = 0xFF9CC9F5.toInt(); it.stroke.zIndex = 1f
        }
        routeLines.getOrNull(selected)?.let { visual -> // TODO(slice 3): native stroke/casing styling.
            visual.casing.isVisible = true; visual.stroke.color = 0xFF00A1FE.toInt(); visual.stroke.zIndex = 3f
            routeMotion.refreshColors()
        }
        styledRoute = selected
        val pts = rs[selected].geometry.points
        if (pts.isEmpty()) return
        val projection = if (!routeFitPending) map.projection else null
        val visible = projection != null && pts.all {
            val p = projection.toScreenLocation(it) ?: return@all false
            p.x >= side && p.x <= mv.width - side && p.y >= top && p.y <= mv.height - bottom
        }
        if (!visible && exitFitActive) {
            // Fresh routes landed mid exit move: let it finish, then re-check (its callback calls drawRoutes again).
            exitFitWaiting = true; routeFitPending = false
            // Exit: these are the routes that were on screen before the trip -> show them now, during the camera move,
            // instead of hidden until the move ends and then re-drawn (trace: lines settled ~1.3 s after X).
            routeMotion.finish()
            DiagLog.post("DBG/exit fresh routes during exit fit -> fit deferred, lines shown now")
        } else if (!visible) {
            val b = LatLngBounds.builder(); pts.forEach { b.include(it) }
            val token = routeMotionToken
            val fit = ++routeFitSeq; routeFitInFlight = fit
            map.animateCamera(CameraUpdateFactory.newLatLngBounds(b.build(), fitMargin), object : GoogleMap.CancelableCallback {
                override fun onFinish() { if (fit == routeFitSeq) { routeFitInFlight = 0; routeMotion.start(token) } }
                override fun onCancel() { if (fit == routeFitSeq) { routeFitInFlight = 0; routeMotion.start(token) } else DiagLog.post("route fit $fit superseded by $routeFitSeq -> reveal waits") }
            })
        } else if (routeFitInFlight == 0) routeMotion.start(routeMotionToken)
        routeFitPending = false
        updateRouteLabels(map)
        DiagLog.post("dir drawn routes=${rs.size} selected=${Directions.selected} pts=${pts.size}")
    }

    /** Purpose/Visual: compact native route-time pill, blue/white selected or white/blue alternative.
     * Invocation: route-set creation only; icons are reused across camera movement and route selection.
     * Contract: text is the existing durationText value; bitmap dimensions match label collision bounds.
     * Verification: source/syntax review; actual SDK bitmap density/rendering and UI acceptance pending. */
    private fun routeLabelIcon(text: String, selected: Boolean): RouteLabelIcon {
        routeLabelCache["$text|$selected"]?.let { return it }
        val d = resources.displayMetrics.density
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 14 * resources.displayMetrics.scaledDensity
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val metrics = paint.fontMetrics
        val width = kotlin.math.ceil(paint.measureText(text) + 24 * d).toInt().coerceAtLeast(1)
        val height = kotlin.math.ceil(metrics.descent - metrics.ascent + 16 * d).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { density = Bitmap.DENSITY_NONE }
        val canvas = Canvas(bitmap)
        val blue = 0xFF0A84FF.toInt()
        paint.color = if (selected) blue else 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(d / 2, d / 2, width - d / 2, height - d / 2, 12 * d, 12 * d, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = d; paint.color = blue
        canvas.drawRoundRect(d / 2, d / 2, width - d / 2, height - d / 2, 12 * d, 12 * d, paint)
        paint.style = Paint.Style.FILL; paint.color = if (selected) 0xFFFFFFFF.toInt() else blue
        canvas.drawText(text, 12 * d, 8 * d - metrics.ascent, paint)
        return RouteLabelIcon(BitmapDescriptorFactory.fromBitmap(bitmap), width, height)
            .also { if (routeLabelCache.size > 64) routeLabelCache.clear(); routeLabelCache["$text|$selected"] = it }
    }

    /** Purpose: anchor time labels to real visible route points, clear of the panel and other labels.
     * Invocation: route/selection/viewport update and camera idle; native markers follow the camera in between.
     * Contract: selected route gets first placement, then alternatives; choose the nearest usable point to viewport
     * centre, never an assumed route midpoint. If no complete label fits, hide that label until the next placement.
     * Marker tags retain route identity; taps use existing Directions.select and never trigger route recomputation.
     * Verification: source projection/lifetime review; real pan/zoom/overlap and tap acceptance pending. */
    private fun updateRouteLabels(map: NativeSlice1Map) {
        val mv = mapView ?: return
        val panel = directionsPanelBounds
        val padding = appliedMapPadding
        if (Directions.place == null || panel == null || padding == null || routeFitPending) {
            routeLabelKey = null
            routeLines.forEach { it.label?.isVisible = false }; return
        }
        val key = listOf(map.cameraPosition, padding, panel.top, Directions.selected, mv.width, mv.height) + routeLines.map { System.identityHashCode(it) }
        if (key == routeLabelKey) return
        routeLabelKey = key
        val origin = IntArray(2); mv.getLocationInWindow(origin)
        val left = padding[0].toFloat(); val top = padding[1].toFloat()
        val right = (mv.width - padding[2]).toFloat()
        val bottom = minOf((mv.height - padding[3]).toFloat(), panel.top - origin[1])
        val centreX = (left + right) / 2; val centreY = (top + bottom) / 2
        val gap = 6 * resources.displayMetrics.density
        val occupied = mutableListOf<Rect>()
        val projection = map.projection
        val onScreen = projection.visibleRegion.latLngBounds // nullable before layout; TODO(slice 3): labels guarded below.
        val order = routeLines.indices.sortedBy { if (it == Directions.selected) 0 else 1 }
        for (index in order) {
            val visual = routeLines[index]
            val selected = index == Directions.selected
            val icon = if (selected) visual.selectedLabel else visual.normalLabel
            val halfWidth = icon.width / 2f + gap; val halfHeight = icon.height / 2f + gap
            var anchor: LatLng? = null
            var bounds: Rect? = null
            var best = Float.POSITIVE_INFINITY
            for (point in visual.points) {
                if (onScreen != null && !onScreen.contains(point)) continue
                val screen = projection.toScreenLocation(point) ?: continue
                val l = screen.x - halfWidth; val r = screen.x + halfWidth
                val t = screen.y - halfHeight; val b = screen.y + halfHeight
                if (l < left || r > right || t < top || b > bottom) continue
                if (occupied.any { l < it.right && r > it.left && t < it.bottom && b > it.top }) continue
                val dx = screen.x - centreX; val dy = screen.y - centreY
                val score = dx * dx + dy * dy
                if (score < best) { best = score; anchor = point; bounds = Rect(l, t, r, b) }
            }
            if (anchor == null || bounds == null) { visual.label?.isVisible = false; continue }
            occupied.add(bounds)
            val marker = visual.label ?: map.deferredGoogleMap?.addMarker(MarkerOptions().position(anchor.toGoogle()).anchor(0.5f, 0.5f)
                .icon(icon.image).title("${durationText(visual.route.seconds)} route"))?.also {
                    it.tag = RouteLabelTag(visual.route); visual.label = it
                } ?: continue
            marker.position = anchor.toGoogle(); marker.isVisible = true; marker.alpha = routeMotion.labelAlpha; marker.zIndex = if (selected) 11f else 10f
            if (visual.labelSelected != selected) { marker.setIcon(icon.image); visual.labelSelected = selected }
        }
    }

    /** Purpose: derive logo clearance from the actual leading control, not a duplicated 72 dp width.
     * Invocation: home inset changes, control layout and Directions exit. Contract: convert window X to MapView X;
     * keep the existing 8 dp design gap, clamp to measured width, and defer missing geometry to later layout.
     * Verification: source caller/coordinate review; actual logo placement and resizing remain unverified. */
    private fun homeLeadingInset(): Int {
        val mv = mapView ?: return 0
        val bounds = leadingControlBounds ?: return 0
        if (mv.width <= 0) return 0
        val origin = IntArray(2); mv.getLocationInWindow(origin)
        return (bounds.right - origin[0] + 8 * resources.displayMetrics.density).toInt().coerceIn(0, mv.width - 1)
    }

    /** Purpose: avoid redundant SDK padding work. Invocation: measured Directions viewport and home restoration.
     * Contract: cache all four applied pixel values; changing viewport still independently checks route visibility.
     * Verification: source call-site review; actual SDK camera/logo placement and resize acceptance pending. */
    private fun applyMapPadding(map: NativeSlice1Map, left: Int, top: Int, right: Int, bottom: Int) {
        val next = listOf(left, top, right, bottom)
        if (navigating && next.any { it != 0 }) return // browse callbacks cannot compete with the guidance viewport
        if (next == appliedMapPadding) return
        map.setPadding(left, top, right, bottom)
        appliedMapPadding = next
    }

    /** Glass blur: snapshot the settled map and hand it to GlassBackdrop with the map view's window origin. */
    private fun snapshotGlassBackdrop(map: NativeSlice1Map, mv: View) {
        val snapshotMap = map.deferredGoogleMap ?: return // TODO(slice 4): NativeMapHost has no bitmap snapshot API.
        if (!ChromeGlass.mapBlur) return // [C1] blur disabled: no map snapshots are taken at all
        if (GlassBackdrop.snapshotInFlight) return // back-to-back while moving, never stacked
        GlassBackdrop.snapshotInFlight = true
        val cam = map.cameraPosition
        snapshotMap.snapshot { bmp ->
            if (bmp == null) { GlassBackdrop.snapshotInFlight = false; DiagLog.post("glass backdrop snapshot null"); return@snapshot }
            val loc = IntArray(2); mv.getLocationInWindow(loc)
            GlassBackdrop.update(bmp, androidx.compose.ui.geometry.Offset(loc[0].toFloat(), loc[1].toFloat()), cam.target, cam.zoom)
        }
    }

    /** Glass blur during moves: slide/scale the last blurred snapshot so it stays under the right part of the map. */
    private fun trackGlass(map: NativeSlice1Map, mv: View) {
        if (!ChromeGlass.mapBlur) return // [C1] blur disabled: no per-frame projection work while the camera moves
        val t = GlassBackdrop.snapTarget ?: return
        val p = map.projection.toScreenLocation(t) ?: return
        GlassBackdrop.setTransform(
            androidx.compose.ui.geometry.Offset(p.x - mv.width / 2f, p.y - mv.height / 2f),
            Math.pow(2.0, (map.cameraPosition.zoom - GlassBackdrop.snapZoom).toDouble()).toFloat(),
        )
    }

    /** Purpose: copy the camera to Compose and the Flyover test surface on every map move/idle.
     * Invocation: existing GoogleMap camera listeners and map setup. Contract: map projection stays on
     * the UI thread; NativeMapHost owns native renderer camera publication.
     * Verification: source review only; compile and on-device camera pinning UNVERIFIED. */
    private fun publishCamera(map: NativeSlice1Map) {
        val p = map.cameraPosition
        if (p.zoom != MapChromeState.zoom) MapChromeState.zoomTick++
        MapChromeState.bearing = p.bearing; MapChromeState.tilt = p.tilt; MapChromeState.zoom = p.zoom; MapChromeState.latitude = p.target.latitude; MapChromeState.longitude = p.target.longitude
    }

    /** MapChrome taps: original 2D/3D button switches the building layer off/on; compass/recenter unchanged.
     * The transferred middle-button action uses the current map without changing its camera or style.
     * Verification: staged source checks; on-device button behavior remains unverified. */
    private fun wireMapChrome(map: NativeSlice1Map) {
        MapChromeState.onCompassTap = {
            map.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(map.cameraPosition).bearing(0f).build()))
        }
        // 2D/3D (user 2026-11-30, Google Maps screenshots): buildings stay flat footprints (raised blocks only if the
        // setting LiveTune.buildings3d says so); the button only tilts the camera. MapChromeState.buildings now
        // means "3D view on" (label shows "2D" while tilted). Tilt / min zoom / anim length: LiveTune.kt (in-app, no server).
        map.deferredGoogleMap?.isBuildingsEnabled = LiveTune.buildings3d; MapChromeState.buildings = false // TODO(slice 4): native raised buildings.
        // // start flat (2D) so the button reads "3D"
        applyMapMode()
        MapChromeState.onPitchTap = {
            googleMap?.let { map ->
                val goTo3D = !MapChromeState.buildings
                applyPitch(map, goTo3D)
                MapChromeState.buildings = goTo3D
                LiveTune.buildings3d = goTo3D; map.deferredGoogleMap?.isBuildingsEnabled = goTo3D // TODO(slice 4): native building layer. // 3D also = raised buildings (same as nav "Show raised buildings", user 2026-12-01)
                DiagLog.post("pitch tap -> 3D=$goTo3D tilt=${map.cameraPosition.tilt} zoom=${map.cameraPosition.zoom} buildings=${map.deferredGoogleMap?.isBuildingsEnabled}")
            }
        }
        MapChromeState.onRecenterTap = ::onLocationTap
        // Hold the 3D button: turn ALL logging + frame tracing + in-app system trace on/off; remembered across launches.
        MapChromeState.onPitchLongPress = {
            val on = !DiagLog.enabled
            if (!on) DiagLog.post("logging OFF (3D hold)")
            DiagLog.enabled = on
            getSharedPreferences("diag", MODE_PRIVATE).edit().putBoolean("enabled", on).apply()
            if (on) { DiagLog.post("logging ON (3D hold)"); FrameTrace.startAlways(window); AppTrace.start(this, "3D hold"); MethodTrace.start(this, "3D hold") }
            Toast.makeText(this, if (on) "Logging on" else "Logging off", Toast.LENGTH_SHORT).show()
        }
        publishCamera(map)
    }

    /** 2D/3D camera: 3D = tilt LiveTune.pitchTiltDeg (and zoom in to LiveTune.pitchMinZoom if set and further out),
     *  2D = tilt 0. Animated over LiveTune.pitchAnimMs (0 = jump). Building layer follows LiveTune.buildings3d. */
    private fun applyPitch(map: NativeSlice1Map, to3D: Boolean) {
        map.deferredGoogleMap?.isBuildingsEnabled = LiveTune.buildings3d // TODO(slice 4): camera pitch is slice 1; buildings are later.
        val cur = map.cameraPosition
        val b = CameraPosition.Builder(cur).tilt(if (to3D) LiveTune.pitchTiltDeg else 0f)
        if (to3D && LiveTune.pitchMinZoom > 0f && cur.zoom < LiveTune.pitchMinZoom) b.zoom(LiveTune.pitchMinZoom)
        val update = CameraUpdateFactory.newCameraPosition(b.build())
        if (LiveTune.pitchAnimMs > 0) map.animateCamera(update, LiveTune.pitchAnimMs, null) else map.moveCamera(update)
    }

    /**
     * Purpose: refresh the weather badge for a new map centre without accepting an older request's reply.
     * Invocation: camera-idle callback; retain the existing 5 km threshold and default-0,0 exclusion.
     * Contract: request generation and UI publication are main-thread-owned; fetch stays on its worker.
     * Only the current generation may publish weather or clear weatherAt on failure. Destroy invalidates all.
     * Visual: no badge layout/timing change; prevents stale weather replacing the newer centre's result.
     * Verification: source ordering and Kotlin syntax checks; runtime response-reordering acceptance pending.
     */
    private fun refreshWeather(t: LatLng) {
        if (weatherDisposed) return
        if (t.latitude == 0.0 && t.longitude == 0.0) return
        weatherAt?.let { p ->
            val d = FloatArray(1); Location.distanceBetween(p.latitude, p.longitude, t.latitude, t.longitude, d)
            if (d[0] < 5000f) return
        }
        weatherAt = t
        val requestGeneration = ++weatherGeneration
        DiagLog.post("weather fetch start")
        Thread {
            val w = WeatherFetch.fetch(t.latitude, t.longitude)
            DiagLog.post("weather result temp=${w?.tempDegrees} code=${w?.weatherCode} aqi=${w?.usAqi}")
            runOnUiThread {
                if (weatherDisposed || requestGeneration != weatherGeneration) return@runOnUiThread
                if (w != null) weather = w else weatherAt = null
            }
        }.start()
    }

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Purpose: connect Directions to the existing cache before map readiness, with no composition service reads.
     * Invocation: onCreate; STARTED observation restarts after Settings and stops with the Activity.
     * Contract: identity-guarded callbacks cannot update or detach a newer Activity's owner; no new GPS service.
     * Visual: loading/permission/no-fix text and explicit Allow location/Settings recovery in Directions.
     * Verification: source and lifecycle ordering review; Android permission/recreation/UI acceptance pending. */
    private fun bindDirectionsLocation() {
        PlaceSearch.userProvider = cachedUserProvider
        Directions.bindLocation(directionsLocationOwner, {
            when (userPositionCache.availability) {
                PositionAvailability.Inactive, PositionAvailability.Loading -> DirectionsStatus.LocationLoading
                PositionAvailability.PermissionRequired -> DirectionsStatus.LocationPermission
                PositionAvailability.Unavailable, PositionAvailability.Ready -> DirectionsStatus.NoLocation
            }
        }, { settings ->
            if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                if (settings) {
                    val target = if (hasLocationPermission()) Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    returningFromLocationSettings = true
                    try { startActivity(target) } catch (_: ActivityNotFoundException) {
                        returningFromLocationSettings = false
                        Toast.makeText(this, "Android Settings couldn't be opened", Toast.LENGTH_LONG).show()
                    }
                } else {
                    userPositionCache.refreshPermission()
                    Directions.locationChanged(directionsLocationOwner)
                    onLocationTap()
                }
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { userPositionCache.position to userPositionCache.availability }.collect {
                    Directions.locationChanged(directionsLocationOwner)
                }
            }
        }
    }

    private fun hasFineLocation() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Purpose: Directions GO -> turn-by-turn on this same map (no new screen). One trip at a time.
     * Verification: compile only; device run pending. */
    private fun startNavigation(request: NavigationRequest) {
        if (!Slice1Deferred.navigation) { // TODO(slice 5): NativeMapHost native trip/UI bridge.
            Toast.makeText(this, "Turn-by-turn navigation returns in slice 5", Toast.LENGTH_LONG).show()
            return
        }
        DiagLog.post("DBG/nav startNavigation fine=${hasFineLocation()} navigating=$navigating ui=${navSession.ui.value.javaClass.simpleName} mapReady=${googleMap != null}")
        if (isFinishing || isDestroyed) return
        if (!navSession.bindRequest(request)) { DiagLog.post("nav go ignored: trip already active"); return }
        DiagLog.post("nav go same-screen sdk=${NavigationApi.getNavSDKVersion()} mode=${request.mode?.name} hasPlaceId=${request.placeId != null} stops=${request.stopIds.size}")
        FrameTrace.start(window, "go") // DBG/frame
        if (hasFineLocation()) navSession.initialize(this) else requestNavLocation()
    }

    private fun requestNavLocation() {
        if (isFinishing || isDestroyed || navSession.busy) return
        navSession.permissionRequested()
        navLocationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    /** Purpose: Back (or an error) -> stop the trip and turn this map back into the browse map,
     * flat and north-up, with the Directions sheet refetched (same as the old NavActivity return). */
    /**
     * NavNight — trip night mode from the ambient light sensor (user 2026-12-01: "night mode in nav should be based on
     * light sensor"). Listens only while navigating + resumed; NavigationView.setForceNightMode(FORCE_NIGHT/FORCE_DAY)
     * (API checked in navigation-8.1.0 jar). Hysteresis: night below LiveTune.navNightLux, day above navDayLux, and a
     * change must hold for navNightHoldMs (tunnels/shade don't flicker it); first reading applies at once.
     * Profile Auto enables this owner; manual Night/Day bypass it. Missing sensor uses SDK AUTO.
     * Stop retains the current SDK mode until teardown reapplies the persisted preference.
     */
    private val navNight = object : android.hardware.SensorEventListener {
        var resetAfterTeardown = false
        private var on = false; private var night: Boolean? = null; private var pending: Boolean? = null; private var since = 0L
        fun start() {
            if (on || MapsAppearance.mode != AppearanceMode.Auto) return
            val sm = getSystemService(android.hardware.SensorManager::class.java)
            val s = sm?.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT)
            if (s == null) { DiagLog.post("nav night: no light sensor -> AUTO"); deferredNavigationView?.setForceNightMode(com.google.android.libraries.navigation.ForceNightMode.AUTO); return }
            on = true; night = null; pending = null
            sm.registerListener(this, s, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
            DiagLog.post("nav night: light sensor on (${s.name})")
        }
        fun stop() {
            if (!on) return
            on = false
            getSystemService(android.hardware.SensorManager::class.java)?.unregisterListener(this)
            // Exit trace 2026-12-01 (1 AM): resetting to AUTO here turned the map dark for ~0.7 s while the exit camera
            // move ran (SDK nightMode=true until the nav UI teardown). Keep the last forced mode; AUTO after teardown.
            night = null; resetAfterTeardown = true
            DiagLog.post("nav night: light sensor off (AUTO after nav UI teardown)")
        }
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            if (!on || MapsAppearance.mode != AppearanceMode.Auto) return
            val lux = e.values[0]; val now = android.os.SystemClock.elapsedRealtime()
            val want = when { lux < LiveTune.navNightLux -> true; lux > LiveTune.navDayLux -> false; else -> night ?: false }
            if (want == night) { pending = null; return }
            if (night != null) {
                if (pending != want) { pending = want; since = now; return }
                if (now - since < LiveTune.navNightHoldMs) return
            }
            night = want; pending = null
            MapsAppearance.navigationNight = want
            navLayout?.setNight(want)
            deferredNavigationView?.setForceNightMode(if (want) com.google.android.libraries.navigation.ForceNightMode.FORCE_NIGHT else com.google.android.libraries.navigation.ForceNightMode.FORCE_DAY)
            DiagLog.post("nav night: lux=$lux -> ${if (want) "NIGHT" else "DAY"}")
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) = Unit
    }
    private var exitFitActive = false // exit overview move running: drawRoutes must not start its own fit
    private var exitFitWaiting = false // fresh routes arrived during the exit move -> re-check after it
    /** One camera move from the trip view to the Directions route overview; false = no route/panel (caller tilts back). */
    private fun exitFitToRoute(): Boolean {
        val map = googleMap ?: return false; val mv = mapView ?: return false
        val panel = directionsPanelBounds ?: return false
        val r = Directions.routes.getOrNull(Directions.selected) ?: return false
        if (Directions.place == null || r.points.isEmpty() || mv.width <= 0 || mv.height <= 0) return false
        val d = resources.displayMetrics.density
        val origin = IntArray(2); mv.getLocationInWindow(origin)
        val side = (24 * d).toInt(); val top = (100 * d).toInt(); val fitMargin = (32 * d).toInt()
        val bottom = (origin[1] + mv.height - panel.top).toInt().coerceIn(0, mv.height)
        if (mv.width <= side * 2 + fitMargin * 2 || mv.height <= top + bottom + fitMargin * 2) { DiagLog.post("DBG/exit single fit skipped: no room panel=$panel mv=${mv.width}x${mv.height} bottom=$bottom"); return false }
        applyMapPadding(map, side, top, side, bottom)
        val b = LatLngBounds.builder(); r.points.forEach { b.include(LatLng(it.first, it.second)) }
        val fit = ++routeFitSeq; routeFitInFlight = fit; exitFitActive = true; exitFitWaiting = false
        DiagLog.post("DBG/exit 3 single fit seq=$fit pts=${r.points.size} ms=${LiveTune.exitFitMs} pad=$side/$top/$bottom")
        val done = { how: String ->
            DiagLog.post("DBG/exit fit $how seq=$fit waiting=$exitFitWaiting")
            // Posted: onCancel runs inside the next animateCamera; camera work there throws (2026-12-01 crash).
            mapView?.post {
                if (fit == routeFitSeq) routeFitInFlight = 0
                exitFitActive = false
                teardownNavUi()
                if (exitFitWaiting) { exitFitWaiting = false; googleMap?.let { drawRoutes(it, viewportChanged = true) } }
            }
        }
        map.animateCamera(CameraUpdateFactory.newLatLngBounds(b.build(), fitMargin), LiveTune.exitFitMs, object : GoogleMap.CancelableCallback {
            override fun onFinish() { done("finish") }
            override fun onCancel() { done("cancel") }
        })
        return true
    }
    private fun endNavigation() {
        DiagLog.post("DBG/nav endNavigation navigating=$navigating")
        if (!navigating) return
        DiagLog.post("nav end (same screen) from=${navUi.javaClass.simpleName}")
        navLayout?.setRecenterVisible(false)
        FrameTrace.start(window, "end") // DBG/frame
        DiagLog.post("DBG/exit 1 endTrip")
        navSession.endTrip()
        DiagLog.post("DBG/exit 2 renderNav ui=${navSession.ui.value.javaClass.simpleName}")
        renderNav(navSession.ui.value)
        // Exit "hang" (trace 2026-12-01): tilt-back was cancelled ~140 ms in by the fresh-routes fit, and the deferred
        // Google UI teardown (52 ms stall) ran in that same frame. Now: ONE move straight to the route overview
        // (newLatLngBounds = bearing 0 + tilt 0 per CameraUpdateFactory docs); fresh routes wait for it; teardown after it.
        if (exitFitToRoute()) { DiagLog.post("DBG/exit 4 directions refetch"); Directions.navigationReturned(); DiagLog.post("DBG/exit 5 done"); return }
        DiagLog.post("DBG/exit 3 camera tilt-back map=${googleMap != null}")
        googleMap?.let { m -> m.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(m.cameraPosition).tilt(0f).bearing(0f).build()), object : GoogleMap.CancelableCallback {
            // Crash 2026-12-01 (CrashTrace+ACRA): onCancel runs synchronously inside the NEXT animateCamera (route fit);
            // setNavigationUiEnabled(false) moves the camera -> SDK throws "Camera moved during a cancellation".
            // Google: do not update/animate the camera from within a cancel callback -> run the teardown after it returns.
            override fun onFinish() { DiagLog.post("DBG/exit camera finish"); mapView?.post { teardownNavUi() } }
            override fun onCancel() { DiagLog.post("DBG/exit camera cancel"); mapView?.post { teardownNavUi() } }
        }) }
        DiagLog.post("DBG/exit 4 directions refetch")
        Directions.navigationReturned()
        DiagLog.post("DBG/exit 5 done")
    }

    /**
     * Purpose: drive the ONE map between browse and navigation from the retained trip state.
     * Invocation: session StateFlow (STARTED), map-ready (force), endNavigation.
     * Contract: Idle = browse (SDK nav UI off, iOS chrome shown). Any trip state hides the iOS chrome.
     * Guiding turns the SDK nav UI on in place and swings the camera into the SDK's tilted follow view
     * (Google Maps-style "reorient into nav", no new screen). Error = system toast + back to browse.
     * Verification: NavigationView/GoogleMap API contracts read 2026-12-01 + compile; on-device look UNVERIFIED.
     */
    private fun renderNav(state: NavigationUi, force: Boolean = false) {
        DiagLog.post("DBG/nav renderNav state=${state.javaClass.simpleName} prev=${navUi.javaClass.simpleName} force=$force mapReady=${googleMap != null} sdkUiNow=${deferredNavigationView?.isNavigationUiEnabled}")
        val changed = force || state != navUi
        navUi = state
        navigating = state != NavigationUi.Idle
        applyAppearance() // manual profile preference or existing Auto light-sensor behavior
        val mv = deferredNavigationView ?: return // TODO(slice 5): native navigation UI.
        // Smoothness (frame trace 2026-12-01): the SDK turns its own nav UI ON when the navigator connects (during Loading).
        // Forcing it OFF for Loading and back ON at Guiding rebuilt Google's whole nav UI right as the camera tilted
        // (5 frames of 31-72 ms at +482..+625 ms). Keep it on for the whole trip so it is built while the route loads.
        val sdkUi = navigating && state !is NavigationUi.Error
        if (changed) FrameTrace.mark("render ${state.javaClass.simpleName}") // DBG/frame
        val host = mapContainer
        val transitionStarted = System.nanoTime()
        if (Build.VERSION.SDK_INT >= 29) host?.suppressLayout(true)
        try {
        applyGuidanceFrame()
        // Loading owns padding once; Guiding changes only following, without another viewport/layout mutation.
        if (sdkUi) googleMap?.let { applyMapPadding(it, 0, 0, 0, 0) }
        if (mv.isNavigationUiEnabled != sdkUi) {
            if (sdkUi) FrameTrace.timed("setNavigationUiEnabled(true)") { mv.setNavigationUiEnabled(true) } // DBG/frame
            // End/X: nav UI disappears in this frame; Google's 13-23 ms teardown runs next frame (guarded: a new trip cancels it).
            else { navLayout?.hideNow(); uiTeardownPending = true; mv.postDelayed({ teardownNavUi() }, LiveTune.exitFitMs + 300L) } // teardown runs when the End camera move settles (endNavigation), 600 ms fallback
        }
        } finally { if (Build.VERSION.SDK_INT >= 29) host?.suppressLayout(false) }
        if (changed) DiagLog.post("perf: guidance frame+SDK transition state=${state.javaClass.simpleName} main=${(System.nanoTime() - transitionStarted) / 1e6}ms")
        if (state is NavigationUi.Error && changed) {
            DiagLog.post("nav error -> toast + browse: ${state.message}")
            Toast.makeText(this, state.message, Toast.LENGTH_LONG).show()
            endNavigation(); return
        }
        if (navigating && state !is NavigationUi.Error) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val map = googleMap ?: return
        if (!changed) return
        DiagLog.post("nav render ${state.javaClass.simpleName} sdkUi=$sdkUi")
        when (state) {
            NavigationUi.Guiding -> { FrameTrace.timed("followMyLocation(TILTED)") { map.deferredGoogleMap?.followMyLocation(GoogleMap.CameraPerspective.TILTED) } } // DBG/frame
            is NavigationUi.Loading -> drawRoutes(map) // removes app-drawn Directions lines
            is NavigationUi.Error -> Unit
            NavigationUi.Idle -> Unit
        }
    }

    /** Purpose/Invocation: renderNav or real system-inset changes set the retained NavigationView's margins once.
     * Contract: UI thread; equal four-edge values never reassign LayoutParams. The map is never detached/reparented.
     * Visual: equivalent to the former conditional systemBars padding. Verification: PSI/source; native layout span pending. */
    private fun applyGuidanceFrame() {
        val mv = mapView ?: return
        // Backup when no inset dispatch has reached the listener yet (same pattern as NavLayout attach): read root insets directly.
        if (navigating && systemBarInsets.all { it == 0 }) mapContainer?.let { c ->
            androidx.core.view.ViewCompat.getRootWindowInsets(c)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                ?.let { bars -> systemBarInsets = listOf(bars.left, bars.top, bars.right, bars.bottom) }
        }
        val next = if (navigating) systemBarInsets else listOf(0, 0, 0, 0)
        if (next == appliedGuidanceInsets) return
        val params = mv.layoutParams as? android.widget.FrameLayout.LayoutParams ?: return
        params.setMargins(next[0], next[1], next[2], next[3])
        guidanceFrameAt = System.nanoTime()
        mv.layoutParams = params
        appliedGuidanceInsets = next
        DiagLog.post("perf: guidance map frame requested insets=$next navigating=$navigating")
    }

    private fun onLocationTap() {
        DiagLog.post("location tap state=${locationState.name} granted=${hasLocationPermission()}")
        if (hasLocationPermission()) centerOnUser()
        else locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    @SuppressLint("MissingPermission") // only called after hasLocationPermission()
    private fun enableMyLocation() {
        googleMap?.deferredGoogleMap?.isMyLocationEnabled = true // TODO(slice 2): native browse dot/accuracy layer.
    }

    /** Centres on the newest last-known fix; if none, asks for one current fix (API 30+). */
    @SuppressLint("MissingPermission") // only called after hasLocationPermission()
    private fun centerOnUser() {
        if (!hasLocationPermission()) return
        enableMyLocation()
        val lm = getSystemService(LocationManager::class.java)
        val last = lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        if (last != null) { moveTo(last); return }
        DiagLog.post("no last-known location")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val provider = lm.getProviders(true).firstOrNull()
            if (provider == null) { DiagLog.post("no enabled location provider"); return }
            lm.getCurrentLocation(provider, null, mainExecutor) { loc ->
                if (loc != null) moveTo(loc) else DiagLog.post("getCurrentLocation returned null provider=$provider")
            }
        }
    }

    /** Purpose: fresh launch shows the user's area at once (was the 0,0 default off Africa, user 2026-12-01).
     * Invocation: getMapAsync on a fresh start only (recreation keeps MapView's own saved camera).
     * Contract: instant moveCamera to the newest last-known fix; no fix -> the existing centerOnUser one-shot fix. */
    @SuppressLint("MissingPermission") // permission checked first
    private fun startOnUser(map: NativeSlice1Map) {
        if (!hasLocationPermission()) { DiagLog.post("start camera: no location permission (stays at default)"); return }
        val lm = getSystemService(LocationManager::class.java)
        val last = lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        if (last == null) { DiagLog.post("start camera: no last-known fix -> centerOnUser"); centerOnUser(); return }
        userPositionCache.accept(last)
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(last.latitude, last.longitude), 15f))
        locationState = LocationState.Following
        MapChromeState.showRecenter = false
        DiagLog.post("start camera on ${last.provider} acc=${last.accuracy} ageS=${(System.currentTimeMillis() - last.time) / 1000} (instant)")
    }

    private fun moveTo(loc: Location) {
        userPositionCache.accept(loc)
        DiagLog.post("centre on ${loc.provider} acc=${loc.accuracy}")
        googleMap?.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(loc.latitude, loc.longitude), 15f))
        locationState = LocationState.Following
        MapChromeState.showRecenter = false
    }

    override fun onStart() { super.onStart(); userPositionCache.start() }
    // Purpose/Contract: Settings may pause without stopping in multi-window; explicitly reseed on return.
    // Invocation: onResume after the user-selected Settings action. Verification: runtime return path pending.
    override fun onResume() {
        super.onResume(); mapView?.onResume(); applyAppearance()
        window.decorView.post { PerfHint.start(window) } // ADPF CPU hint (PerfHint.kt), after attach so RenderThread exists
        if (returningFromLocationSettings) {
            returningFromLocationSettings = false
            userPositionCache.refreshPermission()
        }
    }
    override fun onPause() { PerfHint.stop(); navNight.stop(); cancelPlaceFlight("pause"); googleMap?.pause(); super.onPause() }
    // [C3/B02] Stop invalidates pending seeds and unregisters passive delivery; a destroyed activity cannot
    // retain its global provider callback. Identity check preserves a newer activity's registration.
    override fun onStop() { routeMotion.finish(); userPositionCache.stop(); super.onStop(); DiagLog.spill() } // spill: unsent log lines -> outbox
    override fun onDestroy() {
        routeMotion.clear()
        // [C4/B03] Invalidate replies before tearing down the UI, including already queued worker results.
        weatherDisposed = true
        weatherGeneration++
        if (PlaceSearch.userProvider === cachedUserProvider) PlaceSearch.userProvider = { null }
        Directions.unbindLocation(directionsLocationOwner)
        if (Directions.onStartNavigation === goHandler) Directions.onStartNavigation = {}
        userPositionCache.close()
        // Cancel pin callbacks before releasing the native host; later pin updates become no-ops.
        if (PlaceSearch.onMarkedChanged === markedPinsChanged) PlaceSearch.onMarkedChanged = {}
        markedPinsChanged = null
        resultPinMotion?.close(); resultPinMotion = null
        cancelPlaceFlight("destroy")
        boundsSettle?.let { mainHandler.removeCallbacks(it) }; boundsSettle = null
        mapCallbacksCleanup?.invoke(); mapCallbacksCleanup = null
        googleMap?.close(); googleMap = null
        mapView = null; mapContainer = null; super.onDestroy()
    }
    // NativeMapHost has no SDK memory-forwarding hook; renderer owns its internal resources.
    override fun onTrimMemory(level: Int) { super.onTrimMemory(level) }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); MapsAppearance.configurationChanged(newConfig); applyAppearance() }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); googleMap?.saveCamera(outState) }
}

/** Map style that hides every label (Map Modes "Labels" off, non-satellite modes). */
private const val TRANSIT_RULES = """{"featureType":"road","elementType":"geometry","stylers":[{"saturation":-100},{"lightness":25}]},""" +
    """{"featureType":"road","elementType":"labels.icon","stylers":[{"visibility":"off"}]},""" +
    """{"featureType":"poi.business","stylers":[{"visibility":"off"}]},""" +
    """{"featureType":"transit.line","elementType":"geometry","stylers":[{"visibility":"on"},{"weight":2.5}]},""" +
    """{"featureType":"transit.station","stylers":[{"visibility":"on"}]}"""
private const val NO_LABELS_RULE = """{"elementType":"labels","stylers":[{"visibility":"off"}]}"""
