package com.iosmaps.renderer.demo;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

/**
 * NativeMapHost — the map layer between the iOS-style UI app (com.iosmaps.rea) and the native iOS-tile renderer.
 * One public view that the UI places where Google's NavigationView used to be. It owns the full-bleed NativeMapView,
 * the NavMapOverlay (route line / car / pins, which also owns the native camera, touch and tap slots) and the TileStore,
 * and offers the camera/projection/padding/listener surface the UI used from GoogleMap (slice 1 of the port,
 * docs/PORT_JOURNAL.md; Google API map: docs/GOOGLE_API_INVENTORY.md section 1).
 *
 * Lives in package com.iosmaps.renderer.demo inside :map's own sources because the renderer members it needs
 * (setNavCamera, latLngToScreen, screenToLatLng, zoomValue, bearingRad, listeners, NavMapOverlay) are package-private,
 * while the shared renderer now also owns same-frame browse composition through NavGlLayer.
 *
 * Units (same as Google's camera so UI call sites keep their meaning):
 *   zoom   = Google-style zoom level; native scale = density * 2^(zoom - 13) (native world = 2^21 * scale px, Google world
 *            = 256 * 2^zoom * density px; also NavMapOverlay.zoomLevel's 17 + log2(scale / (16 * density))).
 *   tilt   = degrees from straight down (native pitch radians, max NativeMapView.MAX_PITCH = 60 deg).
 *   bearing= degrees clockwise from north (native bearingRad is the same direction: NavMapOverlay heading-up sets bearing = course).
 *   target = the ground point at the centre of the padded viewport (Google semantics of setPadding).
 *
 * iOS behaviour (REA, VectorKit 24B156 session 12063, memory reference_ios_camera_animation_rea_2026_12_07):
 *   animated moves use VKAnimationCurveEaseInOut = CAMediaTimingFunction easeInEaseOut = cubic-bezier(0.42, 0, 0.58, 1)
 *   (-[VKMapCameraController _animateToPosition:...] 0x1b6a7816c default curve; control points from Apple's docs);
 *   default duration = -[VKMapCameraController durationToAnimateToMapRegion:] 0x1b6af3830: clamp(1300 * |delta camera
 *   position| in normalized world units, 0.2 s, 1.0 s); duration <= 0 jumps and reports finished.
 *   The camera position used here is OUR camera (eye at (h/2)/tan(FOV/2) px above the ground centre, FOV = renderer's 30 deg),
 *   so the distance metric is iOS's formula applied to the native camera, not VectorKit's own altitude model.
 *
 * Camera events (Google-style): onMoveStarted(reason) once per motion (REASON_GESTURE when a finger is/was down,
 * REASON_API_ANIMATION during animateCamera/fitBounds, REASON_DEVELOPER_ANIMATION otherwise), onMove on every published
 * camera that actually changed, onIdle IDLE_MS after the last change with no finger down and no animation running
 * (native pan glide and zoom tweens keep it moving until they stop). Touches are OBSERVED in dispatchTouchEvent, never
 * consumed, so the native gestures and NavMapOverlay keep working unchanged.
 *
 * Observability: every move-start/idle/animate/fit decision is logged through the renderer's DiagLog ("host ...").
 * Status: compile-only in CI; on-device behaviour UNVERIFIED until the UI is wired to it (slice 1b).
 */
public final class NativeMapHost extends FrameLayout {
    public static final int REASON_GESTURE = 1, REASON_API_ANIMATION = 2, REASON_DEVELOPER_ANIMATION = 3;
    public static final int MODE_MAP = NativeMapView.MODE_MAP, MODE_3D = NativeMapView.MODE_3D,
            MODE_FLYOVER = NativeMapView.MODE_FLYOVER, MODE_SATELLITE = NativeMapView.MODE_SATELLITE;
    private static final long IDLE_MS = 120;
    /** iOS VKAnimationCurveEaseInOut = CAMediaTimingFunction easeInEaseOut (Apple docs: control points (0.42,0) (0.58,1)). */
    private static final PathInterpolator IOS_EASE_IN_OUT = new PathInterpolator(0.42f, 0f, 0.58f, 1f);

    /** Immutable camera in Google units (see class doc). */
    public static final class Camera {
        public final double lat, lng; public final float zoom, tilt, bearing;
        public Camera(double lat, double lng, float zoom, float tilt, float bearing) {
            this.lat = lat; this.lng = lng; this.zoom = zoom; this.tilt = tilt; this.bearing = bearing;
        }
        @Override public String toString() {
            return String.format(java.util.Locale.US, "(%.6f,%.6f z%.2f t%.1f b%.1f)", lat, lng, zoom, tilt, bearing);
        }
    }
    public interface CameraListener { void onMoveStarted(int reason); void onMove(); void onIdle(); }
    public interface AnimationCallback { void onFinish(); void onCancel(); }
    public interface LongPressListener { void onLongPress(double lat, double lng); }
    /** Confirmed single tap in this view's pixels (marker hit-testing is the caller's job). */
    public interface TapListener { void onTap(float x, float y); }

    private final NativeMapView map;
    private final NavMapOverlay overlay;
    private final IosNavView navView;
    private int modeBeforeNav = -1;
    private static final long NAV_PREVIEW_FADE_MS = 450;   // iOS nav-entry transition 0.45 s (REA)
    private NavigationEndListener navigationEndListener;
    private final NativeMarkerLayer markers;
    private NativeMarkerLayer.MarkerClickListener markerClickListener;
    private NativeMarkerLayer.PolylineClickListener polylineClickListener;
    private final float density;
    private final GestureDetector tapDetector;
    private TileStore tiles;
    private CameraListener cameraListener;
    private LongPressListener longPressListener;
    private TapListener tapListener;
    private Runnable userTouchListener;
    private int padL, padT, padR, padB;
    // animating is declared here, before the idleCheck lambda that reads it (JLS 8.3.3 forward-reference rule: a lambda
    // in a field initializer may not name a field declared below it).
    private boolean fingerDown, touchedSinceIdle, moving, animating;
    private double lastLat = Double.NaN, lastLng = Double.NaN; private float lastScale = Float.NaN, lastPitch = Float.NaN, lastBearing = Float.NaN;

    public NativeMapHost(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        map = new NativeMapView(context);
        addView(map, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        markers = new NativeMarkerLayer(context, map);   // nondrawing model facade; browse pixels belong to map GL
        overlay = new NavMapOverlay(context, map);   // draws only; touches fall through to the map (MapActivity contract)
        addView(overlay, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        overlay.setOnCamera(this::onCameraPublished);   // the overlay owns map.setCameraListener and forwards it here
        // (slice 5a: reinstallCameraHook() keeps this alive across nav start/stop, which overwrite the slot)
        map.setLongPressListener((lat, lng) -> { if (longPressListener != null) longPressListener.onLongPress(lat, lng); });
        tapDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                // Preserve marker -> preview line -> map precedence, using geometry from one requested GL draw.
                final float hostX = e.getX(), hostY = e.getY(); // never retain the recycled MotionEvent in a callback
                markers.pick(hostX - map.getLeft(), hostY - map.getTop(), (hit, line) -> {
                    if (hit != null) {
                        DiagLog.log("host marker tap title=" + hit.getTitle());
                        if (markerClickListener != null) markerClickListener.onMarkerClick(hit);
                    } else if (line != null) {
                        DiagLog.log("host polyline tap tag=" + line.getTag());
                        if (polylineClickListener != null) polylineClickListener.onPolylineClick(line);
                    } else if (tapListener != null) tapListener.onTap(hostX, hostY);
                });
                return true;
            }
        });
        // Slice 5a: the native app's turn-by-turn screen, exactly as MapActivity builds it (GONE until a trip starts;
        // frosted glass samples this map). Added last so its sign/tray sit above pins and route overlay.
        navView = new IosNavView(context);
        navView.setVisibility(View.GONE);
        navView.setGlassMap(map);
        addView(navView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        navView.setOnEnd(this::endNavigationFromView);
        DiagLog.log("host created density=" + density);
    }

    // ---------------------------------------------------------------- tiles + lifecycle (MapActivity's sequence)

    /** Creates the TileStore exactly like MapActivity (assets + permanent filesDir/native-tiles cache) and attaches it. */
    public void attachTiles() {
        if (tiles != null) return;
        tiles = new TileStore(getContext().getAssets(), new java.io.File(getContext().getFilesDir(), "native-tiles"), status -> {
            if (status != null) DiagLog.log("host tiles " + status);
            map.refreshVisible();
        });
        map.setTileStore(tiles);
    }
    public void onResume() {
        NavGlLayer.trace("mapLifecycle resume preserve=" + map.getPreserveEGLContextOnPause());
        map.onResume(); map.refreshVisible();
    }
    /** Purpose: forward Android's memory signal like the test app's MapActivity (OOM fix 865020b): drop decoded tiles
     * and GPU tiles not on screen. Invocation: Activity.onTrimMemory on the UI thread. */
    public void trimMemory(int level) {
        if (tiles != null) tiles.trimMemory(level);
        map.trimMemory(level);
    }
    /** Purpose: screen refresh rate for the map, ported from the test app's MapActivity.applyRefreshRate (b7c28c1).
     * Its FrameDiag log showed the phone holding the map window at 60 Hz although it supports 60/90/120, so every frame
     * waited for a 60 Hz slot. Pins the window to the display mode with {@code hz} at the current resolution
     * (preferredDisplayModeId) and asks the map surface for the same rate. Invocation: MainActivity.onCreate, UI thread;
     * hz comes from live hook NATIVE_UI_HZ (default 90; anything above 60 becomes 90, 60 or below becomes 60, 0 = system default). Logs "refreshRate pick/now". */
    public void applyRefreshRate(android.app.Activity activity, int hz) {
        if (hz <= 0) return;
        hz = hz > 60 ? 90 : 60;   // user 2026-12-08: 90 Hz is the fastest (battery); only 90 or 60
        android.hardware.display.DisplayManager dm = activity.getSystemService(android.hardware.display.DisplayManager.class);
        android.view.Display display = dm == null ? null : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
        int modeId = 0;
        if (display != null) {
            android.view.Display.Mode current = display.getMode();
            for (android.view.Display.Mode m : display.getSupportedModes())
                if (m.getPhysicalWidth() == current.getPhysicalWidth() && m.getPhysicalHeight() == current.getPhysicalHeight()
                        && Math.abs(m.getRefreshRate() - hz) < 1f) { modeId = m.getModeId(); break; }
        }
        android.view.WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
        lp.preferredDisplayModeId = modeId;
        activity.getWindow().setAttributes(lp);
        map.setFrameRateHz(hz);
        DiagLog.log("refreshRate pick hz=" + hz + " modeId=" + modeId);
        if (display != null) map.postDelayed(() -> DiagLog.log("refreshRate now hz=" + display.getRefreshRate()), 1000);
    }
    public void onPause() {
        NavGlLayer.trace("mapLifecycle pause preserve=" + map.getPreserveEGLContextOnPause());
        cancelAnimation(true); markers.cancelPick(); map.onPause();
    }
    public void saveCamera(Bundle state) { map.saveCamera(state); }
    public void restoreCamera(Bundle state) { map.restoreCamera(state); }
    /** Releases tile work; does not end a live NavSession trip (same split as MapActivity.onDestroy). */
    public void release() {
        overlay.setOnRulesChanged(null); // release the app artwork callback with this host
        cancelAnimation(true); cancelBrowseFade(); markers.release();
        navView.release();   // MapActivity.onDestroy: stops TTS/clock; a LIVE trip keeps running in NavService
        reinstallCameraHook();
        if (tiles != null) { tiles.close(); tiles = null; }
    }

    // ---------------------------------------------------------------- navigation (slice 5a, native app's live trips)
    // Mirrors MapActivity.beginTrip/attachLive/enterNavMap/leaveNavMap/setOnEnd 1:1 (renderer-core MapActivity.java).
    // Permissions, the one-time 'Getting There Safely' alert and the place card after End Route stay with the app UI.

    /** destLat/destLng NaN and destName null when no live session was attached (the native demo trip). */
    public interface NavigationEndListener { void onNavigationEnded(double destLat, double destLng, String destName); }
    public void setNavigationEndListener(NavigationEndListener l) { navigationEndListener = l; }

    /** Starts a live GPS trip (NavSession + NavService) to the destination; steps = iOS 'Steps' mode (no voice). */
    public void startNavigation(double lat, double lng, String name, boolean steps) {
        cancelAnimation(true);
        NavSession s = NavSession.start(getContext(), lat, lng, name, steps);
        attachLive(s);
    }

    /** Slice 5d: drive EXACTLY the route picked in Directions. routes = the previewed NativeRoutes set (same objects the
     * preview drew), picked = its index; the others become the trip's alternates. Invalid input falls back to the
     * normal native fetch (NavSession.startWithRoutes logs it) — never a silent different route. */
    public void startNavigation(double lat, double lng, String name, boolean steps, java.util.List<NativeRoutes.Option> routes, int picked) {
        cancelAnimation(true);
        boolean ok = routes != null && picked >= 0 && picked < routes.size();
        DiagLog.log("host nav start picked=" + picked + " of " + (routes == null ? 0 : routes.size()) + " ok=" + ok);
        NavSession s = NavSession.startWithRoutes(getContext(), lat, lng, name, steps, ok ? NativeRoutes.ordered(routes, picked) : null);
        attachLive(s);
    }

    /** Re-shows a live trip that is still running (Activity recreated, or reopened from the notification). */
    public boolean resumeRunningNavigation() {
        NavSession running = NavSession.current();
        if (running == null || running.isEnded()) return false;
        attachLive(running);
        return true;
    }

    /** {lat, lng, name} of a trip that was running when the process died (MapActivity 'Resume Route to …'), or null. */
    public Object[] savedTrip() { return NavSession.savedTrip(getContext()); }
    public void clearSavedTrip() { NavSession.clearSavedTrip(getContext()); }

    public boolean isNavigating() { return navView.isLive() || navView.getVisibility() == View.VISIBLE; }
    /** Back closes the nav 'Voice & Settings' sheet first (MapActivity.onBackPressed). */
    public boolean closeNavigationSettingsForBack() { return navView.closeSettingsForBack(); }
    /** App Back historically ends the trip. Reuse the same view/service/listener path as End Route. */
    public void endNavigation() { if (isNavigating()) endNavigationFromView(); }
    /** System bar bottom inset and whether 3-button navigation is present (MapActivity insets listener). */
    public void setNavigationInsets(int bottom, int buttons) { navView.setNavigationInsets(bottom, buttons); }
    /** MapActivity pads its UI left/top/right and cancels bottom padding for the nav view.
     * This host is already full-bleed: margin only the nav chrome; map/route pixels stay window-sized.
     * Invocation: app system-inset dispatch. Existing two-argument callers retain their contract. */
    public void setNavigationInsets(int left, int top, int right, int bottom, int buttons) {
        LayoutParams lp = (LayoutParams) navView.getLayoutParams();
        if (lp.leftMargin != left || lp.topMargin != top || lp.rightMargin != right || lp.bottomMargin != 0) {
            lp.setMargins(left, top, right, 0);
            navView.setLayoutParams(lp);
        }
        setNavigationInsets(bottom, buttons);
    }

    private void attachLive(NavSession s) {
        overlay.setDroppedPin(null);
        // User 2026-12-07 "Pins disappear in nav": browse pins and Directions preview lines (all on NativeMarkerLayer)
        // hide for the whole trip, incl. resume after Activity recreation; endNavigationFromView shows them again.
        // User 2026-12-07 "the blue line drawn in the Directions card should seamlessly transition to the blue nav line":
        // the nav route line is drawn first in map GL, then the browse channel fades out over it instead of vanishing. 0.45 s ease-in-out = iOS ModeTransitionController.transitionDuration
        // (REA Maps 24B156, memory reference_ios_nav_entry_transition_045s). With the picked route handed to the trip
        // (startNavigation routes+picked) both lines share one geometry, so only the line style changes.
        markers.setTappable(false);
        fadeBrowseOut();
        if (!s.stepsOnly) enterNavMap();   // Steps mode stays on the flat map (rc1 simrc-0037)
        navView.startLive(s, overlay);
        reinstallCameraHook();   // startLive replaced the overlay's single camera slot with the compass redraw
        DiagLog.log("host nav attach dest=" + s.destName + " steps=" + s.stepsOnly);
    }

    /** Purpose: carry the existing 450 ms preview fade into GL group opacity without changing marker alpha.
     * Invocation: attachLive/end/release. Contract: explicit duration/easing; each update publishes alpha via the
     * model facade. A generation prevents canceled older fade completions from hiding a newer browse state.
     * Visual: navigation beneath the fading preview, with the existing iOS ease-in-out curve.
     * Verification: publication/lifecycle source review; device transition acceptance is separate. */
    private android.animation.ValueAnimator browseFade;
    private long browseFadeGeneration;
    private void cancelBrowseFade() {
        browseFadeGeneration++;
        android.animation.ValueAnimator old = browseFade; browseFade = null;
        if (old != null) old.cancel();
    }
    private void fadeBrowseOut() {
        cancelBrowseFade();
        if (markers.getVisibility() != View.VISIBLE || markers.getAlpha() <= 0f) {
            markers.setVisibility(View.GONE); return;
        }
        final long generation = browseFadeGeneration;
        android.animation.ValueAnimator fade = android.animation.ValueAnimator.ofFloat(markers.getAlpha(), 0f);
        browseFade = fade;
        fade.setDuration(NAV_PREVIEW_FADE_MS); fade.setInterpolator(IosNavView.IOS_EASE_IN_OUT);
        fade.addUpdateListener(value -> {
            if (generation == browseFadeGeneration) markers.setAlpha((Float) value.getAnimatedValue());
        });
        fade.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (generation != browseFadeGeneration) return;
                browseFade = null;
                if (isNavigating()) markers.setVisibility(View.GONE);
            }
        });
        fade.start();
    }

    private void endNavigationFromView() {
        NavSession ended = NavSession.current();   // read before the trip ends
        navView.stop();   // ends the live trip (NavSession.end -> NavService stops)
        reinstallCameraHook();   // stop() cleared the overlay camera slot
        leaveNavMap();
        overlay.setDroppedPin(null);
        IosNavView.fade(navView, false);
        cancelBrowseFade();
        markers.setAlpha(1f); markers.setVisibility(View.VISIBLE); markers.setTappable(true);   // browse pins/routes back after End Route
        DiagLog.log("host nav ended dest=" + (ended == null ? "demo" : ended.destName));
        if (navigationEndListener != null) {
            if (ended != null) navigationEndListener.onNavigationEnded(ended.destLat, ended.destLng, ended.destName);
            else navigationEndListener.onNavigationEnded(Double.NaN, Double.NaN, null);
        }
    }

    /** NavMapOverlay has ONE onCamera slot; IosNavView sets it to compass::invalidate in startLive and clears it in
     * detachSession (called only from start/stop/release/startLive). Keep the host's camera events (pins, idle,
     * move-started) AND the compass redraw by installing a combined hook after each of those calls. */
    private void reinstallCameraHook() {
        java.util.ArrayList<View> found = new java.util.ArrayList<>();
        navView.findViewsWithText(found, "Compass", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        final View compass = found.isEmpty() ? null : found.get(0);
        overlay.setOnCamera(() -> { onCameraPublished(); if (compass != null) compass.invalidate(); });
    }

    private void enterNavMap() {
        if (modeBeforeNav >= 0) return;
        modeBeforeNav = map.mode();
        map.setMode(IosNavView.navMapMode(getContext().getSharedPreferences("ios-nav-settings", Context.MODE_PRIVATE), modeBeforeNav));
        DiagLog.log("host nav map mode " + NativeMapView.MODE_NAMES[modeBeforeNav] + " -> " + NativeMapView.MODE_NAMES[map.mode()]);
    }

    private void leaveNavMap() {
        if (modeBeforeNav < 0) return;
        if (map.mode() != modeBeforeNav) map.setMode(modeBeforeNav);
        else map.restoreModePitch();   // same mode: nav's tilt must not stay after the route
        modeBeforeNav = -1;
    }

    // ---------------------------------------------------------------- listeners

    /** Purpose: let the app's existing DiagLog uploader receive sampled frame/camera evidence.
     * Invocation: app DiagLog.init; marker/artwork callers are unchanged.
     * Contract: no dependency from :map to :app; renderer logs use their owner threads and the app's SDK exporter.
     * Null restores standalone logging. The callback must be thread-safe/nonblocking and retain no Activity.
     * Verification: startup/source wiring; collector receipt requires a diagnostics-enabled run. */
    public static void setMarkerDiagnostics(java.util.function.Consumer<String> sink) {
        DiagLog.setDiagnostics(sink);
        NavGlLayer.setDiagnostics(sink);
    }

    /** UI rule notification for browse artwork; the overlay owns observation, null removes the callback.
     * Host release clears it; app work remains lifecycle-owned and never executes on GL. */
    public void setOnRulesChanged(Runnable listener) { overlay.setOnRulesChanged(listener); }
    public void setCameraListener(CameraListener l) { cameraListener = l; }
    public void setLongPressListener(LongPressListener l) { longPressListener = l; }
    public void setTapListener(TapListener l) { tapListener = l; }
    /** Slice 2: browse markers (NativeMarkerLayer). Marker taps go here first; a hit never reaches the tap listener. */
    public NativeMarkerLayer.Marker addMarker(double lat, double lng, android.graphics.Bitmap icon) { return markers.addMarker(lat, lng, icon); }
    public void setMarkerClickListener(NativeMarkerLayer.MarkerClickListener l) { markerClickListener = l; }
    /** Slice 3a: route polylines ({lat, lng} points), drawn below every marker; clickable lines hit after markers. */
    public NativeMarkerLayer.Polyline addPolyline(java.util.List<double[]> points) { return markers.addPolyline(points); }
    public void setPolylineClickListener(NativeMarkerLayer.PolylineClickListener l) { polylineClickListener = l; }
    /** Slice 1: cancel app-owned camera drivers on finger-down, including within a moving interval.
     * Dispatch observation only; native gestures/NavMapOverlay keep their existing listener ownership. */
    public void setUserTouchListener(Runnable l) { userTouchListener = l; }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        int a = ev.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            fingerDown = true; touchedSinceIdle = true;
            markers.cancelPick(); // a new gesture invalidates a prior confirmed-tap callback
            cancelAnimation(true);   // a touch interrupts a programmatic move, like an iOS gesture interrupting VKAnimation
            if (userTouchListener != null) userTouchListener.run();
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            fingerDown = false; scheduleIdle();
        }
        tapDetector.onTouchEvent(ev);
        return super.dispatchTouchEvent(ev);
    }

    private final Runnable idleCheck = () -> {
        if (fingerDown || animating) return;   // finger-up / animation end reschedule it
        if (moving) {
            moving = false; touchedSinceIdle = false;
            DiagLog.log("host idle " + getCamera());
            if (cameraListener != null) cameraListener.onIdle();
        }
    };
    private void scheduleIdle() { removeCallbacks(idleCheck); postDelayed(idleCheck, IDLE_MS); }

    /** Runs on every native publishFrame (also tile arrivals and palette changes): only real camera changes count. */
    private void onCameraPublished() {
        double la = map.centerLat(), ln = map.centerLng(); float s = map.zoomValue(), p = map.pitch(), b = map.bearingRad();
        if (la == lastLat && ln == lastLng && s == lastScale && p == lastPitch && b == lastBearing) return;
        lastLat = la; lastLng = ln; lastScale = s; lastPitch = p; lastBearing = b;
        markers.onCamera();
        if (!moving) {
            moving = true;
            int reason = animating ? REASON_API_ANIMATION : (fingerDown || touchedSinceIdle) ? REASON_GESTURE : REASON_DEVELOPER_ANIMATION;
            DiagLog.log("host moveStarted reason=" + reason);
            if (cameraListener != null) cameraListener.onMoveStarted(reason);
        }
        if (cameraListener != null) cameraListener.onMove();
        scheduleIdle();
    }

    // ---------------------------------------------------------------- units

    public float zoomLevel(float scale) { return (float) (13.0 + Math.log(scale / density) / Math.log(2.0)); }
    public float nativeScale(float zoom) { return (float) (density * Math.pow(2.0, zoom - 13.0)); }
    /** Native clamp is 1/4096 .. 256 * density (NativeMapView.clampZoom / maxZoom). */
    public float minZoomLevel() { return zoomLevel(1f / 4096f); }
    public float maxZoomLevel() { return zoomLevel(256f * density); }

    // ---------------------------------------------------------------- padding (Google setPadding semantics)

    /** Four-edge viewport padding in px; the camera target stays put and moves to the new padded centre. */
    public void setMapPadding(int left, int top, int right, int bottom) {
        if (left == padL && top == padT && right == padR && bottom == padB) return;
        Camera keep = getWidth() > 0 ? getCamera() : null;
        padL = left; padT = top; padR = right; padB = bottom;
        if (keep != null) applyCamera(keep);
    }
    private float padCx() { return padL + (getWidth() - padL - padR) / 2f; }
    private float padCy() { return padT + (getHeight() - padT - padB) / 2f; }

    // ---------------------------------------------------------------- camera

    public Camera getCamera() {
        double lat = map.centerLat(), lng = map.centerLng();
        if (getWidth() > 0 && getHeight() > 0) {
            double[] ll = map.screenToLatLng(padCx(), padCy());
            if (ll != null) { lat = ll[0]; lng = ll[1]; }
        }
        float bearing = (float) Math.toDegrees(map.bearingRad());
        bearing = ((bearing % 360f) + 360f) % 360f;
        return new Camera(lat, lng, zoomLevel(map.zoomValue()), (float) Math.toDegrees(map.pitch()), bearing);
    }

    /** Instant move (Google moveCamera). Cancels a running animation (its callback gets onCancel). */
    public void moveCamera(Camera c) { cancelAnimation(true); applyCamera(c); }

    /** Puts c.target at the padded centre: rows of the screen are constant-depth ground lines, so a same-row shift is exact. */
    private void applyCamera(Camera c) {
        float scale = nativeScale(c.zoom), brad = (float) Math.toRadians(c.bearing), prad = (float) Math.toRadians(c.tilt);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) { map.setNavCamera(c.lat, c.lng, scale, brad, prad, 0.5f); return; }
        float yFrac = padCy() / h;
        map.setNavCamera(c.lat, c.lng, scale, brad, prad, yFrac);
        float dx = padCx() - w / 2f;
        if (Math.abs(dx) > 0.5f) {
            double[] g = map.screenToLatLng(w / 2f - dx, yFrac * h);
            if (g != null) map.setNavCamera(g[0], g[1], scale, brad, prad, yFrac);
        }
    }

    private AnimationCallback animCallback;
    private Camera animFrom, animTo;
    private long animStart, animMs;
    private final Runnable animStep = new Runnable() {
        @Override public void run() {
            if (!animating) return;
            float t = animMs <= 0 ? 1f : Math.min(1f, (SystemClock.uptimeMillis() - animStart) / (float) animMs);
            applyCamera(interpolate(animFrom, animTo, IOS_EASE_IN_OUT.getInterpolation(t)));
            if (t < 1f) { postOnAnimation(this); return; }
            animating = false;
            AnimationCallback cb = animCallback; animCallback = null;
            DiagLog.log("host animate finish " + animTo);
            if (cb != null) cb.onFinish();
            scheduleIdle();
        }
    };

    /**
     * Animated move (Google animateCamera). durationMs < 0 = iOS default (durationToAnimateToMapRegion); 0 = jump and
     * finish (iOS duration <= 0). Curve = iOS EaseInEaseOut. A touch, moveCamera or a newer animation cancels it.
     */
    public void animateCamera(Camera target, int durationMs, AnimationCallback cb) {
        cancelAnimation(true);
        Camera from = getCamera();
        long ms = durationMs < 0 ? iosDurationMs(from, target) : durationMs;
        DiagLog.log("host animate " + from + " -> " + target + " ms=" + ms + (durationMs < 0 ? " (iOS default)" : ""));
        if (ms <= 0) { applyCamera(target); if (cb != null) post(cb::onFinish); return; }
        animFrom = from; animTo = target; animMs = ms; animCallback = cb;
        animStart = SystemClock.uptimeMillis(); animating = true;
        postOnAnimation(animStep);
    }
    public boolean isAnimating() { return animating; }

    /** Stops a running animation where it is; notifies onCancel when asked (Google CancelableCallback.onCancel). */
    public void cancelAnimation(boolean notify) {
        if (!animating) return;
        animating = false; removeCallbacks(animStep);
        AnimationCallback cb = animCallback; animCallback = null;
        DiagLog.log("host animate cancel");
        if (notify && cb != null) cb.onCancel();
        scheduleIdle();
    }

    /** Web-Mercator straight-line pan (shortest way round), zoom linear in levels (= log scale), tilt linear, bearing shortest arc. */
    private static Camera interpolate(Camera a, Camera b, float e) {
        double ax = NativeMapView.worldX(a.lng), bx = NativeMapView.worldX(b.lng);
        if (bx - ax > 2048) bx -= 4096; else if (ax - bx > 2048) bx += 4096;
        double ay = NativeMapView.worldY(a.lat), by = NativeMapView.worldY(b.lat);
        double x = ax + (bx - ax) * e, y = ay + (by - ay) * e;
        x = ((x % 4096) + 4096) % 4096;
        float db = ((b.bearing - a.bearing + 540f) % 360f) - 180f;
        return new Camera(NativeMapView.latOf(y), NativeMapView.lngOf(x), a.zoom + (b.zoom - a.zoom) * e,
                a.tilt + (b.tilt - a.tilt) * e, a.bearing + db * e);
    }

    /** iOS durationToAnimateToMapRegion applied to our camera: clamp(1300 * |dpos|, 0.2 s, 1.0 s), pos in world/4096 units. */
    private long iosDurationMs(Camera a, Camera b) {
        double[] pa = cameraPosition(a), pb = cameraPosition(b);
        double dx = pb[0] - pa[0], dy = pb[1] - pa[1], dz = pb[2] - pa[2];
        if (dx > 0.5) dx -= 1; else if (dx < -0.5) dx += 1;
        double s = Math.min(Math.sqrt(dx * dx + dy * dy + dz * dz) * 1300.0, 1.0);
        return Math.round(Math.max(s, 0.2) * 1000.0);
    }
    private double[] cameraPosition(Camera c) {
        double h = Math.max(1, getHeight());
        double eyePx = (h / 2.0) / Math.tan(Math.toRadians(NativeGpuRenderer.BUILDING_FOV_DEG) / 2.0);
        double worldPx = 4096.0 * 512.0 * nativeScale(c.zoom);
        return new double[]{NativeMapView.worldX(c.lng) / 4096.0, NativeMapView.worldY(c.lat) / 4096.0, eyePx / worldPx};
    }

    /**
     * Fit a lat/lng box inside the padded viewport minus marginPx (Google newLatLngBounds: result is north-up, flat).
     * durationMs as animateCamera; before first layout the fit waits for the first layout pass (Google would throw).
     */
    public void fitBounds(double south, double west, double north, double east, int marginPx, int durationMs, AnimationCallback cb) {
        if (getWidth() <= 0 || getHeight() <= 0) {
            addOnLayoutChangeListener(new OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    if (r - l <= 0 || b - t <= 0) return;
                    removeOnLayoutChangeListener(this);
                    fitBounds(south, west, north, east, marginPx, durationMs, cb);
                }
            });
            DiagLog.log("host fit deferred until layout");
            return;
        }
        double x0 = NativeMapView.worldX(west), x1 = NativeMapView.worldX(east);
        if (x1 < x0) x1 += 4096;   // box crosses the antimeridian
        double y0 = NativeMapView.worldY(north), y1 = NativeMapView.worldY(south);
        double availW = Math.max(1, getWidth() - padL - padR - 2.0 * marginPx), availH = Math.max(1, getHeight() - padT - padB - 2.0 * marginPx);
        double spanX = Math.max(1e-9, x1 - x0), spanY = Math.max(1e-9, y1 - y0);
        float scale = (float) Math.min(availW / (spanX * 512.0), availH / (spanY * 512.0));
        scale = Math.max(1f / 4096f, Math.min(256f * density, scale));
        double cx = ((x0 + x1) / 2 % 4096 + 4096) % 4096, cy = (y0 + y1) / 2;
        Camera target = new Camera(NativeMapView.latOf(cy), NativeMapView.lngOf(cx), zoomLevel(scale), 0f, 0f);
        DiagLog.log("host fit box=" + south + "," + west + "," + north + "," + east + " margin=" + marginPx + " -> " + target);
        if (durationMs == 0) { moveCamera(target); if (cb != null) post(cb::onFinish); }
        else animateCamera(target, durationMs, cb);
    }

    // ---------------------------------------------------------------- projection

    /** lat/lng -> this view's px, or null when the point is behind the camera / over the horizon. */
    public float[] toScreen(double lat, double lng) {
        float[] out = new float[2];
        return map.latLngToScreen(lat, lng, out) ? out : null;
    }
    /** px -> ground {lat, lng}, or null before layout. */
    public double[] fromScreen(float x, float y) { return map.screenToLatLng(x, y); }
    /** {south, west, north, east} of the ground under the four corners (Google visibleRegion.latLngBounds). */
    public double[] visibleBounds() {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return null;
        double s = 90, n = -90, west = 180, e = -180;
        float[][] corners = {{0, 0}, {w, 0}, {0, h}, {w, h}};
        for (float[] c : corners) {
            double[] ll = map.screenToLatLng(c[0], c[1]);
            if (ll == null) continue;
            s = Math.min(s, ll[0]); n = Math.max(n, ll[0]); west = Math.min(west, ll[1]); e = Math.max(e, ll[1]);
        }
        return n < s ? null : new double[]{s, west, n, e};
    }

    // ---------------------------------------------------------------- modes (slice 4 builds on these)

    public void setMapMode(int mode) { map.setMode(mode); }
    public int mapMode() { return map.mode(); }

    NativeMapView nativeMap() { return map; }
    NavMapOverlay navOverlay() { return overlay; }
}
