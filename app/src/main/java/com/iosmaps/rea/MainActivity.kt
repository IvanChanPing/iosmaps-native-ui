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
import kotlin.math.roundToInt
import androidx.core.content.ContextCompat
import com.iosmaps.rea.Slice1CameraUpdates as CameraUpdateFactory
import com.iosmaps.renderer.demo.NativeMapHost
import com.iosmaps.renderer.demo.NativeRoutes
import com.iosmaps.renderer.demo.NativeMarkerLayer.Marker as NativeMarker
import com.iosmaps.renderer.demo.NativeMarkerLayer.Polyline
import com.google.android.gms.maps.GoogleMap
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.layout
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.viewinterop.AndroidView

/**
 * MainActivity — iOS Maps prototype home screen (launcher label "Maps").
 *
 * Slice 1b: the full-bleed browse surface is one NativeMapHost. NativeSlice1Map delegates camera,
 * projection, padding, listeners and location centering to it; Compose retains the existing chrome.
 * Slice 2b: result/marked/favourite/Home/Work pins and the browse My Location dot use native markers.
 * Built-in POI taps log unresolved selection until rendered-hit and place-identity APIs exist.
 * Slice 3b: Directions casing/stroke pairs and route-time label markers use the native host.
 * Slice 4: native Map/Satellite controls; unsupported traffic/labels/colour scheme requests log explicitly.
 * TODO(slice 4): glass snapshots; native traffic/label/hybrid/day-night rendering is unavailable.
 * Slice 5b: GO and restored live trips attach native guidance on this host; app-owned safety,
 * permissions, browse visibility and destination cards surround the native session.
 *
 * Diagnostics: every map stage auto-uploads to the box collector via [DiagLog]
 * (namespace iosmaps-map). Status: compile-only until built; on-device UNVERIFIED.
 */
class MainActivity : ComponentActivity() {
    private var mapView: NativeMapHost? = null
    private var mapContainer: android.widget.FrameLayout? = null
    private var mapCallbacksCleanup: (() -> Unit)? = null
    private var cameraRoutes = emptyList<RouteOption>()
    private var navigating by mutableStateOf(false) // Native trip shown -> browse chrome hidden.
    private val goHandler: (NavigationRequest) -> Unit = { startNavigation(it) }
    private var pendingNavigation by mutableStateOf<NavigationRequest?>(null)
    private var nativeRequestGeneration = 0L
    private var navPermissionPending = false
    private var nativeDestination: PlaceResult? = null
    private var safetyAlert by mutableStateOf(false)
    private var savedNavigation by mutableStateOf<NavigationRequest?>(null)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var boundsSettle: Runnable? = null

    // Register in the same order on every creation. Restored value state owns a delivered permission result.
    private val navLocationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        DiagLog.post("native nav location permission result=$result")
        userPositionCache.refreshPermission()
        if (!navPermissionPending || isFinishing || isDestroyed) return@registerForActivityResult
        navPermissionPending = false
        if (hasLocationPermission()) beginNativeTrip()
        else {
            pendingNavigation = null
            Toast.makeText(this, "Turn on Location Services to allow this app to determine your location.", Toast.LENGTH_LONG).show()
        }
    }
    private val navNotificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        DiagLog.post("native nav notification permission granted=$granted")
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
    private var browseLocationIcon: Bitmap? = null // immutable after off-main assembly; never recycled after publication
    private var browseLocationOccludedIcon: Bitmap? = null // same disc/anchor, with nav's hidden face colour and alpha
    private var browseLocationArtworkGeneration = 0L // stale worker results cannot replace a newer rule pair
    private var browseLocationArtworkJob: kotlinx.coroutines.Job? = null // latest rules replace pending assembly
    private var browseLocationMarker: NativeMarker? = null // decorative, unrelated to search/card selection
    private val directionsLocationOwner = Any()
    private var returningFromLocationSettings = false
    private var resultPinMotion: ResultPinMotion? = null // owns result-pin entrance, retention and fade-out
    private var markedPinsChanged: (() -> Unit)? = null // identity-protected callback, released with this map host
    // [C5/B12] Each route owns its retained native casing, clickable stroke and local geometry points.
    private data class RouteLabelIcon(val image: Bitmap, val width: Int, val height: Int)
    private data class RouteLabelTag(val route: RouteOption)
    // Perf (Codex list #1, 2026-12-01): label bitmaps are made on first placement (after the reveal), not in the
    // drawRoutes frame, and reused across route sets via routeLabelCache.
    private inner class RouteVisual(var route: RouteOption, val points: List<LatLng>, val casing: Polyline, val stroke: Polyline,
        val labelText: String, var label: NativeMarker? = null, var labelSelected: Boolean? = null) {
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
        mv.applyRefreshRate(this, com.iosmaps.rea.flyover.FlyoverRules.dbl("NATIVE_UI_HZ", 90.0).toInt()) // user 2026-12-08: 90 Hz max to save battery (90 or 60 only)
        mv.setOnRulesChanged { loadBrowseLocationIcon() } // existing attached rule observer, including a stationary map
        loadBrowseLocationIcon()
        map.onUserTouch = { cancelPlaceFlight("gesture") }
        map.restoreCamera(savedInstanceState)
        mv.attachTiles()
        val host = android.widget.FrameLayout(this).also { container ->
            mapContainer = container
            container.addView(mv, android.widget.FrameLayout.LayoutParams(-1, -1))
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
                applyNavigationInsets(insets)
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
                JankTrace.clear("camera") // DBG/jankstats
                if (navigating) { publishCamera(map); return }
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
        // TODO(slice 2/4): native POI identities and snapshots stay deferred; mode controls use the host.
        // Do not fake Google's map-loaded callback from construction, layout, camera idle or tile arrival.
        GlassBackdrop.onImage = { trackGlass(map, mv) }
        wireMapChrome(map)
        wirePlaceSearch(map)
        Directions.onRoutesChanged = { drawRoutes(map) }
        map.setOnPolylineClickListener { pl -> (pl.tag as? Int)?.let { Directions.select(it) } }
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
        mv.setNavigationEndListener { lat, lng, name -> nativeNavigationEnded(lat, lng, name) }
        restoreNativeNavigation(savedInstanceState)
        if (!navigating && pendingNavigation == null && savedInstanceState == null) startOnUser(map)
        androidx.core.view.ViewCompat.requestApplyInsets(host)
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) {
            snapshotFlow { MapsAppearance.mode to MapsAppearance.systemNight }.collect { applyAppearance() }
        } }
        setContent {
            androidx.compose.material3.MaterialTheme(colorScheme = if (MapsAppearance.night)
                androidx.compose.material3.darkColorScheme() else androidx.compose.material3.lightColorScheme()) {
            // One map for browsing AND turn-by-turn; it is not inside MainScreen so hiding the chrome never re-parents it.
            Box(Modifier.fillMaxSize()) {
            // Native guidance owns chrome safe areas; the map and geographic overlay remain full-bleed.
            AndroidView(factory = { host }, modifier = Modifier.fillMaxSize().dbgMeasure("mapView").dbgDraw("mapView"))
            // NativeMapView owns mode rendering; there is no second Google map or Flyover overlay.
            run { // MainScreen stays composed + measured during a trip, only UNPLACED (not drawn, not touchable): End no longer rebuilds it (trace 2026-12-01: 172 ms frame)
            val dbgBorn = remember { System.nanoTime() } // DBG/frame
            val dbgOnce = remember { booleanArrayOf(false) } // DBG/frame
            // During a trip MainScreen is placed off-screen (x = 2w): its drawing stays cached, so End only moves it back (trace: re-placing from unplaced = 51 ms draw in the X frame).
            Box(Modifier.fillMaxSize().dbgMeasure("MainScreen").dbgDraw("MainScreen").then(if (navigating) Modifier.clearAndSetSemantics {}.focusProperties { canFocus = false }.layout { m, c -> val p = m.measure(c); layout(p.width, p.height) { p.place(p.width * 2, 0) } } else Modifier).onPlaced { if (!dbgOnce[0]) { dbgOnce[0] = true; FrameTrace.mark("MainScreen compose->first placed ${(System.nanoTime() - dbgBorn) / 1_000_000}ms") } }) { DbgCompose("MainScreen") { MainScreen(
                mapMode = mapMode,
                locationState = locationState,
                onMapModeSelected = { mapMode = it; if (it == MapMode.Driving) trafficOn = true; applyMapMode() },
                onLocationTap = ::onLocationTap,
                weather = weather,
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
            BackHandler(enabled = !navigating && pendingNavigation != null) {
                nativeRequestGeneration++
                pendingNavigation = null; navPermissionPending = false; safetyAlert = false
            }
            if (navigating) BackHandler {
                mapView?.let { native ->
                    if (!native.closeNavigationSettingsForBack()) native.endNavigation()
                }
            }
            NativeNavigationPrompts(safetyAlert, {
                getSharedPreferences("ios-nav-settings", MODE_PRIVATE).edit().putBoolean("safetyAck", true).apply()
                safetyAlert = false
                pendingNavigation?.let { requestNativeTrip(it) }
            }, savedNavigation?.name, {
                val request = savedNavigation
                savedNavigation = null
                if (request != null) startNavigation(request)
            }, {
                savedNavigation = null
                mapView?.clearSavedTrip()
            })
            }
            }
        }
        DiagLog.post("mainScreen set")
    }

    /** Map Modes tiles: Explore/Driving/Transit share native Map; Satellite selects pure imagery.
     * Existing callbacks keep their selection/checked state. Traffic, Labels/hybrid and Transit emphasis
     * have no native control: report those requests without claiming a rendered layer.
     * Real base-mode changes cancel the app flight and adapter camera requests; guidance owns its own mode.
     * Check all tiles/switches and their DiagLog request/applied fields in the real UI. */
    private fun applyMapMode() {
        val map = googleMap ?: return
        if (navigating || map.host.isNavigating()) return
        val before = map.mapMode
        // 3D button (MapChromeState.buildings) picks the tilted variant: Map -> 3D (vector buildings),
        // Satellite -> Flyover (live photo-3D), as iOS does. NativeMapView.setMode owns the tilt change.
        val want3D = MapChromeState.buildings
        val requested = if (mapMode == MapMode.Satellite) {
            if (want3D) NativeMapHost.MODE_FLYOVER else NativeMapHost.MODE_SATELLITE
        } else {
            if (want3D) NativeMapHost.MODE_3D else NativeMapHost.MODE_MAP
        }
        if (before != requested) cancelPlaceFlight("map mode")
        map.setMapMode(requested)
        if (map.mapMode != before) publishCamera(map)
        map.requestTraffic(trafficOn)
        map.requestLabels(labelsOn)
        if (mapMode == MapMode.Transit) DiagLog.post("native transit emphasis requested=true applied=false unsupported=no-transit-style-switch")
        applyAppearance()
        DiagLog.post("applyMapMode ${mapMode.name} requested=$requested native=${map.mapMode} trafficRequested=$trafficOn labelsRequested=$labelsOn")
    }

    /** Profile Night/Day/Auto still styles Compose. The native map has no day/night style setter;
     * report the resolved request through the existing logger and retain its current palette.
     * Native guidance keeps its own system-configuration appearance; no forced-nav palette change.
     * Check profile choices and system-night changes; no map-colour parity is claimed. */
    private fun applyAppearance() {
        MapsAppearance.navigationNight = null
        val map = googleMap ?: return
        if (!navigating && !map.host.isNavigating()) map.requestMapNight(MapsAppearance.night)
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
        if (navigating) return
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
            if (flyCamera && !navigating) when (places.size) {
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
        map.setOnMarkerClickListener { marker -> // Native host dispatch for route labels and browse pins.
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
        // Confirmed unmatched browse taps: host already tried app pins, then clickable route lines.
        // No rendered-label hit or provider ID exists; never open a guessed card from coordinates/text.
        map.host.setTapListener { x, y ->
            if (!navigating) DiagLog.post("map tap unresolved poi: x=" + x.roundToInt() + " y=" + y.roundToInt() + " hitTest=false placeId=false")
        }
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
     * Native handles preserve the retained pair/label lifetime; host setters and nullable projection are source-reviewed.
     * Verification: source/API review; real native selection/close/camera acceptance follows implementation.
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
        if (replaced) {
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
                val casing = map.addPolyline(points).apply {
                    width = LiveTune.routeCasingDp * d; color = 0xFF004DE9.toInt(); zIndex = 2f
                    isVisible = false; isClickable = false
                }
                val stroke = map.addPolyline(points).apply {
                    width = LiveTune.routeStrokeDp * d; color = 0xFF9CC9F5.toInt(); zIndex = 1f
                    isVisible = true; isClickable = true; tag = i
                }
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
        if (navigating) return // Native guidance owns the trip viewport.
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
        routeLines.getOrNull(selected)?.let { visual ->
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
        if (!visible) {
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
     * Invocation: first placement lazily creates each selected/normal icon; later placement reuses the cache.
     * Contract: immutable software pixels, never recycled while retained; existing durationText and collision dimensions.
     * Verification: source/API review; native rendering and UI acceptance follow implementation. */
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
        return RouteLabelIcon(checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)), width, height)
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
        if (navigating || Directions.place == null || panel == null || padding == null || routeFitPending) {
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
        val onScreen = projection.visibleRegion.latLngBounds // Nullable before layout; each point projection is also checked below.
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
            val marker = visual.label ?: map.addMarker(anchor, icon.image).also {
                it.setAnchor(0.5f, 0.5f); it.title = "${durationText(visual.route.seconds)} route"
                it.tag = RouteLabelTag(visual.route); visual.label = it
            }
            marker.setPosition(anchor.latitude, anchor.longitude); marker.isVisible = true; marker.alpha = routeMotion.labelAlpha; marker.zIndex = if (selected) 11f else 10f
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
                MapChromeState.buildings = goTo3D
                applyMapMode() // native 3D / Flyover mode, tilt animated by the renderer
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
                snapshotFlow { Triple(userPositionCache.position, userPositionCache.availability, navigating) }.collect {
                    Directions.locationChanged(directionsLocationOwner)
                    updateBrowseLocation()
                }
            }
        }
    }

    /** GO retains the previewed native Drive selection while acknowledging safety or asking location.
     * Every delayed start rechecks the same route identity/generation gate; no destination-only fallback.
     * Unsupported mode/stops fail visibly; existing native trip phases remain owned by IosNavView. */
    private fun startNavigation(request: NavigationRequest) {
        if (isFinishing || isDestroyed || navigating || pendingNavigation != null || mapView?.isNavigating() == true) return
        if (request.mode != TravelMode.Drive) {
            Toast.makeText(this, "Native navigation currently supports Drive only. Walking and cycling details remain in Directions.", Toast.LENGTH_LONG).show()
            return
        }
        if (request.stopIds.size > 1) {
            Toast.makeText(this, "Native navigation does not yet support multiple destination stops.", Toast.LENGTH_LONG).show()
            return
        }
        if (nativeRoutesForStart(request) == null) return
        pendingNavigation = request
        savedNavigation = null
        resolveNativeDestination(request)
    }

    /** All Drive starts use Directions' authoritative identity/generation check. Missing data refuses
     * this pending launch only; it never ends an existing native session or chooses a replacement route.
     * User action: keep Directions and choose a shown route again; no automatic refetch or start. */
    private fun nativeRoutesForStart(request: NavigationRequest): List<NativeRoutes.Option>? {
        val message = Directions.nativeDriveError(request)
        if (message == null) return request.nativeRoutes
        nativeRequestGeneration++
        pendingNavigation = null; navPermissionPending = false; safetyAlert = false
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        return null
    }

    /** Reuse PlaceSearch's real place parser/transport on a worker; no route-endpoint approximation.
     * Generation and identity reject old replies after recreation, another request or destruction. */
    private fun resolveNativeDestination(request: NavigationRequest) {
        if (request.hasCoordinates) { requestNativeTrip(request); return }
        val id = request.placeId
        if (id.isNullOrBlank()) {
            pendingNavigation = null
            Toast.makeText(this, "This destination has no usable location.", Toast.LENGTH_LONG).show()
            return
        }
        val generation = ++nativeRequestGeneration
        Toast.makeText(this, "Finding destination…", Toast.LENGTH_SHORT).show()
        Thread {
            val place = PlaceSearch.resolveNavigationPlace(id)
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != nativeRequestGeneration || pendingNavigation !== request) return@runOnUiThread
                if (place == null || !place.lat.isFinite() || !place.lon.isFinite() || place.lat !in -90.0..90.0 || place.lon !in -180.0..180.0) {
                    pendingNavigation = null
                    Toast.makeText(this, "This destination couldn't be located. Try GO again.", Toast.LENGTH_LONG).show()
                } else {
                    val resolved = request.copy(lat = place.lat, lon = place.lon, hasCoordinates = true)
                    pendingNavigation = resolved
                    requestNativeTrip(resolved)
                }
            }
        }.start()
    }

    /** MapActivity's exact gate: safety first, then either location grant; notifications never block.
     * The same combined location/notification request is used when location is absent on API 33+. */
    private fun requestNativeTrip(request: NavigationRequest) {
        if (isFinishing || isDestroyed || pendingNavigation !== request || navigating) return
        if (nativeRoutesForStart(request) == null) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            // Restored onCreate work cannot launch permissions yet; foreground entry protects the location service.
            lifecycleScope.launch {
                var delivered = false
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    if (!delivered) { delivered = true; requestNativeTrip(request) }
                }
            }
            return
        }
        if (!getSharedPreferences("ios-nav-settings", MODE_PRIVATE).getBoolean("safetyAck", false)) {
            safetyAlert = true
            return
        }
        if (hasLocationPermission()) {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                navNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            beginNativeTrip()
        } else if (!navPermissionPending) {
            navPermissionPending = true
            val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) permissions += Manifest.permission.POST_NOTIFICATIONS
            navLocationPermission.launch(permissions.toTypedArray())
        }
    }

    /** Only an explicit accepted GO reaches the native host; LOCATING/FAILED/ARRIVED remain visible trips.
     * Cancel pending browse geometry/camera work before the host attaches its live camera/session. */
    private fun beginNativeTrip() {
        val request = pendingNavigation ?: return
        val native = mapView ?: return
        if (isFinishing || isDestroyed || navigating) return
        val options = nativeRoutesForStart(request) ?: return
        if (!request.hasCoordinates || !hasLocationPermission()) return
        if (!getSharedPreferences("ios-nav-settings", MODE_PRIVATE).getBoolean("safetyAck", false)) { safetyAlert = true; return }
        pendingNavigation = null; navPermissionPending = false; safetyAlert = false
        nativeDestination = destinationPlace(request)
        // Same keys consumed by NavSession.options and IosNavView's own Avoid controls.
        getSharedPreferences("ios-nav-settings", MODE_PRIVATE).edit()
            .putBoolean("MapsDefaultAvoidTollsKey", request.avoidTolls)
            .putBoolean("MapsDefaultAvoidHighwaysKey", request.avoidHighways).apply()
        prepareNativeTrip()
        native.startNavigation(request.lat, request.lon, request.name, false, options, request.nativeRouteIndex)
        DiagLog.post("native nav started")
    }

    private fun prepareNativeTrip() {
        navigating = true
        updateBrowseLocation() // hide before native.startNavigation publishes its own puck
        cancelPlaceFlight("native navigation")
        boundsSettle?.let { mainHandler.removeCallbacks(it) }; boundsSettle = null
        routeFitSeq++; routeFitInFlight = 0
        googleMap?.cancelCamera()
        googleMap?.let { drawRoutes(it); applyMapPadding(it, 0, 0, 0, 0) }
        window.currentFocus?.clearFocus()
        mapContainer?.let { androidx.core.view.ViewCompat.getWindowInsetsController(it)?.hide(androidx.core.view.WindowInsetsCompat.Type.ime()) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** Native End Route has already ended the session and restored its browse mode before this callback.
     * Close Directions, then use the existing PlaceSearch path; never refetch a route overview on End. */
    private fun nativeNavigationEnded(lat: Double, lng: Double, name: String?) {
        nativeRequestGeneration++
        pendingNavigation = null; navPermissionPending = false; safetyAlert = false; savedNavigation = null
        val retained = nativeDestination
        nativeDestination = null
        navigating = false
        updateBrowseLocation()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Directions.close()
        applyAppearance()
        if (lat.isFinite() && lng.isFinite() && lat in -90.0..90.0 && lng in -180.0..180.0) {
            val place = retained?.takeIf { it.lat == lat && it.lon == lng }
                ?: PlaceResult("marked:$lat,$lng", name ?: "Destination", null, null, lat, lng)
            PlaceSearch.openPlace(place)
        } else DiagLog.post("native nav ended without a live destination") // Native demo sentinel; never send NaN to PlaceSearch.
    }

    private fun destinationPlace(request: NavigationRequest): PlaceResult =
        PlaceSearch.results.firstOrNull { it.id == request.placeId && it.lat == request.lat && it.lon == request.lon }
            ?: PlaceResult(request.placeId ?: "marked:${request.lat},${request.lon}", request.name, null, null, request.lat, request.lon)

    /** Save destination values only; never serialize native routes, selected route geometry or tokens.
     * A running native session reattaches unchanged. A restored pending request must choose a preview again;
     * the ActivityResultRegistry may still deliver its old permission result, which is ignored after rejection. */
    private fun saveNativeRequest(request: NavigationRequest): Bundle = Bundle().apply {
        putString("id", request.placeId); putString("name", request.name)
        putDouble("lat", request.lat); putDouble("lng", request.lon)
        putBoolean("tolls", request.avoidTolls); putBoolean("highways", request.avoidHighways)
    }
    private fun readNativeRequest(state: Bundle): NavigationRequest = NavigationRequest.forGo(
        state.getString("id"), state.getString("name").orEmpty(),
        state.getDouble("lat", Double.NaN) to state.getDouble("lng", Double.NaN), TravelMode.Drive, null,
        emptyList(), emptyList(), emptyList(), emptyList(), state.getBoolean("tolls"), state.getBoolean("highways"))

    /** Reattach the process session before offering process-death resumption; do not start a duplicate trip.
     * A pending permission/consent request is restored only when no live trip exists. */
    private fun restoreNativeNavigation(state: Bundle?) {
        val native = mapView ?: return
        nativeDestination = state?.getBundle("native.active")?.let { destinationPlace(readNativeRequest(it)) }
        googleMap?.cancelCamera()
        googleMap?.let { applyMapPadding(it, 0, 0, 0, 0) }
        if (native.resumeRunningNavigation()) {
            // Attachment already owns the camera; only change app visibility/flags after this point.
            navigating = true
            googleMap?.let { drawRoutes(it) }
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            return
        }
        pendingNavigation = state?.getBundle("native.pending")?.let { readNativeRequest(it) }
        navPermissionPending = pendingNavigation != null && state?.getBoolean("native.permission") == true
        val pending = pendingNavigation
        if (pending != null) {
            nativeRoutesForStart(pending) // Bundle deliberately contains no native route references: show recovery text.
            return
        }
        val saved = native.savedTrip() ?: return
        // NativeMapHost delegates the exact Object[]{Double latitude, Double longitude, String name} contract.
        val lat = saved[0] as Double; val lng = saved[1] as Double; val name = saved[2] as String
        if (lat.isFinite() && lng.isFinite() && lat in -90.0..90.0 && lng in -180.0..180.0) {
            val settings = getSharedPreferences("ios-nav-settings", MODE_PRIVATE)
            savedNavigation = NavigationRequest.forGo(null, name, lat to lng, TravelMode.Drive, null,
                emptyList(), emptyList(), emptyList(), emptyList(),
                settings.getBoolean("MapsDefaultAvoidTollsKey", false), settings.getBoolean("MapsDefaultAvoidHighwaysKey", false))
        }
    }

    /** Mirror MapActivity tappable-element detection: gesture navigation protects tray geometry;
     * three-button navigation protects controls by the full bottom system-bar inset. */
    private fun applyNavigationInsets(insets: androidx.core.view.WindowInsetsCompat) {
        val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        val buttons = if (Build.VERSION.SDK_INT >= 29) insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.tappableElement()).bottom else bars.bottom
        mapView?.setNavigationInsets(bars.left, bars.top, bars.right, bars.bottom, if (buttons > 0) bars.bottom else 0)
    }

    private fun onLocationTap() {
        DiagLog.post("location tap state=${locationState.name} granted=${hasLocationPermission()}")
        if (hasLocationPermission()) centerOnUser()
        else locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    /** My Location (browse): reuse ios_puck_circle.png and NavMapOverlay.drawCarDisc's r84/r77 geometry.
     * Invocation: host creation and its existing live-rule observer. Decode/assembly run on IO; publish an
     * immutable pair together. Cancellation prevents stale artwork publication; current fix/trip state wins.
     * Hidden art shares NAV_PUCK_OCCLUDED_CIRCLE_COLOR / NAV_PUCK_OCCLUDED_ALPHA with nav; normal LiveTune
     * size/colour and location ownership are unchanged. Whole-disc alpha is baked once, including rim/shadow. */
    private fun loadBrowseLocationIcon() {
        val generation = ++browseLocationArtworkGeneration
        browseLocationArtworkJob?.cancel()
        val diameter = LiveTune.browseLocationDiameterDp.coerceIn(1f, 64f) * resources.displayMetrics.density
        val color = LiveTune.browseLocationColor
        val rules = com.iosmaps.rea.flyover.FlyoverRules
        val occCircle = rules.dbl("NAV_PUCK_OCCLUDED_CIRCLE_COLOR", 0xFF719DDFL.toDouble()).toLong().toInt()
        val occAlpha = (255f * rules.dbl("NAV_PUCK_OCCLUDED_ALPHA", 0.6).coerceIn(0.0, 1.0).toFloat()).roundToInt()
        val appAssets = applicationContext.assets
        browseLocationArtworkJob = lifecycleScope.launch {
            try {
                val icons = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val art = appAssets.open("ios_puck_circle.png").use {
                        android.graphics.BitmapFactory.decodeStream(it)
                    } ?: throw java.io.IOException("puck-circle decode returned null")
                    // Existing 192px artwork: outer disc r84, blue face r77; preserve the original shadow.
                    val side = kotlin.math.ceil((diameter * 192f / 168f).toDouble()).toInt()
                    fun disc(circle: Int, opacity: Int): Bitmap {
                        val raster = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(raster)
                            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                            val save = if (opacity < 255) canvas.saveLayerAlpha(null, opacity) else -1
                            canvas.drawBitmap(art, null, android.graphics.RectF(0f, 0f, side.toFloat(), side.toFloat()), paint)
                            paint.color = circle
                            canvas.drawCircle(side / 2f, side / 2f, side * 77f / 192f, paint)
                            if (save >= 0) canvas.restoreToCount(save)
                            return raster.copy(Bitmap.Config.ARGB_8888, false)
                                ?: throw java.io.IOException("puck-circle copy returned null")
                        } finally {
                            raster.recycle() // only unpublished temporary images
                        }
                    }
                    try {
                        disc(color, 255) to disc(occCircle, occAlpha)
                    } finally {
                        art.recycle() // decoded source is never published
                    }
                }
                if (isFinishing || isDestroyed || generation != browseLocationArtworkGeneration) return@launch
                browseLocationIcon = icons.first
                browseLocationOccludedIcon = icons.second
                updateBrowseLocation()
            } catch (e: java.io.IOException) {
                DiagLog.post("browse location artwork unavailable: " + e.javaClass.simpleName)
            }
        }
    }

    /** Blue My Location dot while browsing; never recentres or changes location-follow mode.
     * Invocation: STARTED cache collector, permission/recenter, trip entry/end and icon readiness.
     * Contract: UI thread; coarse OR fine grant plus Ready fix; null/denied/stopped/trip state hides it.
     * NativeMarkerLayer supplies projection/invalidation. Decorative artwork never masks a pin/route tap.
     * No accuracy ring/heading is fabricated from the coordinate-only cache.
     * Acceptance: deny/grant, pan, passive updates, stop/start, GO/End and running-trip recreation. */
    private fun updateBrowseLocation() {
        val map = googleMap
        val fix = userPositionCache.position?.takeIf {
            !navigating && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                userPositionCache.availability == PositionAvailability.Ready && hasLocationPermission()
        }
        val icon = browseLocationIcon
        if (map == null || fix == null || icon == null) {
            browseLocationMarker?.isVisible = false
            return
        }
        val marker = browseLocationMarker ?: map.addMarker(LatLng(fix.first, fix.second), icon).also {
            it.setGeometry(com.iosmaps.renderer.demo.NativeMarkerLayer.Geometry.GROUND_DISC)
            it.setAnchor(0.5f, 0.5f); it.rotation = 0f; it.isClickable = false; it.title = "My Location"
            browseLocationMarker = it
        }
        marker.setIcon(icon)
        marker.setOccludedIcon(browseLocationOccludedIcon)
        marker.setPosition(fix.first, fix.second)
        marker.isVisible = true
    }

    private fun enableMyLocation() {
        updateBrowseLocation()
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
        if (navigating) return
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
    override fun onPause() { PerfHint.stop(); cancelPlaceFlight("pause"); googleMap?.pause(); super.onPause() }
    // [C3/B02] Stop invalidates pending seeds and unregisters passive delivery; a destroyed activity cannot
    // retain its global provider callback. Identity check preserves a newer activity's registration.
    override fun onStop() { browseLocationMarker?.isVisible = false; routeMotion.finish(); userPositionCache.stop(); super.onStop(); DiagLog.spill() } // spill: unsent log lines -> outbox
    override fun onDestroy() {
        nativeRequestGeneration++
        routeMotion.clear()
        // [C4/B03] Invalidate replies before tearing down the UI, including already queued worker results.
        weatherDisposed = true
        weatherGeneration++
        if (PlaceSearch.userProvider === cachedUserProvider) PlaceSearch.userProvider = { null }
        Directions.unbindLocation(directionsLocationOwner)
        if (Directions.onStartNavigation === goHandler) Directions.onStartNavigation = {}
        userPositionCache.close()
        browseLocationArtworkGeneration++
        browseLocationArtworkJob?.cancel(); browseLocationArtworkJob = null
        browseLocationMarker?.remove(); browseLocationMarker = null
        browseLocationIcon = null; browseLocationOccludedIcon = null // release by reachability, never recycle published images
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
    // Same filter as the test app's MapActivity: UI hidden / background / running low or critical -> trim map tiles.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < TRIM_MEMORY_UI_HIDDEN && level != TRIM_MEMORY_RUNNING_LOW && level != TRIM_MEMORY_RUNNING_CRITICAL) return
        googleMap?.trimMemory(level)
    }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); MapsAppearance.configurationChanged(newConfig); applyAppearance() }
    override fun onSaveInstanceState(outState: Bundle) {
        pendingNavigation?.let { outState.putBundle("native.pending", saveNativeRequest(it)) }
        outState.putBoolean("native.permission", navPermissionPending)
        nativeDestination?.let { place ->
            val request = NavigationRequest.forGo(place.id.takeUnless(::isMarkedId), place.name, place.lat to place.lon,
                TravelMode.Drive, null, emptyList(), emptyList(), emptyList(), emptyList())
            outState.putBundle("native.active", saveNativeRequest(request))
        }
        super.onSaveInstanceState(outState)
        googleMap?.saveCamera(outState)
    }
}

