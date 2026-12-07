package com.iosmaps.rea

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.content.res.Configuration
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer
import android.view.TextureView
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.iosmaps.rea.flyover.AppleFlyoverSource
import com.iosmaps.rea.flyover.FlyoverRules
import com.iosmaps.rea.flyover.HwAtlasDecoder
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.PriorityQueue
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * FlyoverTileOverlay — "Apple 3D buildings over Google satellite" layer, multi-tile edition.
 *
 * WHAT: a full-screen, see-through overlay (shown only in Satellite + 3D, gated in MainActivity) that draws the
 * real Apple Flyover textured building meshes for EVERY Apple tile visible at the current Google camera — not one
 * bundled tile. Where there is no Apple tile (or it is still loading) nothing is drawn and the Google map shows.
 *
 * HOW:
 *  - Which tiles: on every camera change (main thread, MainActivity.publishCamera -> [onCameraChanged]) a screen-size
 *    quadtree over every level Apple serves Flyover at (z13..z20, verified over NYC 2026-12-01) picks the tiles: a
 *    tile is split while it spans more than REFINE_PX on screen or reaches the near plane, so ground near the camera
 *    gets z19/z20 detail and the far field coarse tiles (no single level, no hard edge). A tile still loading shows its
 *    nearest loaded ancestor.
 *  - Where they come from: the PHONE talks to Apple directly (no box relay; user 2026-12-01) through
 *    flyover/AppleFlyoverSource (manifest + signed CDN URLs, every height layer of the tile, raw bodies disk-cached in
 *    cacheDir/flyover-r3d) and decodes them on-device with flyover/R3dCodec (Kotlin port of the nmt3325 decoder,
 *    byte-identical to it on 22 live Apple bodies in the box JVM check). Result per tile: the textured mesh of every
 *    height layer (east/north/height-above-ground + HEIC atlas each) + the vegetation "triangle splats" (trees).
 *    6 loader threads; every requested tile is fully loaded (a tile the camera left is still fetched to the disk cache).
 *  - Pinning: Google exposes no camera matrix, but the ground homography from 9 toScreenLocation points IS its
 *    pinhole camera K[r1 r2 t]; it is decomposed into a real 3D camera (see [onCameraChanged]) and every vertex
 *    (east, north, height) is projected exactly, with GPU clipping of anything behind the camera. Each tile adds its
 *    own centre offset from the camera target.
 *  - Transparency: a TextureView (setOpaque(false)) + own EGL14 context with an 8-bit alpha config, cleared to
 *    (0,0,0,0) every frame. The earlier GLSurfaceView version rendered black over the map on the phone; AOSP says
 *    TextureView is composited in the view hierarchy and handles alpha (research receipt in the task journal).
 *
 * Diagnostics: tile loads/empties/errors, GL errors and a throttled frame summary POST to
 * <DIAG_HOST>/imelog/iosmaps-flyover-tiles (read on the box; the user never relays logs).
 * Status: compile + box-side tile service verified; ON-DEVICE rendering/alignment UNVERIFIED until the user tests.
 */
class FlyoverTileOverlay(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {

    private data class Key(val z: Int, val x: Int, val y: Int)
    /** cam = camera centre (east, north, height) in the same anchor frame as the tiles (solved from the clip matrix). */
    private class Frame(val mvp: FloatArray, val anchorLat: Double, val anchorLon: Double, val mLon: Double,
                        val keys: List<Key>, val prefetch: List<Key>, val cam: DoubleArray,
                        /** elapsedRealtimeNanos when Google reported this camera (for the camera->screen latency log). */
                        val tCam: Long = 0L,
                        /** Google's visible region lies inside the tile-selection window (z13 tiles +-3 around the target),
                         *  i.e. Flyover tiles CAN cover the whole screen (no far field / horizon outside it). */
                        val windowOk: Boolean = false)
    /** What the flyover-plan thread needs from one camera (captured on the main thread). */
    private class PlanJob(val clip: Array<DoubleArray>, val near: Double, val camDist: Double, val bounds: LatLngBounds,
                          val aLat: Double, val aLon: Double, val mLon: Double, val w: Int, val h: Int, val t: Long,
                          val zoom: Float, val tilt: Float, val bearing: Float, val ppx: Int, val ppy: Int)
    /** One textured mesh layer of a tile (Apple splits tall tiles into height layers, each with its own atlas). */
    /** bitmap = BitmapFactory fallback; yuv = hardware-decoded atlas (HwAtlasDecoder), exactly one of the two is set. */
    private class Part(var verts: FloatBuffer?, val count: Int, var bitmap: Bitmap?, var yuv: HwAtlasDecoder.Yuv? = null)
    /** splats: AppleFlyoverSource.SPLAT_STRIDE bytes per corner; splatGroups: AppleFlyoverSource.GROUP_FLOATS per layer;
     *  splatCentroids: x,y,z per splat triangle (for the back-to-front sort). */
    private class TileData(val centreLat: Double, val centreLon: Double, val parts: List<Part>,
                           var splats: ByteBuffer?, val splatCount: Int, val splatGroups: FloatArray, val splatCentroids: FloatArray,
                           val ground: Double)
    /** tex = RGBA atlas, or the Y plane (R8) when texUv != 0 (UV plane, RG8); yuvM/yuvY = HwAtlasDecoder.matrix. */
    private class GlPart(val vbo: Int, val tex: Int, val count: Int, val texUv: Int = 0, val yuvM: FloatArray? = null, val yuvY: FloatArray? = null,
                         /** vertex layout recorded once at upload (VAO, test-app build-16 port 2026-12-02); 0 = none */ val vao: Int = 0)
    private class GlTile(val parts: List<GlPart>, val splatVbo: Int, val splatIbo: Int, val splatCount: Int,
                         val splatGroups: FloatArray, val splatCentroids: FloatArray, val centreLat: Double,
                         val centreLon: Double, var lastUsed: Long, val bytes: Long,
                         /** Ellipsoid height (m) this tile's heights are relative to (AppleFlyoverSource.Tile.ground). */
                         val ground: Double,
                         /** GPU bytes by kind (diagnostics: what fills the budget). */
                         val texBytes: Long = 0L, val geoBytes: Long = 0L, val splatBytes: Long = 0L) {
        /** Splat vertex layout + index buffer recorded once at upload (0 = no splats). */
        var splatVao = 0
        /** Camera frame the splat index order was last sorted for (null = upload order, never sorted). */
        var sortedFor: Frame? = null
        /** Camera position relative to the tile centre at the last sort (re-sort only after it moves SORT_REL of it). */
        var sortedCam: DoubleArray? = null
        /** uGroups uniform: (alphaConcentration, alphaPreFactor) per layer. */
        val alphaPairs = FloatArray(splatGroups.size / AppleFlyoverSource.GROUP_FLOATS * 2) {
            splatGroups[it / 2 * AppleFlyoverSource.GROUP_FLOATS + it % 2] }
    }

    /**
     * One Apple splat sort item = one splat layer (SplatsInstance) of one tile, with the SplatSortingData Apple builds in
     * PrecomputeSplatSortingData (0x1b717f920): box centre, weight = horizontal footprint diagonal, and the 4 side-face
     * planes of the layer's box (Apple: y-min, y-max, z-min, z-max faces of the octile box, x = elevation axis).
     */
    private class SortItem(val tile: GlTile, val group: Int, val oe: Double, val on: Double, val oz: Float,
                           val clip: Key?, val alpha: Float,
                           val cx: Double, val cy: Double, val cz: Double, val weight: Float, val planes: DoubleArray)
    /** One tile drawn this frame: clip = only inside that tile's square (the level a fading tile replaces), alpha = fade. */
    private class DrawEntry(val k: Key, val t: GlTile, val clip: Key?, val alpha: Float)

    private val glThread = HandlerThread("flyover-gl").apply { start() }
    private val gl = Handler(glThread.looper)
    private val drawPending = AtomicBoolean(false)
    /** Coalesced redraw (from prJQ ff99842, user-approved 2026-12-01 "scrolling not lining up"): at most one drawFrame
     *  queued on the GL thread and it draws the NEWEST camera frame (every camera move and every finished tile used to
     *  queue its own full redraw, so the overlay could fall several frames behind Google's map). */
    private fun requestDraw() { if (drawPending.compareAndSet(false, true)) gl.post { drawPending.set(false); drawFrame() } }
    private val loader = TileLoader(context) { requestDraw() }
    /** Tiles drawn right now (GL thread writes, plan thread reads), so a shown tile is not re-marked as "wanted". */
    private val shownNow: MutableSet<Key> = ConcurrentHashMap.newKeySet()

    // ---- Memory budgets from the phone's own RAM (user 2026-12-02: "RAM should be a percentage of what's available on
    // each phone"; too much RAM lagged, 768 MB warm tier). Recomputed every summary (2 s) on the plan thread.
    private val am = context.getSystemService(ActivityManager::class.java)
    @Volatile private var gpuCapBytes = GPU_BUDGET_MB * 1_000_000L
    @Volatile private var preSkippedFull = 0
    private fun memCaps(): String {
        val mi = ActivityManager.MemoryInfo(); am?.getMemoryInfo(mi)
        val warm = if (mi.lowMemory) 0L else minOf(WARM_BUDGET_MB * 1_000_000L, mi.availMem / 100 * WARM_AVAIL_PCT)
        loader.warmCapBytes = warm
        gpuCapBytes = if (mi.totalMem > 0) minOf(GPU_BUDGET_MB * 1_000_000L, mi.totalMem / 100 * GPU_TOTAL_PCT) else GPU_BUDGET_MB * 1_000_000L
        loader.prune(SystemClock.uptimeMillis())
        return "memTotalMB=${mi.totalMem / 1_000_000} availMB=${mi.availMem / 1_000_000} lowMem=${mi.lowMemory} " +
            "warmCapMB=${warm / 1_000_000} gpuCapMB=${gpuCapBytes / 1_000_000}"
    }
    init { memCaps() }

    /** Leaving the app (UI hidden) or memory pressure: drop the warm tier and decoded-but-not-uploaded tiles at once, so
     *  Android does not kill the app in the background (user 2026-12-02: coming back, it had been killed). */
    private val trimCb = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
            val n = loader.trim(level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            val d = HwAtlasDecoder.trimIdle()
            FlyoverTileLog.post("trimMemory level=$level dropped=$n decodersFreed=$d gpuMB=${gpuBytes / 1_000_000}")
        }
        override fun onLowMemory() { val n = loader.trim(true); val d = HwAtlasDecoder.trimIdle(); FlyoverTileLog.post("lowMemory dropped=$n decodersFreed=$d") }
        override fun onConfigurationChanged(newConfig: Configuration) {}
    }

    // ---- Per-tile timeline (user 2026-12-02: "anything preventing them from being instantaneous needs to be monitored").
    // For each view tile first drawn: queue / fetch / mesh / decWait / decOpen / dec / readyToGpu / gpuToShown / total
    // (total = first wanted on screen -> first drawn). p50/p90 per 2 s window in the frame summary; slow ones (>1.5 s) logged.
    private val tlWin = HashMap<String, ArrayList<Long>>()
    private var tlShown = 0; private var tlInstant = 0; private var tlSlowLogged = 0
    private fun noteShown(k: Key, now: Long) {
        val a = loader.tl.remove(k) ?: return
        val wanted = a[0]; if (wanted == 0L) return
        val st = LinkedHashMap<String, Long>()
        val ready = a[5]; val up = a[6]
        if (a[1] >= wanted) st["wantToQueue"] = a[1] - wanted
        if (a[1] > 0 && a[2] >= a[1]) st["queue"] = a[2] - a[1]
        if (a[2] > 0) { st["fetch"] = a[3]; st["mesh"] = a[4]; st["decWait"] = a[8]; st["decOpen"] = a[9]; st["dec"] = maxOf(0L, a[10] - a[8] - a[9]) }
        if (ready > 0 && up >= ready) st["readyToGpu"] = up - ready
        if (up > 0) st["gpuToShown"] = now - up
        val total = now - wanted; st["total"] = total
        synchronized(tlWin) {
            tlShown++; if (ready in 1..wanted) tlInstant++
            for ((n, v) in st) tlWin.getOrPut(n) { ArrayList() }.add(v)
            if (total > 1500 && tlSlowLogged < 4) {
                tlSlowLogged++
                FlyoverTileLog.post("slow tile ${k.z}/${k.x}/${k.y} " + st.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                    " readyBeforeWanted=${ready in 1..wanted}")
            }
        }
    }
    private fun tlStats(): String = synchronized(tlWin) {
        fun pc(l: List<Long>, p: Double) = l.sorted()[((l.size - 1) * p).toInt()]
        val s = "shown=$tlShown instant=$tlInstant tl[" + tlWin.entries.joinToString(" ") { (n, l) -> "$n=${pc(l, .5)}/${pc(l, .9)}" } + "]"
        tlWin.clear(); tlShown = 0; tlInstant = 0; tlSlowLogged = 0
        s
    }
    /**
     * ONE height datum for every tile (from prJQ ff99842, user-approved 2026-12-01 "steps between tiles"): Apple heights
     * arrive relative to each tile's own ground (2nd percentile), which differs per tile and per level, so neighbours sat
     * at different heights. Every tile is drawn at (its ground - datum); datum = ground of the drawn tile under the camera
     * target, re-latched after the target moves DATUM_RELATCH_M. Trade-off: over hilly ground buildings can sit a little
     * above/below Google's flat map. GL thread.
     */
    @Volatile private var datum = Double.NaN
    private var datumLat = 0.0; private var datumLon = 0.0
    // Fade-in (from prJQ ff99842, user-approved 2026-12-01 "pop-in on zoom"): a newly shown tile fades in over FADE_MS on
    // top of whatever covered its area the frame before (its ancestor on zoom-in, its children on zoom-out), clipped to
    // the new tile's ground square. Stand-in depth stays at 3 levels (prJQ's z13 ancestor cover = the blur, not ported).
    private val shownAt = HashMap<Key, Long>()
    private val underOf = HashMap<Key, List<Key>>()
    private var prevOut: List<Key> = emptyList()
    private var choreo: Choreographer? = null
    @Volatile private var fadingNow = 0
    /** Newest camera + newest tile plan. Main thread swaps in the camera, the plan thread swaps in the tiles (CAS, so
     *  neither overwrites the other's newer half). */
    private val frameRef = AtomicReference<Frame?>(null)
    private val frame: Frame? get() = frameRef.get()
    /** Tile planning thread (2026-12-01, user: "not perfectly pinned" + "more optimization"): the main thread only
     *  solves the camera (cheap) so the overlay draws the newest camera at once; tile selection + loader re-plan
     *  (measured 4-13 ms on the phone, claude-plan gpu-lag build) run here, newest camera only. */
    private val planThread = HandlerThread("flyover-plan").apply { start() }
    private val planner = Handler(planThread.looper)
    private val pendingPlan = AtomicReference<PlanJob?>(null)
    // Telemetry (frame summary): GL frame cost, splat sort cost, camera->swap latency, main/plan cost, cancelled loads.
    @Volatile private var glFrames = 0; @Volatile private var glMsSum = 0.0; @Volatile private var glMsMax = 0.0
    @Volatile private var sortMsSum = 0.0; @Volatile private var latMsSum = 0.0; @Volatile private var latMsMax = 0.0
    @Volatile private var mainUsMax = 0L; @Volatile private var planMsMax = 0.0; private var droppedSinceLog = 0
    @Volatile private var uploadMsMax = 0.0; @Volatile private var uploadsDeferred = 0; @Volatile private var lastLatCam = 0L
    @Volatile private var texMB = 0L; @Volatile private var geoMB = 0L; @Volatile private var splatMB = 0L; @Volatile private var evicted = 0
    private var lastSummary = 0L
    // Camera motion (main thread) for ahead-of-motion prefetch: last target in metres east/north of a fixed origin.
    private var lastMoveT = 0L; private var lastE = 0.0; private var lastN = 0.0; private var velE = 0.0; private var velN = 0.0
    @Volatile private var gpuBytes = 0L; @Volatile private var uploadsSinceLog = 0; @Volatile private var preUploadsSinceLog = 0
    /** Google's focal length in px, latched from tilted frames (main thread). NaN until the first tilt >= 30 deg. */
    private var lastF = Double.NaN

    // ---- GL-thread state ----
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var uMvp = 0; private var uOff = 0; private var uTex = 0
    private var uTexUv = 0; private var uYuv = 0; private var uYuvM = 0; private var uYuvY = 0
    private var splatProgram = 0; private var sMvp = 0; private var sOff = 0; private var sGroups = 0
    private var uClip = 0; private var uAlpha = 0; private var sClip = 0; private var sAlpha = 0
    private var resolveProgram = 0; private var rMesh = 0; private var rSplat = 0
    // GPU time of our own layer per pass (user 2026-12-02: measure what the separate Flyover layer costs before reworking
    // it). EXT_disjoint_timer_query TIME_ELAPSED queries: 3 passes (0 mesh+uploads, 1 splats, 2 resolve) x 4-frame ring,
    // results read 3 frames late (never stalls). Frame summary: gpuMs=mesh/splat/resolve avg + gpuMsMax (whole layer).
    // The view-system composite of the TextureView over Google's map is NOT included (runs in Android's RenderThread).
    private var gpuTimer = false; private val gpuQ = IntArray(12); private val gpuQUsed = BooleanArray(12); private var gpuRing = 0
    @Volatile private var gpuNs = LongArray(3); @Volatile private var gpuFramesTimed = 0; @Volatile private var gpuMaxNs = 0L
    private fun gpuBegin(pass: Int) { if (gpuTimer) { val i = gpuRing * 3 + pass; GLES30.glBeginQuery(GL_TIME_ELAPSED_EXT, gpuQ[i]); gpuQUsed[i] = true } }
    private fun gpuEnd() { if (gpuTimer) GLES30.glEndQuery(GL_TIME_ELAPSED_EXT) }
    /** After the last pass: read the oldest ring slot (3 frames ago) if all its results are ready and no disjoint event. */
    private fun gpuFrameDone() {
        if (!gpuTimer) return
        gpuRing = (gpuRing + 1) % 4
        val base = gpuRing * 3
        if (!gpuQUsed[base]) return
        val r = IntArray(1); var total = 0L; val ns = LongArray(3)
        for (p in 0 until 3) {
            if (!gpuQUsed[base + p]) continue
            GLES30.glGetQueryObjectuiv(gpuQ[base + p], GLES30.GL_QUERY_RESULT_AVAILABLE, r, 0); if (r[0] == 0) return
        }
        val dis = IntArray(1); GLES30.glGetIntegerv(GL_GPU_DISJOINT_EXT, dis, 0)
        for (p in 0 until 3) if (gpuQUsed[base + p]) { GLES30.glGetQueryObjectuiv(gpuQ[base + p], GLES30.GL_QUERY_RESULT, r, 0); ns[p] = r[0].toLong() and 0xffffffffL; gpuQUsed[base + p] = false }
        if (dis[0] != 0) return
        for (p in 0 until 3) { gpuNs[p] += ns[p]; total += ns[p] }
        gpuFramesTimed++; if (total > gpuMaxNs) gpuMaxNs = total
    }
    // Offscreen targets (see drawFrame): mesh colour, splat accumulation, one shared depth buffer.
    private var fboMesh = 0; private var fboSplat = 0; private var texMesh = 0; private var texSplat = 0; private var depthRb = 0
    private var fbW = 0; private var fbH = 0
    private var sortBuf: java.nio.IntBuffer? = null
    @Volatile private var sortsSinceLog = 0
    private var vw = 1; private var vh = 1
    private val glTiles = HashMap<Key, GlTile>()

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    // ---------------- Google base map switch (user 2026-12-02) ----------------
    // User: "on iOS you never see the underlying map when Flyover is on" + "put the switch in the Google base as a flag
    // that can be remotely turned on or off". When the box flag HIDE_GOOGLE_BASE = 1 (flyover-rules.json "tune", read
    // once per app open by FlyoverRules) and Flyover fully covers the screen, MainActivity sets Google's map type to
    // NONE (no satellite tiles downloaded/drawn under us; camera, gestures and projection keep working). "Fully covers"
    // = every on-screen tile is drawn (itself or a <= 3-level stand-in), none is a "no iOS 3D data" tile, Google's
    // visible region is inside the tile window (no far field / horizon outside it), held for BASE_HIDE_AFTER_MS. Any
    // gap turns Google's base back on immediately. Flag 0 (default) = base always on; coverage is still measured and
    // logged (coveredMs) so the log shows how often it WOULD switch off. Lines: "google base OFF/ON <reason>".
    /** Main-thread callback: true = hide Google's base map now, false = show it. */
    var onBaseCover: ((Boolean) -> Unit)? = null
    @Volatile private var baseHidden = false
    private var coverSince = 0L
    @Volatile private var notCoveredReason = "start"
    @Volatile private var coveredMsSinceLog = 0L; @Volatile private var baseOffMsSinceLog = 0L; @Volatile private var baseSwitchesSinceLog = 0
    private var lastCoverCheck = 0L

    /** GL thread, every frame: is the whole screen covered by drawn Flyover tiles? Switches the Google base with hysteresis. */
    private fun updateBaseCover(fr: Frame?, drawn: List<Key>) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastCoverCheck == 0L) 0L else min(now - lastCoverCheck, 1000L); lastCoverCheck = now
        val reason = when {
            fr == null -> "no camera (zoom < 13 or solve failed)"
            fr.keys.isEmpty() -> "no tiles selected"
            !fr.windowOk -> "view reaches outside the tile window (far field / horizon)"
            else -> {
                val empty = fr.keys.count { loader.isEmpty(it) }
                val holes = fr.keys.count { k -> !loader.isEmpty(k) && drawn.none { related(it, k) } }
                if (empty > 0) "$empty tile(s) with no iOS 3D data" else if (holes > 0) "$holes tile(s) still loading" else ""
            }
        }
        val covered = reason.isEmpty()
        if (covered) { if (coverSince == 0L) coverSince = now; coveredMsSinceLog += dt } else { coverSince = 0L; notCoveredReason = reason }
        if (baseHidden) baseOffMsSinceLog += dt
        // HIDE_GOOGLE_BASE: 0 = base always on, 1 = off only while fully covered, 2 = off whenever Flyover is drawing
        // (zoom >= 13), even while tiles load -- user 2026-12-02 test: "I want the base off so I can see improvements".
        val hideMode = FlyoverRules.int("HIDE_GOOGLE_BASE", 0)
        val flagOn = hideMode == 1 || hideMode == 2
        val want = if (hideMode == 2) fr != null else flagOn && covered && now - coverSince >= BASE_HIDE_AFTER_MS
        if (want != baseHidden) {
            baseHidden = want; baseSwitchesSinceLog++
            FlyoverTileLog.post(if (want) (if (hideMode == 2) "google base OFF (flag 2: always off in Flyover; ${drawn.size} tiles drawn, ${reason.ifEmpty { "covered" }})" else "google base OFF (screen covered by ${drawn.size} Flyover tiles for ${now - coverSince} ms)")
                                else "google base ON: ${if (!flagOn) "flag HIDE_GOOGLE_BASE off" else reason}")
            post { onBaseCover?.invoke(want) }
        }
        if (covered && !want && flagOn) requestDraw()   // keep checking until the hold time has passed
    }

    /** Lifecycle hooks kept for MainActivity's existing onResume/onPause calls; rendering is on demand. */
    fun onResume() { requestDraw() }
    fun onPause() {}

    /**
     * Main thread. Turns the Google camera into a real 3D camera, then picks the Apple tiles to draw. Cheap: 9
     * projections, an 8x8 solve and a few hundred corner projections; all I/O and GL work is off-thread.
     *
     * Camera (2026-12-01; fixes the smeared geometry at zoom 20+): the ground homography H (local metres -> screen px)
     * of a pinhole camera is K[r1 r2 t]. With the principal point at the camera target's screen position (the target
     * is on the optical axis, so map padding is handled), focal f follows from r1 _|_ r2 and |r1| = |r2| (least squares
     * of both so neither degenerate bearing breaks it); r3 = r1 x r2 pointing up toward the camera, and
     * M = K[r1 r2 r3 t] projects any (east, north, height) exactly. The old shader divided by p.z with no clipping, so
     * geometry behind the camera was flipped across the screen, and its 150 m ground-point floor put the camera-side
     * points behind the camera at zoom >= ~20.3. Box repro (/tmp/iosmaps-claude/repro/highzoom.py, bearing.py, wide.py):
     * exact camera 0.000 px; with toScreenLocation's whole-pixel rounding a 9-point 900 px least-squares fit + f
     * latched from tilt >= 30 deg frames stays within ~0.2-1.6 px at tilt 45-67.5 (<= ~5 px worst case at zoom 21).
     * f is unrecoverable at low tilt (H is nearly affine), hence the latch; logged as f= in the frame summary.
     */
    fun onCameraChanged(map: GoogleMap) {
        val cam = map.cameraPosition
        val proj = map.projection
        val t0 = SystemClock.elapsedRealtimeNanos()
        if (cam.zoom < 13f || width == 0 || height == 0) {
            frameRef.set(null); pendingPlan.set(null); planner.post { loader.plan(emptyMap(), emptyMap()) }; requestDraw(); return
        }
        val aLat = cam.target.latitude; val aLon = cam.target.longitude
        val mLat = 111320.0; val mLon = 111320.0 * cos(Math.toRadians(aLat))
        val mpp = 40075016.686 * cos(Math.toRadians(aLat)) / (256.0 * 2.0.pow(cam.zoom.toDouble()) * resources.displayMetrics.density)
        val d = H_SPREAD_PX * mpp
        val src = DoubleArray(18); val dst = DoubleArray(18)
        var i = 0
        for (gx in -1..1) for (gy in -1..1) {
            val e = gx * d; val nn = gy * d
            val p = proj.toScreenLocation(LatLng(aLat + nn / mLat, aLon + e / mLon))
            src[i * 2] = e; src[i * 2 + 1] = nn; dst[i * 2] = p.x.toDouble(); dst[i * 2 + 1] = p.y.toDouble(); i++
        }
        val w = width.toDouble(); val h = height.toDouble()
        val m = solveHomography(src, dst)?.let { cameraFromHomography(it, dst[8], dst[9], cam.tilt >= 30f) }   // point 4 = (0,0) = target
        if (m == null) { frameRef.set(null); requestDraw(); FlyoverTileLog.post("camera solve failed zoom=${cam.zoom} tilt=${cam.tilt}"); return }
        val camDist = m[11]                                   // depth of the target = metres from camera along the view axis
        val near = max(0.5, camDist * 0.01); val far = camDist * 400.0
        val za = (far + near) / (far - near); val zb = -2.0 * far * near / (far - near)
        // Clip-space rows from M (screen px, y down): x = (2/W)M0 - M2, y = M2 - (2/H)M1, z = a*M2 + b, w = M2 (depth).
        val clip = Array(4) { DoubleArray(4) }
        for (c in 0 until 4) {
            clip[0][c] = 2.0 / w * m[c] - m[8 + c]
            clip[1][c] = m[8 + c] - 2.0 / h * m[4 + c]
            clip[2][c] = za * m[8 + c] + if (c == 3) zb else 0.0
            clip[3][c] = m[8 + c]
        }
        val mvp = FloatArray(16) { clip[it % 4][it / 4].toFloat() }   // column-major for glUniformMatrix4fv
        val camC = cameraCentre(clip)
        // Draw THIS camera now with the latest tile plan (tiles are re-planned below on the plan thread).
        frameRef.updateAndGet { f -> Frame(mvp, aLat, aLon, mLon, f?.keys ?: emptyList(), f?.prefetch ?: emptyList(), camC, t0, f?.windowOk ?: false) }
        requestDraw()
        val job = PlanJob(clip, near, camDist, proj.visibleRegion.latLngBounds, aLat, aLon, mLon, width, height,
            SystemClock.uptimeMillis(), cam.zoom, cam.tilt, cam.bearing, dst[8].toInt(), dst[9].toInt())
        if (pendingPlan.getAndSet(job) == null) planner.post { pendingPlan.getAndSet(null)?.let { plan(it) } }
        val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000; if (us > mainUsMax) mainUsMax = us
    }

    /** Plan thread: tile selection, stand-ins, pre-render set and loader priorities for one camera; publishes the tiles. */
    private fun plan(j: PlanJob, settled: Boolean = false) {
        val p0 = SystemClock.elapsedRealtimeNanos()
        lastPlanJob = j
        thermalTick()
        val clip = j.clip; val near = j.near; val camDist = j.camDist; val aLat = j.aLat; val aLon = j.aLon; val mLon = j.mLon
        val keys = selectTiles(clip, j.bounds, aLat, aLon, mLon, near, MAX_TILES, j.w, j.h)
        val tw = SystemClock.uptimeMillis(); val prevWanted = lastWantedKeys; lastWantedKeys = keys.toHashSet()
        keys.forEach { if (it !in shownNow) loader.markWanted(it, tw, it in prevWanted) }
        // Stand-ins: every tile still loading also fetches its parent, so something shows while the finer one builds.
        val parents = keys.filter { !loader.isReady(it) && !loader.isEmpty(it) && it.z > 13 }.map { parentOf(it) }.distinct()
        // STAND-IN COVER (user 2026-12-02, after comparing with the test app com.iosmaps.renderer.demo, whose LiveFlyover loads
        // every view tile's ancestors up to 3 levels right after the view and showed 0 holes in 36 summaries while zooming:
        // "it didn't look bad, so in any places where that wouldn't interfere"): every view tile's ancestors up to STANDIN_UP
        // levels load too, queued AFTER all view tiles (tier 1, ranked behind them) so they never delay the sharp tiles.
        // Live switch STANDIN_LOAD (0 = old behaviour: parent of a loading tile only).
        val keySet = keys.toHashSet(); val parentSet = parents.toHashSet()
        val anc = if (STANDIN_LOAD != 1) emptyList() else keys.asSequence().flatMap { k ->
            generateSequence(k) { if (it.z > 13) parentOf(it) else null }.drop(1).take(STANDIN_UP) }
            .filter { it !in keySet && it !in parentSet && !loader.isEmpty(it) }.distinct().toList()

        // PRE-RENDER (user 2026-12-01: tiles must already be there before they come into view, like iOS / Google's
        // photoreal 3D). Design = Codex plan FLYOVER_PLAN_CODEX.md "Preload and prerender" (Cesium-native 3D Tiles
        // selection as the documented reference): (1) a RING = the same screen-size LOD over a wider field of view,
        // (2) AHEAD = the same LOD for where the camera will be in AHEAD_S at its current pan velocity, (3) grandparents
        // of the view (instant coarse cover on zoom-out). They load at lower priority than anything on screen, stay
        // decoded, and are GPU-uploaded under a per-frame budget so they are drawable the moment they enter the view.
        val now0 = j.t                                       // capture time, so skipped cameras do not distort velocity
        val oe = aLon * 111320.0 * cos(Math.toRadians(aLat)); val on = aLat * 111320.0
        if (lastMoveT != 0L && now0 > lastMoveT) {
            val dt = (now0 - lastMoveT) / 1000.0
            if (dt < 0.5) { velE = velE * 0.6 + 0.4 * (oe - lastE) / dt; velN = velN * 0.6 + 0.4 * (on - lastN) / dt } else { velE = 0.0; velN = 0.0 }
        }
        lastMoveT = now0; lastE = oe; lastN = on
        // SKIP WHILE MOVING (user 2026-12-02; Cesium cullRequestsWhileMoving): while the camera moves faster than
        // MOVE_FAST_REL camera-distances per second, fine view tiles whose stand-in (<= STANDIN_UP levels up) is already
        // on screen are not requested and the wide ring is not pre-rendered; tiles with nothing to show still load, so
        // the coarse cover never has gaps. MOVE_SETTLE_MS after the last camera the plan re-runs and loads them all.
        val moving = !settled && MOVE_SKIP == 1 && hypot(velE, velN) > MOVE_FAST_REL * camDist
        val ringClip = Array(4) { r -> DoubleArray(4) { cc -> if (r < 2) clip[r][cc] / RING_SCALE else clip[r][cc] } }
        val ring = selectTiles(ringClip, null, aLat, aLon, mLon, near, MAX_TILES + PREFETCH_MAX, j.w, j.h)
        var ahead = emptyList<Key>()
        val dE = (velE * AHEAD_S).coerceIn(-3 * camDist, 3 * camDist); val dN = (velN * AHEAD_S).coerceIn(-3 * camDist, 3 * camDist)
        if (Math.hypot(dE, dN) > 0.05 * camDist) {
            val aheadClip = Array(4) { r -> DoubleArray(4) { cc -> if (cc == 3) clip[r][3] - clip[r][0] * dE - clip[r][1] * dN else clip[r][cc] } }
            ahead = selectTiles(aheadClip, null, aLat, aLon, mLon, near, MAX_TILES, j.w, j.h)
        }
        val visibleSet = keys.toHashSet()
        val grand = keys.filter { it.z > 14 }.map { parentOf(parentOf(it)) }.distinct()
        // ZOOM-IN PRE-RENDER (user 2026-12-02: "getting tiles at different zoom levels for the thing right in front of the
        // screen so zooming in doesn't have to load a new one"): the next finer level under the ZOOMIN_TILES view tiles
        // nearest the screen centre. Queued after AHEAD, before the wide ring; same budgets as all pre-render.
        val zoomIn = if (ZOOMIN_TILES <= 0) emptyList() else centreOrder(keys, aLat, aLon, mLon).asSequence()
            .filter { it.z < MAX_Z && !loader.isEmpty(it) }.take(ZOOMIN_TILES)
            .flatMap { k -> sequenceOf(Key(k.z + 1, 2 * k.x, 2 * k.y), Key(k.z + 1, 2 * k.x + 1, 2 * k.y), Key(k.z + 1, 2 * k.x, 2 * k.y + 1), Key(k.z + 1, 2 * k.x + 1, 2 * k.y + 1)) }
            .toList()
        val ancSet = anc.toHashSet()
        val prefetch = (ahead + zoomIn + (if (moving) emptyList() else ring) + grand).filter { it !in visibleSet && it !in parentSet && it !in ancSet }.distinct()
            .take(if (hot) min(HOT_PREFETCH, PREFETCH_MAX) else PREFETCH_MAX)
        // Tiers (lower loads first): 0 = on-screen with nothing to show yet (+ the parents that cover it), 1 = on-screen
        // fine tiles that already have a stand-in, 2 = pre-render (ahead first, then ring, then grandparents).
        val tiers = HashMap<Key, Int>(); val rank = HashMap<Key, Int>()
        fun covered(k: Key): Boolean { var a = k; repeat(3) { if (a.z <= 13) return false; a = parentOf(a); if (loader.isReady(a)) return true }; return false }
        fun standInShown(k: Key): Boolean { var a = k; repeat(STANDIN_UP) { if (a.z <= 13) return false; a = parentOf(a); if (loader.isReady(a)) return true }; return false }
        // CENTRE FIRST (user 2026-12-02): view tiles nearest the screen centre (camera target) load first.
        val order = if (CENTRE_FIRST == 1) centreOrder(keys, aLat, aLon, mLon) else keys
        var skipped = 0
        order.forEachIndexed { i, k ->
            if (moving && !loader.isReady(k) && standInShown(k)) { skipped++; return@forEachIndexed }
            tiers[k] = if (covered(k)) 1 else 0; rank[k] = i
        }
        parents.forEachIndexed { i, k -> tiers[k] = 0; rank.putIfAbsent(k, i) }
        anc.forEachIndexed { i, k -> tiers.putIfAbsent(k, 1); rank.putIfAbsent(k, keys.size + i) }
        prefetch.forEachIndexed { i, k -> tiers.putIfAbsent(k, 2); rank.putIfAbsent(k, i) }
        droppedSinceLog += loader.plan(tiers, rank)
        keys.forEach { if (it in tiers) loader.request(it) }
        parents.forEach { loader.request(it) }
        anc.forEach { loader.request(it) }
        prefetch.forEach { loader.request(it) }
        // IDLE PRELOAD (user 2026-12-02 "doing less work is better... use empty time to load more and store more on disk";
        // "idle should happen anytime it's not doing work, unless it did all its work"): whenever the loader queue is empty
        // and the phone is not hot, one background thread downloads + unpacks a wider ring (IDLE_RING_SCALE) and two finer
        // levels under the centre into the DISK caches only (raw bodies + decoded meshes; nothing kept in RAM or on the GPU).
        // Each new view gets a fresh list; real loads always go first. Live switch IDLE_PRELOAD (0 = off).
        idleSrc = j to keys; camGen.incrementAndGet()
        if (skipped > 0) {
            moveSkippedSinceLog += skipped
            planner.postDelayed({ if (pendingPlan.get() == null && lastPlanJob === j) plan(j, settled = true) }, MOVE_SETTLE_MS)
        }
        // Swap in the tiles, keeping whatever camera the main thread published most recently.
        val windowOk = run {   // visible region inside the z13 +-3 selection window (see Frame.windowOk)
            val n13 = 1 shl 13
            fun tx13(lon: Double) = floor((lon + 180.0) / 360.0 * n13).toInt()
            fun ty13(lat: Double): Int { val r = Math.toRadians(lat); return floor((1.0 - ln(tan(r) + 1.0 / cos(r)) / Math.PI) / 2.0 * n13).toInt() }
            val cx = tx13(aLon); val cy = ty13(aLat); val b = j.bounds
            tx13(b.southwest.longitude) >= cx - 3 && tx13(b.northeast.longitude) <= cx + 3 &&
                ty13(b.northeast.latitude) >= cy - 3 && ty13(b.southwest.latitude) <= cy + 3
        }
        frameRef.updateAndGet { f -> f?.let { Frame(it.mvp, it.anchorLat, it.anchorLon, it.mLon, keys, prefetch, it.cam, it.tCam, windowOk) } }
        requestDraw()
        val pms = (SystemClock.elapsedRealtimeNanos() - p0) / 1e6; if (pms > planMsMax) planMsMax = pms
        val now = SystemClock.uptimeMillis()
        if (now - lastSummary > 2000) {
            lastSummary = now
            val byZ = keys.groupingBy { it.z }.eachCount().toSortedMap().entries.joinToString(",") { "z${it.key}:${it.value}" }
            val gf = glFrames
            FlyoverTileLog.post("frame zoom=${"%.2f".format(j.zoom)} tilt=${j.tilt} bearing=${"%.0f".format(j.bearing)} f=${"%.0f".format(lastF)} " +
                "camDist=${"%.0f".format(camDist)}m pp=${j.ppx},${j.ppy} view=${j.w}x${j.h} tiles=${keys.size} [$byZ] " +
                "ready=${keys.count { loader.isReady(it) }} empty=${keys.count { loader.isEmpty(it) }} parentsReady=${parents.count { loader.isReady(it) }}/${parents.size} " +
                "prefetch=${prefetch.size} prefetchReady=${prefetch.count { loader.isReady(it) }} ahead=${ahead.size} vel=${"%.0f".format(velE)},${"%.0f".format(velN)}m/s " +
                "queued=${loader.queued()} droppedStale=$droppedSinceLog gpuMB=${gpuBytes / 1_000_000} uploads=$uploadsSinceLog preUploads=$preUploadsSinceLog splatSorts=$sortsSinceLog " +
                "datum=${"%.1f".format(datum)} fading=$fadingNow $drawStats " +
                "googleBase=${if (baseHidden) "OFF" else "on"} hideFlag=${FlyoverRules.int("HIDE_GOOGLE_BASE", 0)} coveredMs=$coveredMsSinceLog " +
                "baseOffMs=$baseOffMsSinceLog baseSwitches=$baseSwitchesSinceLog notCovered=[$notCoveredReason] " +
                "glFrames=$gf glMsAvg=${"%.1f".format(if (gf > 0) glMsSum / gf else 0.0)} glMsMax=${"%.1f".format(glMsMax)} " +
                "sortMsAvg=${"%.1f".format(if (gf > 0) sortMsSum / gf else 0.0)} camToScreenMsAvg=${"%.1f".format(if (gf > 0) latMsSum / gf else 0.0)} " +
                "camToScreenMsMax=${"%.1f".format(latMsMax)} mainUsMax=$mainUsMax planMsMax=${"%.1f".format(planMsMax)} " +
                "texMB=$texMB geoMB=$geoMB splatMB=$splatMB evicted=$evicted uploadMsMax=${"%.1f".format(uploadMsMax)} deferredUploads=$uploadsDeferred " +
                "gpuMs=${run { val n = gpuFramesTimed; if (n > 0) gpuNs.joinToString("/") { "%.2f".format(it / 1e6 / n) } else "-" }} " +
                "gpuMsMax=${"%.2f".format(gpuMaxNs / 1e6)} gpuTimed=$gpuFramesTimed " +
                "gpuBudgetMB=$GPU_BUDGET_MB warmBudgetMB=$WARM_BUDGET_MB ${memCaps()} ${loader.warmStats()} preSkippedFull=$preSkippedFull " +
                "moveSkipped=$moveSkippedSinceLog centreFirst=$CENTRE_FIRST headroom=${"%.2f".format(headroom)} hot=$hot hotSwitches=$hotSwitches " +
                "loadThreads=${loader.allowedThreads()} perfHint=$perfHintState copyMode=$HW_COPY_MODE " +
                "hwDecode=$HW_DECODE colour=$HW_COLOR_RANGE hwInst=${HwAtlasDecoder.poolSize}/${HwAtlasDecoder.maxInstances} surfBlocked=${CrashTrace.surfaceBlocked} hwSurf=${HwAtlasDecoder.surfaceState} adaptive=${HwAtlasDecoder.adaptive} surfN=${HwAtlasDecoder.surfDecodes} surfSize=${HwAtlasDecoder.surfSizeChanges} surfMade=${HwAtlasDecoder.surfCreated} preDisplaced=$preDisplaced idle=q${idleQ.size}/+$idleQueued/done$idleDone/skip$idleSkipped hwPool=$HW_POOL_MAX hwSizeHits=${HwAtlasDecoder.sizeHits} hwReconfigs=${HwAtlasDecoder.reconfigs} hwCreated=${HwAtlasDecoder.created} hwAdaptive=$HW_ADAPTIVE/sup${if (HwAtlasDecoder.adaptiveSupported) 1 else 0}/inst${HwAtlasDecoder.adaptiveInst}/used${HwAtlasDecoder.adaptiveUsed}/fail${HwAtlasDecoder.adaptiveFails}/big${HwAtlasDecoder.adaptiveTooBig}/unsup${HwAtlasDecoder.hwUnsupported}/off=${HwAtlasDecoder.adaptiveOff ?: "-"} standInLoad=${anc.size} standInReady=${anc.count { loader.isReady(it) }} standInUp=$STANDIN_UP zoomIn=${zoomIn.size} zoomInReady=${zoomIn.count { loader.isReady(it) }} ${procMem()} ${tlStats()} ${workStats()} " +
                "dl[${loader.stats()}] " +
                "target=${"%.5f".format(aLat)},${"%.5f".format(aLon)}")
            uploadsSinceLog = 0; preUploadsSinceLog = 0; sortsSinceLog = 0; droppedSinceLog = 0
            glFrames = 0; glMsSum = 0.0; glMsMax = 0.0; sortMsSum = 0.0; latMsSum = 0.0; latMsMax = 0.0; mainUsMax = 0L; planMsMax = 0.0
            uploadMsMax = 0.0; evicted = 0; preSkippedFull = 0; moveSkippedSinceLog = 0; preDisplaced = 0; idleQueued = 0; idleDone = 0; idleSkipped = 0
            gpuNs = LongArray(3); gpuFramesTimed = 0; gpuMaxNs = 0L
            coveredMsSinceLog = 0L; baseOffMsSinceLog = 0L; baseSwitchesSinceLog = 0
        }
    }

    @Volatile private var lastPlanJob: PlanJob? = null
    @Volatile private var preDisplaced = 0
    private val camGen = java.util.concurrent.atomic.AtomicLong()
    private val idleQ = java.util.concurrent.LinkedBlockingDeque<Pair<Key, Long>>()
    @Volatile private var idleDone = 0; @Volatile private var idleSkipped = 0; @Volatile private var idleQueued = 0
    @Volatile private var idleStop = false
    @Volatile private var idleSrc: Pair<PlanJob, List<Key>>? = null
    private val idleThread = thread(name = "flyover-idle", isDaemon = true) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        var filledGen = -1L
        try {
            while (!idleStop) {
                // Only while the loader has nothing queued (real work always first) and the phone is not hot.
                if (IDLE_PRELOAD != 1 || hot || loader.queued() > 0) { Thread.sleep(IDLE_POLL_MS); continue }
                val g = camGen.get()
                if (g != filledGen) {   // new view since the last list: build its list on the plan thread
                    filledGen = g; idleQ.clear()
                    idleSrc?.let { (j, keys) -> planner.post { idleTick(j, g, keys) } }
                    Thread.sleep(IDLE_POLL_MS); continue
                }
                // List finished (everything on disk) -> nothing to do; poll() just waits cheaply.
                val (k, kg) = idleQ.poll(IDLE_POLL_MS, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                if (kg != g) continue
                if (loader.isReady(k) || loader.isEmpty(k) || loader.hasMesh(k)) { idleSkipped++; continue }
                if (loader.diskOnly(k) { IDLE_PRELOAD == 1 && !hot && loader.queued() == 0 }) idleDone++ else idleSkipped++
            }
        } catch (_: InterruptedException) {}
    }
    /** Plan thread: build the idle list for the newest view (wider ring + 2 finer levels under the centre). */
    private fun idleTick(j: PlanJob, gen: Long, keys: List<Key>) {
        if (IDLE_PRELOAD != 1 || gen != camGen.get()) return
        val ringClip = Array(4) { r -> DoubleArray(4) { cc -> if (r < 2) j.clip[r][cc] / IDLE_RING_SCALE else j.clip[r][cc] } }
        val ring = selectTiles(ringClip, null, j.aLat, j.aLon, j.mLon, j.near, IDLE_MAX, j.w, j.h)
        val deep = ArrayList<Key>()
        for (k in centreOrder(keys, j.aLat, j.aLon, j.mLon).take(ZOOMIN_TILES.coerceAtLeast(1))) {
            var level = listOf(k)
            repeat(2) { level = level.filter { it.z < MAX_Z }.flatMap { p -> listOf(Key(p.z + 1, 2 * p.x, 2 * p.y), Key(p.z + 1, 2 * p.x + 1, 2 * p.y), Key(p.z + 1, 2 * p.x, 2 * p.y + 1), Key(p.z + 1, 2 * p.x + 1, 2 * p.y + 1)) }; deep.addAll(level) }
        }
        val want = (deep + ring).distinct().filter { !loader.isReady(it) && !loader.isEmpty(it) }.take(IDLE_MAX)
        idleQ.clear(); for (k in want) idleQ.addLast(k to gen); idleQueued += want.size
    }
    private var lastWantedKeys: Set<Key> = emptySet()
    private var moveSkippedSinceLog = 0
    /** Whole-app memory for the summary, at most every 10 s (Debug.getMemoryInfo costs tens of ms): total PSS, graphics
     *  (GPU + decoder buffers) and native heap, MB. Shows what the decoder keep-alive pool and tile tiers really cost. */
    private var memT = 0L; private var memLine = "pssMB=?"
    private fun procMem(): String {
        val now = SystemClock.uptimeMillis()
        if (now - memT >= 10_000) {
            memT = now
            memLine = runCatching {
                val mi = android.os.Debug.MemoryInfo(); android.os.Debug.getMemoryInfo(mi)
                fun st(k: String) = (mi.getMemoryStat(k)?.toLongOrNull() ?: -1024L) / 1024
                "pssMB=${mi.totalPss / 1024} gfxMB=${st("summary.graphics")} nativeMB=${st("summary.native-heap")}"
            }.getOrElse { "pss=${it.javaClass.simpleName}" }
        }
        return memLine
    }

    /** View tiles ordered by ground distance from the camera target to the tile (0 when the target is inside it). */
    private fun centreOrder(keys: List<Key>, aLat: Double, aLon: Double, mLon: Double): List<Key> = keys.sortedBy { k ->
        val de = (aLon.coerceIn(tileLon(k.x, k.z), tileLon(k.x + 1, k.z)) - aLon) * mLon
        val dn = (aLat.coerceIn(tileLat(k.y + 1, k.z), tileLat(k.y, k.z)) - aLat) * 111320.0
        de * de + dn * dn
    }
    // HEAT-AWARE THROTTLING (user 2026-12-02; Android ADPF thermal API): PowerManager.getThermalHeadroom (1.0 = the
    // point where the phone starts throttling; NaN when asked more than once a second, so read at most once a second).
    // At >= THERMAL_HI: loader threads drop to HOT_THREADS and pre-rendering to HOT_PREFETCH; back below THERMAL_LO
    // everything is restored. THERMAL_GATE = 0 turns it off (live).
    @Volatile private var headroom = Float.NaN; @Volatile private var hot = false; private var hotSwitches = 0; private var lastHeadT = 0L
    private fun thermalTick() {
        val now = SystemClock.uptimeMillis(); if (now - lastHeadT < 1000) return; lastHeadT = now
        val h = if (Build.VERSION.SDK_INT >= 30) runCatching { context.getSystemService(PowerManager::class.java)?.getThermalHeadroom(0) ?: Float.NaN }.getOrDefault(Float.NaN) else Float.NaN
        if (!h.isNaN()) headroom = h
        val want = THERMAL_GATE == 1 && !headroom.isNaN() && (if (hot) headroom > THERMAL_LO else headroom >= THERMAL_HI)
        if (want != hot) {
            hot = want; hotSwitches++
            FlyoverTileLog.post("thermal ${if (hot) "HOT" else "cool"} headroom=${"%.2f".format(headroom)} loadThreads=${if (hot) HOT_THREADS else LOADER_THREADS}")
        }
        loader.setAllowed(if (hot) min(HOT_THREADS, LOADER_THREADS) else LOADER_THREADS)
    }

    private var lastCpuMs = android.os.Process.getElapsedCpuTime(); private var lastCpuT = SystemClock.elapsedRealtime()
    /** Work/heat for the frame summary (user 2026-12-02: battery and heat follow how much work it does): whole-app CPU
     *  (100 = one core busy), thermal status (0 none .. 6 shutdown), battery temperature. Plan thread, every 2 s. */
    private fun workStats(): String = runCatching {
        val cpu = android.os.Process.getElapsedCpuTime(); val t = SystemClock.elapsedRealtime()
        val pct = if (t > lastCpuT) (cpu - lastCpuMs) * 100.0 / (t - lastCpuT) else 0.0
        lastCpuMs = cpu; lastCpuT = t
        val thermal = if (Build.VERSION.SDK_INT >= 29) context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: -1 else -1
        val batt = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        "cpuPct=${"%.0f".format(pct)} thermal=$thermal battC=${"%.1f".format(batt / 10.0)}"
    }.getOrElse { "work=${it.javaClass.simpleName}" }

    /** Least-squares DLT homography (e,n)->(sx,sy) from n >= 4 correspondences (normal equations); row-major, h33 = 1. */
    private fun solveHomography(s: DoubleArray, d: DoubleArray): DoubleArray? {
        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until s.size / 2) {
            val x = s[i * 2]; val y = s[i * 2 + 1]; val u = d[i * 2]; val v = d[i * 2 + 1]
            for (row in arrayOf(doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u),
                                doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v))) {
                for (r in 0 until 8) for (k in 0 until 9) a[r][k] += row[r] * row[k]   // [A^T A | A^T b]
            }
        }
        for (c in 0 until 8) {
            var piv = c
            for (r in c + 1 until 8) if (abs(a[r][c]) > abs(a[piv][c])) piv = r
            if (abs(a[piv][c]) < 1e-12) return null
            val t = a[c]; a[c] = a[piv]; a[piv] = t
            for (r in 0 until 8) {
                if (r == c) continue
                val f = a[r][c] / a[c][c]
                for (k in c until 9) a[r][k] -= f * a[c][k]
            }
        }
        val hh = DoubleArray(9)
        for (i in 0 until 8) hh[i] = a[i][8] / a[i][i]
        hh[8] = 1.0
        return hh
    }

    /** Ground homography (row-major) -> 3x4 camera M = K[r1 r2 r3 t] (row-major), or null if degenerate. */
    private fun cameraFromHomography(hm: DoubleArray, cx: Double, cy: Double, tiltedEnough: Boolean): DoubleArray? {
        val ux = DoubleArray(3) { hm[it] - cx * hm[6 + it] }; val uy = DoubleArray(3) { hm[3 + it] - cy * hm[6 + it] }
        val wv = DoubleArray(3) { hm[6 + it] }
        val a1 = ux[0] * ux[1] + uy[0] * uy[1]; val b1 = wv[0] * wv[1]
        val a2 = ux[0] * ux[0] + uy[0] * uy[0] - ux[1] * ux[1] - uy[1] * uy[1]; val b2 = wv[0] * wv[0] - wv[1] * wv[1]
        val den = a1 * a1 + a2 * a2
        val s = if (den > 0) -(a1 * b1 + a2 * b2) / den else -1.0
        if (tiltedEnough && s > 0) { val fNew = 1.0 / sqrt(s); lastF = if (lastF.isNaN()) fNew else lastF * 0.8 + fNew * 0.2 }
        val f = if (lastF.isNaN()) height / 2.0 / tan(Math.toRadians(15.0)) else lastF
        val g = Array(3) { c -> doubleArrayOf(ux[c] / f, uy[c] / f, wv[c]) }   // columns of K^-1 H
        fun norm(v: DoubleArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        var lam = 2.0 / (norm(g[0]) + norm(g[1]))
        if (!lam.isFinite()) return null
        if (g[2][2] < 0) lam = -lam                                           // target in front of the camera
        val r1 = DoubleArray(3) { lam * g[0][it] }; val r2 = DoubleArray(3) { lam * g[1][it] }; val t = DoubleArray(3) { lam * g[2][it] }
        val r3 = doubleArrayOf(r1[1] * r2[2] - r1[2] * r2[1], r1[2] * r2[0] - r1[0] * r2[2], r1[0] * r2[1] - r1[1] * r2[0])
        val n3 = norm(r3); if (n3 < 1e-9) return null
        val sg = if (r3[2] > 0) -1.0 / n3 else 1.0 / n3                       // +height moves toward the camera
        for (k in 0 until 3) r3[k] *= sg
        val m = DoubleArray(12)
        for (c in 0 until 4) {
            val col = when (c) { 0 -> r1; 1 -> r2; 2 -> r3; else -> t }
            m[c] = f * col[0] + cx * col[2]; m[4 + c] = f * col[1] + cy * col[2]; m[8 + c] = col[2]
        }
        return if (m[11] > 0) m else null
    }

    private fun parentOf(k: Key) = Key(k.z - 1, k.x / 2, k.y / 2)

    /** Camera centre C (east, north, h): clip rows x, y and w all vanish at C (Cramer on rows 0, 1, 3). */
    private fun cameraCentre(c: Array<DoubleArray>): DoubleArray {
        val a = arrayOf(c[0], c[1], c[3])
        fun det(m0: DoubleArray, m1: DoubleArray, m2: DoubleArray) =
            m0[0] * (m1[1] * m2[2] - m1[2] * m2[1]) - m0[1] * (m1[0] * m2[2] - m1[2] * m2[0]) + m0[2] * (m1[0] * m2[1] - m1[1] * m2[0])
        val cols = Array(3) { r -> doubleArrayOf(a[r][0], a[r][1], a[r][2]) }
        val b = DoubleArray(3) { -a[it][3] }
        val d = det(cols[0], cols[1], cols[2])
        return DoubleArray(3) { k ->
            val m = Array(3) { r -> cols[r].copyOf().also { it[k] = b[r] } }
            det(m[0], m[1], m[2]) / d
        }
    }

    private fun tileLon(x: Int, z: Int) = x.toDouble() / (1 shl z) * 360.0 - 180.0
    private fun tileLat(y: Int, z: Int) = Math.toDegrees(atan(sinh(Math.PI * (1 - 2.0 * y / (1 shl z)))))

    /**
     * Exact port of VectorKit (anonymous)::sortBucket (24B156, 0x1b715bf34, read from the arm64 instructions): orders
     * splat items FRONT to back. Pivot = first item with the strictly largest weight (none > 0: leave as is). For each of
     * the pivot's 4 planes count the items on the camera's side; plane choice follows Apple's comparisons literally (a
     * plane's larger side is compared with the previously chosen COUNT). No splitting plane: sort by squared distance from
     * the camera to the item centre (introsort $_0, nearest first). Else partition camera-side items first, recurse.
     */
    private fun sortBucket(cam: DoubleArray, a: MutableList<SortItem>, lo0: Int, hi: Int) {
        var lo = lo0
        while (true) {
            val n = hi - lo
            if (n < 2) return
            var piv = -1; var found = false; var maxW = 0f
            for (i in lo until hi) { val thr = if (found) maxW else 0f; if (a[i].weight > thr) { maxW = a[i].weight; piv = i; found = true } }
            if (piv < 0) return
            val pl = a[piv].planes
            fun side(k: Int, x: Double, y: Double, z: Double) = pl[4 * k] * x + pl[4 * k + 1] * y + pl[4 * k + 2] * z + pl[4 * k + 3]
            val c = LongArray(4)
            for (k in 0 until 4) {
                val camNonPos = side(k, cam[0], cam[1], cam[2]) <= 0.0
                var cnt = 0L
                for (i in lo until hi) if (camNonPos xor (side(k, a[i].cx, a[i].cy, a[i].cz) > 0.0)) cnt++
                c[k] = cnt
            }
            val nn = n.toLong()
            fun mx(ck: Long) = if (nn - ck > ck) nn - ck else ck
            val m0 = mx(c[0])
            val s0 = if (m0 < nn) c[0] else nn; var cnt = if (m0 < nn) c[0] else 0L; var plane = if (m0 < nn) 0 else -1
            val m1 = mx(c[1]); val sel1 = m1 < s0
            if (sel1) { cnt = c[1]; plane = 1 }
            val any1 = if (m0 >= nn) sel1 else true
            val m2 = mx(c[2]); val s2 = if (any1) cnt else nn; val sel2 = m2 < s2
            if (sel2) { cnt = c[2]; plane = 2 }
            val any2 = if (m2 >= s2) any1 else true
            val m3 = mx(c[3]); val s3 = if (any2) cnt else nn
            if (m3 < s3) { cnt = c[3]; plane = 3 }
            else if (!any2) {
                val sub = a.subList(lo, hi).sortedBy { (it.cx - cam[0]).let { d -> d * d } + (it.cy - cam[1]).let { d -> d * d } + (it.cz - cam[2]).let { d -> d * d } }
                for (i in sub.indices) a[lo + i] = sub[i]
                return
            }
            val mid = lo + cnt.toInt()
            val camPos = side(plane, cam[0], cam[1], cam[2]) > 0.0
            var i = lo; var j = mid
            while (i != mid) {
                if ((side(plane, a[i].cx, a[i].cy, a[i].cz) > 0.0) == camPos) i++
                else { val t = a[i]; a[i] = a[j]; a[j] = t; j++ }
            }
            sortBucket(cam, a, lo, mid)
            lo = mid
        }
    }

    /**
     * Screen-size quadtree over z13..MAX_Z: starts from the z13 tiles under the visible region (+-3 around the target),
     * drops tiles fully outside the view (ground AND a ROOF_M box tested against the clip planes), and splits a tile
     * while it reaches the near plane or spans more than REFINE_PX on screen - biggest first - until MAX_TILES.
     */
    private fun selectTiles(c: Array<DoubleArray>, b: LatLngBounds?, aLat: Double, aLon: Double, mLon: Double, near: Double, maxTiles: Int, sw: Int, sh: Int): List<Key> {
        fun lonOf(x: Int, z: Int) = x.toDouble() / (1 shl z) * 360.0 - 180.0
        fun latOf(y: Int, z: Int) = Math.toDegrees(atan(sinh(Math.PI * (1 - 2.0 * y / (1 shl z)))))
        val pts = Array(8) { DoubleArray(4) }
        fun measure(k: Key): Double {          // < 0: not visible; +INF: reaches the near plane; else screen span px
            val e0 = (lonOf(k.x, k.z) - aLon) * mLon; val e1 = (lonOf(k.x + 1, k.z) - aLon) * mLon
            val n0 = (latOf(k.y + 1, k.z) - aLat) * 111320.0; val n1 = (latOf(k.y, k.z) - aLat) * 111320.0
            var j = 0
            for (hh in doubleArrayOf(0.0, ROOF_M)) for (e in doubleArrayOf(e0, e1)) for (n in doubleArrayOf(n0, n1)) {
                for (r in 0 until 4) pts[j][r] = c[r][0] * e + c[r][1] * n + c[r][2] * hh + c[r][3]
                j++
            }
            if (pts.all { it[0] < -it[3] } || pts.all { it[0] > it[3] } || pts.all { it[1] < -it[3] } ||
                pts.all { it[1] > it[3] } || pts.all { it[3] < near }) return -1.0
            if (pts.any { it[3] < near }) return Double.POSITIVE_INFINITY
            var span = 0.0
            for (p in 0 until 4) for (q in p + 1 until 4) {   // the 4 ground corners
                val dx = (pts[p][0] / pts[p][3] - pts[q][0] / pts[q][3]) * sw / 2
                val dy = (pts[p][1] / pts[p][3] - pts[q][1] / pts[q][3]) * sh / 2
                span = max(span, hypot(dx, dy))
            }
            return span
        }
        val n13 = 1 shl 13
        fun tx(lon: Double) = floor((lon + 180.0) / 360.0 * n13).toInt().coerceIn(0, n13 - 1)
        fun ty(lat: Double): Int {
            val r = Math.toRadians(lat)
            return floor((1.0 - ln(tan(r) + 1.0 / cos(r)) / Math.PI) / 2.0 * n13).toInt().coerceIn(0, n13 - 1)
        }
        val cx = tx(aLon); val cy = ty(aLat)
        val todo = PriorityQueue<Pair<Double, Key>>(compareByDescending { it.first })
        val bx0 = if (b == null) cx - 3 else max(tx(b.southwest.longitude), cx - 3); val bx1 = if (b == null) cx + 3 else min(tx(b.northeast.longitude), cx + 3)
        val by0 = if (b == null) cy - 3 else max(ty(b.northeast.latitude), cy - 3); val by1 = if (b == null) cy + 3 else min(ty(b.southwest.latitude), cy + 3)
        for (x in bx0..bx1)
            for (y in by0..by1) {
                val k = Key(13, x, y); val sp = measure(k); if (sp >= 0) todo.add(sp to k)
            }
        val out = ArrayList<Key>()
        var count = todo.size
        while (todo.isNotEmpty()) {
            val (sp, k) = todo.poll()!!
            if (k.z >= MAX_Z || sp <= REFINE_PX || count + 3 > maxTiles) { out.add(k); continue }
            count--
            for (dx in 0..1) for (dy in 0..1) {
                val ch = Key(k.z + 1, k.x * 2 + dx, k.y * 2 + dy); val cs = measure(ch)
                if (cs >= 0) { todo.add(cs to ch); count++ }
            }
        }
        return out
    }

    // ---------------- TextureView.SurfaceTextureListener (main thread) -> GL thread ----------------
    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        gl.post {
            runCatching { eglInit(st); glInit() }.onFailure { FlyoverTileLog.post("egl/gl init error ${it.message}"); return@post }
            vw = max(1, w); vh = max(1, h); GLES30.glViewport(0, 0, vw, vh)
            drawFrame()
        }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
        gl.post { vw = max(1, w); vh = max(1, h); if (eglSurface != EGL14.EGL_NO_SURFACE) { GLES30.glViewport(0, 0, vw, vh); drawFrame() } }
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        // Release EGL, then the SurfaceTexture (we own it: returning false). Android calls onDetachedFromWindow BEFORE
        // this callback, so the GL thread is quit here (after cleanup), never in onDetachedFromWindow.
        gl.post { glRelease(); st.release(); if (!isAttachedToWindow) glThread.quitSafely() }
        return false
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.applicationContext.registerComponentCallbacks(trimCb)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        context.applicationContext.unregisterComponentCallbacks(trimCb)
        planner.removeCallbacksAndMessages(null); planThread.quitSafely()
        loader.shutdown(); idleStop = true; idleThread.interrupt()
    }

    // ---------------- GL thread ----------------
    private fun eglInit(st: SurfaceTexture) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2); check(EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) { "eglInitialize" }
        val cfgs = arrayOfNulls<EGLConfig>(1); val num = IntArray(1)
        fun choose(depth: Int) = EGL14.eglChooseConfig(eglDisplay, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_DEPTH_SIZE, depth, EGL14.EGL_RENDERABLE_TYPE,
            EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_NONE), 0, cfgs, 0, 1, num, 0) && num[0] > 0
        check(choose(24) || choose(16)) { "no RGBA8888 ES3 config" }   // 24-bit: near/far ratio is 40000 with the real camera
        eglContext = EGL14.eglCreateContext(eglDisplay, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfgs[0], st, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent ${EGL14.eglGetError()}" }
        // Zero-copy route check (user 2026-12-02 "do the iOS way"): what decoder-output -> GPU texture would need here.
        runCatching {
            val gx = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""; val ex = EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS) ?: ""
            FlyoverTileLog.post("gl zero-copy check: renderer=${GLES30.glGetString(GLES30.GL_RENDERER)} " +
                listOf("GL_EXT_YUV_target", "GL_OES_EGL_image_external_essl3", "GL_OES_EGL_image_external").joinToString(" ") { "$it=${it in gx.split(' ')}" } + " " +
                listOf("EGL_ANDROID_image_native_buffer", "EGL_ANDROID_get_native_client_buffer", "EGL_KHR_image_base").joinToString(" ") { "$it=${it in ex.split(' ')}" })
        }
    }

    private fun glInit() {
        val vs = compile(GLES30.GL_VERTEX_SHADER, """#version 300 es
            layout(location=0) in vec3 aPos; layout(location=1) in vec2 aUv;
            uniform mat4 uMvp; uniform vec3 uOff;
            out vec2 vUv; out vec2 vWorld;
            void main(){
              gl_Position = uMvp * vec4(aPos.x + uOff.x, aPos.y + uOff.y, aPos.z + uOff.z, 1.0);
              vUv = aUv; vWorld = aPos.xy + uOff.xy; }""")
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, """#version 300 es
            precision highp float; in vec2 vUv; in vec2 vWorld; uniform sampler2D uTex; uniform vec4 uClip; uniform float uAlpha;
            uniform sampler2D uTexUv; uniform int uYuv; uniform mat3 uYuvM; uniform vec2 uYuvY;
            out vec4 color;
            void main(){
              if (uClip.z > uClip.x && (vWorld.x < uClip.x || vWorld.x > uClip.z || vWorld.y < uClip.y || vWorld.y > uClip.w)) discard;
              vec2 tc = vec2(vUv.x, 1.0 - vUv.y);
              // Hardware-decoded atlas (HwAtlasDecoder): Y (R8) + UV (RG8) -> RGB with the decoder's range/standard,
              // the same matrix AOSP ColorConverter applies for BitmapFactory, so the result matches the RGBA path.
              vec3 rgb = uYuv == 1
                ? clamp(uYuvM * vec3((texture(uTex, tc).r - uYuvY.x) * uYuvY.y, texture(uTexUv, tc).rg - 0.5), 0.0, 1.0)
                : texture(uTex, tc).rgb;
              color = vec4(rgb * uAlpha, uAlpha); }""")
        program = GLES30.glCreateProgram(); GLES30.glAttachShader(program, vs); GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val ok = IntArray(1); GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { GLES30.glGetProgramInfoLog(program) }
        GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs)
        uMvp = GLES30.glGetUniformLocation(program, "uMvp"); uOff = GLES30.glGetUniformLocation(program, "uOff")
        uTex = GLES30.glGetUniformLocation(program, "uTex")
        uTexUv = GLES30.glGetUniformLocation(program, "uTexUv"); uYuv = GLES30.glGetUniformLocation(program, "uYuv")
        uYuvM = GLES30.glGetUniformLocation(program, "uYuvM"); uYuvY = GLES30.glGetUniformLocation(program, "uYuvY")
        uClip = GLES30.glGetUniformLocation(program, "uClip"); uAlpha = GLES30.glGetUniformLocation(program, "uAlpha")
        // Vegetation splats = Apple's Flyover::splat_vertex / splat_fragment (iOS 24B156 VectorKit default.metallib, AIR read
        // with llvm-dis 2026-12-01). Per splat triangle: flat albedo (sRGB-encoded bytes, NOT decoded here, as in Apple's
        // vertex stage), barycentric b, and the layer's alphaConcentration c / alphaPreFactor p (from the tile itself,
        // R3dCodec.splatShading, half precision). Fragment: alpha = min(0.99, p * a * pow(b0*b1*b2, c)).
        // Apple's PBR splat path (normals/specular) is off unless the debug default VKEnableFlyoverPbrSplatRendering is
        // set (-[VKDebugSettings init] reads it with boolForKey:, absent = NO), so splats are unlit here too.
        // Output is premultiplied for back-to-front "over" blending into fboSplat (see drawFrame).
        val svs = compile(GLES30.GL_VERTEX_SHADER, """#version 300 es
            layout(location=0) in vec3 aPos; layout(location=1) in vec4 aCol; layout(location=2) in uint aGroup;
            uniform mat4 uMvp; uniform vec3 uOff; uniform vec2 uGroups[${AppleFlyoverSource.MAX_SPLAT_GROUPS}];
            flat out vec4 vCol; out vec3 vBary; flat out vec2 vAlpha; out vec2 vWorld;
            void main(){
              gl_Position = uMvp * vec4(aPos.x + uOff.x, aPos.y + uOff.y, aPos.z + uOff.z, 1.0);
              vWorld = aPos.xy + uOff.xy;
              int k = gl_VertexID % 3;
              vBary = vec3(k == 0 ? 1.0 : 0.0, k == 1 ? 1.0 : 0.0, k == 2 ? 1.0 : 0.0);
              vCol = aCol; vAlpha = uGroups[min(aGroup, ${AppleFlyoverSource.MAX_SPLAT_GROUPS - 1}u)]; }""")
        val sfs = compile(GLES30.GL_FRAGMENT_SHADER, """#version 300 es
            precision highp float; flat in vec4 vCol; in vec3 vBary; flat in vec2 vAlpha; in vec2 vWorld;
            uniform vec4 uClip; uniform float uAlpha; out vec4 color;
            void main(){
              if (uClip.z > uClip.x && (vWorld.x < uClip.x || vWorld.x > uClip.z || vWorld.y < uClip.y || vWorld.y > uClip.w)) discard;
              float p = vBary.x * vBary.y * vBary.z;
              if (p <= 0.0 || vCol.a <= 0.0) discard;
              float a = min(0.99, vAlpha.y * vCol.a * pow(p, vAlpha.x)) * uAlpha;
              color = vec4(vCol.rgb * a, a); }""")
        splatProgram = link(svs, sfs)
        sMvp = GLES30.glGetUniformLocation(splatProgram, "uMvp"); sOff = GLES30.glGetUniformLocation(splatProgram, "uOff")
        sGroups = GLES30.glGetUniformLocation(splatProgram, "uGroups")
        sClip = GLES30.glGetUniformLocation(splatProgram, "uClip"); sAlpha = GLES30.glGetUniformLocation(splatProgram, "uAlpha")
        // Resolve = Apple's Flyover::intermediate_resolve_tile + final_resolve_color: splat colour = weighted average of the
        // sRGB-encoded albedos (accum / total weight), decoded to linear, times opacity (1 - T), plus (1 - opacity) x the
        // background in linear light. Background here = the Flyover mesh (decoded from its sRGB atlas); where there is no
        // mesh the Google map shows through and Android composites that last step in encoded space (not Apple's linear).
        // fboMesh is premultiplied (opaque tiles alpha 1; a fading tile blends in at its fade alpha). Output is
        // premultiplied for the transparent TextureView.
        val rvs = compile(GLES30.GL_VERTEX_SHADER, """#version 300 es
            out vec2 vUv;
            void main(){ vec2 q = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2)); vUv = q;
              gl_Position = vec4(q * 2.0 - 1.0, 0.0, 1.0); }""")
        val rfs = compile(GLES30.GL_FRAGMENT_SHADER, """#version 300 es
            precision highp float; in vec2 vUv; uniform sampler2D uMesh; uniform sampler2D uSplat; out vec4 color;
            vec3 toLin(vec3 c){ return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), c)); }
            vec3 toSrgb(vec3 l){ return mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), l)); }
            void main(){
              vec4 m = texture(uMesh, vUv); vec4 s = texture(uSplat, vUv);
              float op = s.a;
              vec3 splat = op > 0.0 ? toLin(clamp(s.rgb / op, 0.0, 1.0)) * op : vec3(0.0);
              float outA = op + (1.0 - op) * m.a;
              if (outA <= 0.0) { color = vec4(0.0); return; }
              vec3 mesh = m.a > 0.0 ? toLin(clamp(m.rgb / m.a, 0.0, 1.0)) * m.a : vec3(0.0);   // fboMesh is premultiplied
              vec3 lin = splat + (1.0 - op) * mesh;
              color = vec4(toSrgb(lin / outA) * outA, outA); }""")
        resolveProgram = link(rvs, rfs)
        rMesh = GLES30.glGetUniformLocation(resolveProgram, "uMesh"); rSplat = GLES30.glGetUniformLocation(resolveProgram, "uSplat")
        gpuTimer = (GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: "").contains("GL_EXT_disjoint_timer_query")
        if (gpuTimer) { GLES30.glGenQueries(12, gpuQ, 0); gpuQUsed.fill(false); gpuRing = 0 }
        FlyoverTileLog.post("gpu timer ${if (gpuTimer) "on (EXT_disjoint_timer_query)" else "UNAVAILABLE: no EXT_disjoint_timer_query"}")
    }

    private fun link(vs: Int, fs: Int): Int {
        val p = GLES30.glCreateProgram(); GLES30.glAttachShader(p, vs); GLES30.glAttachShader(p, fs); GLES30.glLinkProgram(p)
        val ok = IntArray(1); GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { GLES30.glGetProgramInfoLog(p) }
        GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs)
        return p
    }

    /**
     * (Re)creates the offscreen targets at the view size: texMesh (RGBA8, mesh colour), texSplat (RGBA8, premultiplied
     * splat accumulation) and one DEPTH_COMPONENT24 renderbuffer shared by both FBOs (splats depth-test against the mesh).
     * All three formats are required-renderable in GLES 3.0. Returns false (and logs) if a framebuffer is incomplete.
     */
    private fun ensureTargets(): Boolean {
        if (fboMesh != 0 && fbW == vw && fbH == vh) return true
        freeTargets()
        val t = IntArray(2); GLES30.glGenTextures(2, t, 0); texMesh = t[0]; texSplat = t[1]
        for (tex in t) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, vw, vh)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
        val r = IntArray(1); GLES30.glGenRenderbuffers(1, r, 0); depthRb = r[0]
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, depthRb)
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, vw, vh)
        val f = IntArray(2); GLES30.glGenFramebuffers(2, f, 0); fboMesh = f[0]; fboSplat = f[1]
        var ok = true
        for ((fbo, tex) in listOf(fboMesh to texMesh, fboSplat to texSplat)) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
            GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, depthRb)
            val st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (st != GLES30.GL_FRAMEBUFFER_COMPLETE) { ok = false; FlyoverTileLog.post("offscreen target incomplete 0x${Integer.toHexString(st)} ${vw}x$vh") }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        fbW = vw; fbH = vh
        if (!ok) freeTargets() else FlyoverTileLog.post("offscreen targets ${vw}x$vh ready")
        return ok
    }

    private fun freeTargets() {
        if (fboMesh != 0) GLES30.glDeleteFramebuffers(2, intArrayOf(fboMesh, fboSplat), 0)
        if (texMesh != 0) GLES30.glDeleteTextures(2, intArrayOf(texMesh, texSplat), 0)
        if (depthRb != 0) GLES30.glDeleteRenderbuffers(1, intArrayOf(depthRb), 0)
        fboMesh = 0; fboSplat = 0; texMesh = 0; texSplat = 0; depthRb = 0; fbW = 0; fbH = 0
    }

    /**
     * Back-to-front order of one tile's splat triangles for this camera (far first), written into its index buffer.
     * Key = clip w of the triangle centroid (= view depth). Apple sorts the same way in spirit (per-frame tile order +
     * per-splat depth comparator in updateSplatsOrdersLate) but with its own octile/plane buckets (sortBucket); the
     * front-to-back transmittance accumulation of splat_fragment equals back-to-front premultiplied "over" in this order.
     */
    private fun sortSplats(t: GlTile, fr: Frame, oe: Double, on: Double, oz: Float) {
        val n = t.splatCount / 3; val c = t.splatCentroids; val m = fr.mvp
        var ib = sortBuf
        if (ib == null || ib.capacity() < n * 3) { ib = ByteBuffer.allocateDirect(n * 12).order(ByteOrder.nativeOrder()).asIntBuffer(); sortBuf = ib }
        ib!!.clear()
        // Each layer (Apple SplatsInstance) is sorted on its own: its triangles stay in its own index range.
        val gf = AppleFlyoverSource.GROUP_FLOATS
        for (g in 0 until t.splatGroups.size / gf) {
            val t0 = t.splatGroups[g * gf + 2].toInt() / 3; val tn = t.splatGroups[g * gf + 3].toInt() / 3
            val keys = LongArray(tn)
            for (q in 0 until tn) {
                val i = t0 + q
                val w = (m[3] * (c[3 * i] + oe) + m[7] * (c[3 * i + 1] + on) + m[11] * (c[3 * i + 2] + oz) + m[15]).toFloat()
                val b = (-w).toRawBits(); val sk = b xor ((b shr 31) and 0x7fffffff)
                keys[q] = (sk.toLong() shl 32) or i.toLong()
            }
            keys.sort()
            for (j in 0 until tn) { val i = (keys[j] and 0xffffffffL).toInt(); ib.put(3 * i); ib.put(3 * i + 1); ib.put(3 * i + 2) }
        }
        ib.position(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, t.splatIbo)
        GLES30.glBufferSubData(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0, n * 12, ib)
        t.sortedFor = fr; t.sortedCam = doubleArrayOf(fr.cam[0] - oe, fr.cam[1] - on, fr.cam[2] - oz); sortsSinceLog++
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type); GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
        val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { GLES30.glGetShaderInfoLog(s) }; return s
    }

    /**
     * Draws every visible tile that has arrived; missing tiles = the map shows. Three passes:
     *  1. meshes -> fboMesh (opaque, depth written to the shared depth buffer),
     *  2. splats -> fboSplat (depth-tested against the meshes, no depth write), each tile's triangles sorted back to
     *     front and tiles drawn far to near, premultiplied "over" blending,
     *  3. resolve -> the TextureView (Apple's encoded-average -> linear composite, see glInit), premultiplied alpha.
     */
    private fun drawFrame() {
        if (eglSurface == EGL14.EGL_NO_SURFACE) return
        val tGl = SystemClock.elapsedRealtimeNanos()
        val fr = frame
        if (fr == null || !ensureTargets()) {
            updateBaseCover(null, emptyList())
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glClearColor(0f, 0f, 0f, 0f); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface); return
        }
        run {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboMesh)
            gpuBegin(0)
            GLES30.glClearColor(0f, 0f, 0f, 0f); GLES30.glDepthMask(true)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST); GLES30.glDepthFunc(GLES30.GL_LEQUAL)
            GLES30.glUseProgram(program)
            GLES30.glUniformMatrix4fv(uMvp, 1, false, fr.mvp, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glUniform1i(uTex, 0); GLES30.glUniform1i(uTexUv, 1)
            val now = SystemClock.uptimeMillis()
            // Uploads first, all of them under UPLOAD_BUDGET_MS per frame (visible tiles' stand-ins coarsest first, then the
            // tiles); a tile not uploaded yet keeps showing its (<= 3 levels up) stand-in, leftovers go next frame.
            val deferred = uploadVisible(fr)
            val drawn = drawList(fr).filter { glTiles[it] != null }
            updateBaseCover(fr, drawn)
            latchDatum(fr, drawn)
            updateFades(drawn, now)
            val fading = drawn.filter { fadeOf(it, now) < 1f }.toHashSet()
            // Draw order: settled tiles, then the level each fading tile replaces (clipped to the fading tile's square),
            // then the fading tiles at their fade alpha (prJQ ff99842 fade, adapted to the offscreen targets).
            val entries = ArrayList<DrawEntry>()
            for (k in drawn) if (k !in fading) entries.add(DrawEntry(k, glTiles[k]!!, null, 1f))
            for (k in drawn) if (k in fading) for (u in underOf[k].orEmpty()) glTiles[u]?.let { entries.add(DrawEntry(u, it, k, 1f)) }
            val fadeStart = entries.size
            for (k in drawn) if (k in fading) entries.add(DrawEntry(k, glTiles[k]!!, null, fadeOf(k, now)))
            for (en in entries) en.t.lastUsed = now
            fadingNow = fading.size
            // Pass 1: textured meshes (every height layer) into fboMesh, premultiplied. Opaque tiles write alpha 1; fading
            // tiles blend "over" them, nudged toward the camera so they win coincident surfaces.
            for ((i, en) in entries.withIndex()) {
                if (i == fadeStart) {
                    GLES30.glEnable(GLES30.GL_BLEND); GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                    GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL); GLES30.glPolygonOffset(-1f, -1f)
                }
                setClip(uClip, en.clip, fr); GLES30.glUniform1f(uAlpha, en.alpha)
                drawMesh(en.t, fr)
            }
            if (fadeStart < entries.size) { GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL); GLES30.glDisable(GLES30.GL_BLEND) }
            GLES30.glBindVertexArray(0)   // sortSplats/uploads below bind buffers: keep them out of a tile's VAO
            gpuEnd(); gpuBegin(1)
            // Pass 2: vegetation splats into fboSplat (cleared to 0; depth shared with the meshes, tested, not written).
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboSplat)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val splatEntries = entries.filter { it.t.splatCount > 0 }
            if (splatEntries.isNotEmpty()) {
                // Re-sort a tile only once the camera has moved more than SORT_REL of its distance to the tile since the
                // last sort (the back-to-front order barely changes below that), nearest first, within SORT_BUDGET_MS per
                // frame so sorting never holds the frame back (phone 20:41-20:42: 430 tile sorts/s with a sort every frame).
                val ts = SystemClock.elapsedRealtimeNanos()
                val stale = ArrayList<Pair<GlTile, Double>>()
                for (t in splatEntries.map { it.t }.distinct()) {
                    val oe = (t.centreLon - fr.anchorLon) * fr.mLon; val on = (t.centreLat - fr.anchorLat) * 111320.0; val oz = dz(t)
                    val rx = fr.cam[0] - oe; val ry = fr.cam[1] - on; val rz = fr.cam[2] - oz
                    val dist = sqrt(rx * rx + ry * ry + rz * rz)
                    val sc = t.sortedCam
                    val moved = if (sc == null) Double.MAX_VALUE else sqrt((rx - sc[0]) * (rx - sc[0]) + (ry - sc[1]) * (ry - sc[1]) + (rz - sc[2]) * (rz - sc[2]))
                    if (moved > SORT_REL * dist) stale.add(t to dist)
                }
                stale.sortBy { it.second }
                var sorted = 0
                for ((t, _) in stale) {
                    if (sorted > 0 && (SystemClock.elapsedRealtimeNanos() - ts) / 1e6 > SORT_BUDGET_MS) break
                    sortSplats(t, fr, (t.centreLon - fr.anchorLon) * fr.mLon, (t.centreLat - fr.anchorLat) * 111320.0, dz(t)); sorted++
                }
                sortMsSum += (SystemClock.elapsedRealtimeNanos() - ts) / 1e6
                if (sorted < stale.size) requestDraw()      // finish the backlog on the next frames
                GLES30.glUseProgram(splatProgram)
                GLES30.glUniformMatrix4fv(sMvp, 1, false, fr.mvp, 0)
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                GLES30.glDepthMask(false)
                val stride = AppleFlyoverSource.SPLAT_STRIDE; val gf = AppleFlyoverSource.GROUP_FLOATS
                // Items = every splat layer of every drawn tile, ordered by Apple's sortBucket (front to back), then drawn
                // in reverse: back-to-front "over" gives the same pixels as Apple's front-to-back transmittance blend.
                // A clipped (replaced-level) entry uses the fading tile's square as its footprint, which is what it covers.
                val items = ArrayList<SortItem>()
                for (en in splatEntries) {
                    val t = en.t; val k = en.clip ?: en.k
                    val oe = (t.centreLon - fr.anchorLon) * fr.mLon; val on = (t.centreLat - fr.anchorLat) * 111320.0
                    val oz = dz(t)
                    val e0 = (tileLon(k.x, k.z) - fr.anchorLon) * fr.mLon; val e1 = (tileLon(k.x + 1, k.z) - fr.anchorLon) * fr.mLon
                    val n0 = (tileLat(k.y + 1, k.z) - fr.anchorLat) * 111320.0; val n1 = (tileLat(k.y, k.z) - fr.anchorLat) * 111320.0
                    for (g in 0 until t.splatGroups.size / gf) {
                        if (t.splatGroups[g * gf + 3] <= 0f) continue
                        val z0 = t.splatGroups[g * gf + 4].toDouble() + oz; val z1 = t.splatGroups[g * gf + 5].toDouble() + oz
                        items.add(SortItem(t, g, oe, on, oz, en.clip, en.alpha, (e0 + e1) / 2, (n0 + n1) / 2, (z0 + z1) / 2,
                            Math.hypot(e1 - e0, n1 - n0).toFloat(),
                            doubleArrayOf(0.0, 1.0, 0.0, -n0, 0.0, 1.0, 0.0, -n1, 1.0, 0.0, 0.0, -e0, 1.0, 0.0, 0.0, -e1)))
                    }
                }
                if (items.size > 1) sortBucket(fr.cam, items, 0, items.size)
                var bound: GlTile? = null
                for (it in items.asReversed()) {
                    val t = it.tile
                    if (t !== bound) {
                        bound = t
                        GLES30.glUniform3f(sOff, it.oe.toFloat(), it.on.toFloat(), it.oz)
                        GLES30.glUniform2fv(sGroups, t.alphaPairs.size / 2, t.alphaPairs, 0)
                        GLES30.glBindVertexArray(t.splatVao)
                    }
                    setClip(sClip, it.clip, fr); GLES30.glUniform1f(sAlpha, it.alpha)
                    val first = t.splatGroups[it.group * gf + 2].toInt(); val count = t.splatGroups[it.group * gf + 3].toInt()
                    GLES30.glDrawElements(GLES30.GL_TRIANGLES, count, GLES30.GL_UNSIGNED_INT, first * 4)
                }
                GLES30.glBindVertexArray(0)
                GLES30.glDepthMask(true); GLES30.glDisable(GLES30.GL_BLEND)
            }
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0); GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
            gpuEnd(); gpuBegin(2)
            // Pass 3: resolve onto the TextureView.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glClearColor(0f, 0f, 0f, 0f); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisableVertexAttribArray(0); GLES30.glDisableVertexAttribArray(1)
            GLES30.glUseProgram(resolveProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texMesh); GLES30.glUniform1i(rMesh, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texSplat); GLES30.glUniform1i(rSplat, 1)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            gpuEnd(); gpuFrameDone()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            // Pre-render: move up to UPLOADS_PER_FRAME decoded pre-fetch tiles onto the GPU now, so they draw with no
            // upload stall the frame they enter the view (each loader completion posts another frame, so the backlog drains).
            val protect = HashSet<Key>(fr.keys); protect.addAll(drawn); underOf.values.forEach { protect.addAll(it) }
            for (k in fr.keys) { var a = k; repeat(maxOf(2, STANDIN_UP)) { if (a.z > 13) { a = parentOf(a); protect.add(a) } } }
            var budget = if (deferred > 0) 0 else UPLOADS_PER_FRAME   // visible cover first
            // HOLD BETTER (user 2026-12-02 "there must be a way to hold it better"; phone 19:46-19:47: pre-render uploads
            // were skipped 223-323 times per summary because the GPU sat at its 400 MB cap, so zoom-in / stand-in tiles
            // waited decoded in RAM and uploaded only when they came on screen). With PRE_DISPLACE (live, default 1) a
            // ready pre-render tile takes the place of the FARTHEST GPU tile that is not on screen, not a stand-in and not
            // pre-render itself; eviction then drops non-pre-render tiles before pre-render ones (no evict/re-upload loop).
            // PRE_DISPLACE = 0 restores the old rule (stop at 90% of the cap).
            val preSet = if (PRE_DISPLACE == 1) fr.prefetch.toHashSet() else emptySet()
            var victims: ArrayDeque<Key>? = null
            for (k in fr.prefetch) {
                if (budget <= 0) break
                if (glTiles.containsKey(k) || loader.ready(k) == null) continue
                if (gpuBytes >= gpuCapBytes / 10 * 9) {
                    if (PRE_DISPLACE != 1) { preSkippedFull++; break }
                    if (victims == null) {
                        fun dist(t: GlTile) = hypot((t.centreLon - fr.anchorLon) * fr.mLon, (t.centreLat - fr.anchorLat) * 111320.0)
                        victims = ArrayDeque(glTiles.entries.filter { it.key !in protect && it.key !in preSet }
                            .sortedByDescending { dist(it.value) }.map { it.key })
                    }
                    val v = victims.removeFirstOrNull() ?: run { preSkippedFull++; null } ?: break
                    val vt = glTiles.remove(v) ?: continue
                    freeGl(vt); loader.forget(v); gpuBytes -= vt.bytes; evicted++; preDisplaced++
                }
                val t = upload(k)
                if (t != null) { budget--; preUploadsSinceLog++; gpuBytes += t.bytes }
            }
            evict(protect, fr, preSet)
            if (deferred > 0) requestDraw()
            val e = GLES30.glGetError(); if (e != 0) FlyoverTileLog.post("gl error 0x${Integer.toHexString(e)}")
            // Keep drawing at display rate while a tile is fading in (GL thread has a Looper, so Choreographer works here).
            if (fading.isNotEmpty()) (choreo ?: Choreographer.getInstance().also { choreo = it }).postFrameCallback { requestDraw() }
        }
        perfHint(SystemClock.elapsedRealtimeNanos() - tGl)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        val tEnd = SystemClock.elapsedRealtimeNanos()
        val ms = (tEnd - tGl) / 1e6; glFrames++; glMsSum += ms; if (ms > glMsMax) glMsMax = ms
        // Camera -> screen latency, measured once per camera (first frame that shows it; idle redraws don't count).
        if (fr.tCam > 0L && fr.tCam != lastLatCam) { lastLatCam = fr.tCam; val lat = (tEnd - fr.tCam) / 1e6; latMsSum += lat; if (lat > latMsMax) latMsMax = lat }
    }

    /**
     * Which tiles to draw: each selected tile once it has arrived; else (iOS VectorKit addFallbackData, research RE-005
     * C11) its FINER descendants 1, then 2 levels down when every tile at that depth is ready or empty (all-or-nothing per
     * depth, so no holes); else its parent at most STANDIN_UP levels coarser (iOS allows 3; user 2026-12-01 chose
     * "slightly coarser only" = 1, the blur fix). A tile is dropped when an ancestor in the list already covers it (never
     * the same buildings twice). Tiles Apple has no mesh for (EMPTY) draw nothing. Counts go to drawStats (frame summary).
     */
    @Volatile private var drawStats = ""
    private fun drawList(fr: Frame): List<Key> {
        fun avail(k: Key) = glTiles.containsKey(k)   // uploads happen first, budgeted, in uploadVisible
        fun done(k: Key) = avail(k) || loader.isEmpty(k)
        fun kids(k: Key) = listOf(Key(k.z + 1, 2 * k.x, 2 * k.y), Key(k.z + 1, 2 * k.x + 1, 2 * k.y),
            Key(k.z + 1, 2 * k.x, 2 * k.y + 1), Key(k.z + 1, 2 * k.x + 1, 2 * k.y + 1))
        val pick = LinkedHashSet<Key>()
        var finer = 0; var coarser = 0; var holes = 0; val why = java.util.TreeMap<String, Int>()
        for (k in fr.keys) {
            if (avail(k)) { pick.add(k); continue }
            if (loader.isEmpty(k)) continue
            val d1 = if (k.z + 1 <= MAX_Z) kids(k) else emptyList()
            if (d1.isNotEmpty() && d1.all { done(it) }) { d1.filter { avail(it) }.forEach { pick.add(it) }; finer++; continue }
            val d2 = if (k.z + 2 <= MAX_Z) d1.flatMap { kids(it) } else emptyList()
            if (d2.isNotEmpty() && d2.all { done(it) }) { d2.filter { avail(it) }.forEach { pick.add(it) }; finer++; continue }
            var a = k; var found = false
            for (j in 0 until STANDIN_UP) { if (a.z <= 13) break; a = parentOf(a); if (avail(a)) { pick.add(a); found = true; break } }
            if (found) coarser++ else { holes++; val r = loader.stage(k); why[r] = (why[r] ?: 0) + 1 }
        }
        val out = pick.filter { k ->
            var a = k; var covered = false
            for (j in 0 until 3) { if (a.z <= 13) break; a = parentOf(a); if (a in pick) { covered = true; break } }
            !covered
        }
        drawStats = "drawn=${out.size} finerStandIns=$finer coarserStandIns=$coarser holes=$holes holeWhy=$why"
        return out
    }

    /** Records when each drawn tile first appeared and which previously drawn tiles (ancestor or descendants) it replaces. */
    private fun updateFades(drawn: List<Key>, now: Long) {
        for (k in drawn) if (k !in shownAt) {
            shownAt[k] = now; noteShown(k, now)
            underOf[k] = prevOut.filter { it != k && related(it, k) && glTiles.containsKey(it) }
        }
        val keep = drawn.toHashSet()
        shownAt.keys.retainAll(keep); underOf.keys.retainAll(keep)
        shownNow.retainAll(keep); shownNow.addAll(keep)
        prevOut = drawn
    }

    private fun fadeOf(k: Key, now: Long): Float = ((now - (shownAt[k] ?: 0L)).toFloat() / FADE_MS.coerceAtLeast(1L)).coerceIn(0f, 1f)

    /** True when one tile is an ancestor of (or the same as) the other. */
    private fun related(a: Key, b: Key): Boolean {
        val hi = if (a.z >= b.z) a else b; val lo = if (a.z >= b.z) b else a; val d = hi.z - lo.z
        return (hi.x shr d) == lo.x && (hi.y shr d) == lo.y
    }

    /** Sets a clip rectangle (metres east/north of the camera target) to tile k's ground square, or disables it (null). */
    private fun setClip(loc: Int, k: Key?, fr: Frame) {
        if (k == null) { GLES30.glUniform4f(loc, 0f, 0f, 0f, 0f); return }
        GLES30.glUniform4f(loc, ((tileLon(k.x, k.z) - fr.anchorLon) * fr.mLon).toFloat(), ((tileLat(k.y + 1, k.z) - fr.anchorLat) * 111320.0).toFloat(),
            ((tileLon(k.x + 1, k.z) - fr.anchorLon) * fr.mLon).toFloat(), ((tileLat(k.y, k.z) - fr.anchorLat) * 111320.0).toFloat())
    }

    /** Records a mesh part's vertex layout (pos xyz + uv, 20-byte stride) once, so drawMesh only binds this VAO. GL thread. */
    private fun meshVao(vbo: Int): Int {
        val va = IntArray(1); GLES30.glGenVertexArrays(1, va, 0); GLES30.glBindVertexArray(va[0])
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, 0); GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, 12); GLES30.glEnableVertexAttribArray(1)
        GLES30.glBindVertexArray(0)
        return va[0]
    }

    private fun drawMesh(t: GlTile, fr: Frame) {
        GLES30.glUniform3f(uOff, ((t.centreLon - fr.anchorLon) * fr.mLon).toFloat(), ((t.centreLat - fr.anchorLat) * 111320.0).toFloat(), dz(t))
        for (p in t.parts) {
            GLES30.glBindVertexArray(p.vao)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, p.tex)
            if (p.texUv != 0) {
                GLES30.glUniform1i(uYuv, 1); GLES30.glUniformMatrix3fv(uYuvM, 1, false, p.yuvM, 0); GLES30.glUniform2fv(uYuvY, 1, p.yuvY, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, p.texUv); GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            } else GLES30.glUniform1i(uYuv, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, p.count)
        }
    }

    /** Height offset for a tile: its own ground relative to the shared datum (0 until a datum is latched). */
    private fun dz(t: GlTile): Float { val d = datum; return if (d.isNaN()) 0f else (t.ground - d).toFloat() }

    /** Latches the shared height datum from the drawn tile under the camera target (finest containing tile wins). */
    private fun latchDatum(fr: Frame, drawn: List<Key>) {
        if (!datum.isNaN() && hypot((fr.anchorLat - datumLat) * 111320.0, (fr.anchorLon - datumLon) * fr.mLon) < DATUM_RELATCH_M) return
        var best: Key? = null; var bestScore = Double.MAX_VALUE
        for (k in drawn) {
            val t = glTiles[k] ?: continue
            val size = 40075016.686 * cos(Math.toRadians(fr.anchorLat)) / (1 shl k.z)
            val score = hypot((t.centreLon - fr.anchorLon) * fr.mLon, (t.centreLat - fr.anchorLat) * 111320.0) / size - k.z * 1e-3
            if (score < bestScore) { bestScore = score; best = k }
        }
        val b = best ?: return
        val old = datum
        datum = glTiles[b]!!.ground; datumLat = fr.anchorLat; datumLon = fr.anchorLon
        FlyoverTileLog.post("height datum ${"%.1f".format(datum)} m from tile ${b.z}/${b.x}/${b.y} (was ${"%.1f".format(old)})")
    }

    /** Moves a loaded tile's mesh layers (vertices + atlas each) and splats into GL buffers once, then frees the CPU copies. */
    /** Uploads ready view tiles and their stand-ins (up to 3 levels, coarsest first) within UPLOAD_BUDGET_MS. Returns how
     *  many ready tiles had to wait for a later frame. GL thread. */
    private fun uploadVisible(fr: Frame): Int {
        val anc = LinkedHashSet<Key>()
        for (k in fr.keys) if (!glTiles.containsKey(k)) { var a = k; for (j in 0 until STANDIN_UP) { if (a.z <= 13) break; a = parentOf(a); anc.add(a); if (glTiles.containsKey(a)) break } }
        val t0 = SystemClock.elapsedRealtimeNanos(); var deferred = 0
        for (k in anc.sortedBy { it.z } + fr.keys) {
            if (glTiles.containsKey(k) || loader.ready(k) == null) continue
            if ((SystemClock.elapsedRealtimeNanos() - t0) / 1e6 >= UPLOAD_BUDGET_MS) { deferred++; continue }
            upload(k)
        }
        uploadsDeferred = deferred
        return deferred
    }

    private fun upload(k: Key): GlTile? {
        val d = loader.ready(k) ?: return null
        val tu = SystemClock.elapsedRealtimeNanos()
        val keep = loader.warmCapBytes > 0   // warm tier on: keep the decoded data in RAM after upload (no free/recycle)
        val parts = ArrayList<GlPart>()
        var bytes = 0L; var tex = 0L; var geo = 0L
        for (p in d.parts) {
            val verts = p.verts ?: continue
            verts.position(0)
            p.yuv?.let { yv ->            // hardware-decoded atlas: Y -> R8, UV -> RG8, mipmapped (all ES 3.0 filterable/renderable)
                val cw = (yv.w + 1) / 2; val ch = (yv.h + 1) / 2
                val tb = (yv.w.toLong() * yv.h + cw.toLong() * ch * 2) * 4 / 3
                bytes += p.count * 20L + tb; tex += tb; geo += p.count * 20L
                val ids = IntArray(1); GLES30.glGenBuffers(1, ids, 0)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0])
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, p.count * 20, verts, GLES30.GL_STATIC_DRAW)
                yv.y.position(0); yv.uv.position(0)
                val tx = IntArray(2); GLES30.glGenTextures(2, tx, 0)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
                for ((i, spec) in listOf(Triple(yv.w, yv.h, yv.y), Triple(cw, ch, yv.uv)).withIndex()) {
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tx[i])
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                    if (i == 0) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, spec.first, spec.second, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, spec.third)
                    else GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, spec.first, spec.second, 0, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, spec.third)
                    GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
                }
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
                // Colour (user 2026-12-02 "fix the color"): the atlases' HEVC header says FULL range, but they decode right as
                // BT.601 LIMITED (= libheif/BitmapFactory; box-measured PSNR 45.9 dB vs 28 dB brighter+flatter for full).
                // Live HW_COLOR_RANGE: 0 = 601 limited (default), 1 = 601 full, 2 = whatever the decoder reports.
                val full = when (HW_COLOR_RANGE) { 1 -> true; 2 -> yv.fullRange; else -> false }
                val (m, yy) = HwAtlasDecoder.matrix(full, if (HW_COLOR_RANGE == 2) yv.standard else 0)
                if (!keep) { p.verts = null; p.yuv = null }
                parts.add(GlPart(ids[0], tx[0], p.count, tx[1], m, yy, vao = meshVao(ids[0])))
            }
            val bmp = p.bitmap ?: continue
            bytes += p.count * 20L + bmp.width.toLong() * bmp.height * 4 * 4 / 3
            tex += bmp.width.toLong() * bmp.height * 4 * 4 / 3; geo += p.count * 20L
            val ids = IntArray(1); GLES30.glGenBuffers(1, ids, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, p.count * 20, verts, GLES30.GL_STATIC_DRAW)
            val tx = IntArray(1); GLES30.glGenTextures(1, tx, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tx[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            if (!keep) { p.verts = null; bmp.recycle(); p.bitmap = null }
            parts.add(GlPart(ids[0], tx[0], p.count, vao = meshVao(ids[0])))
        }
        var splatVbo = 0; var splatIbo = 0
        d.splats?.let { sb ->
            sb.position(0)
            val ids = IntArray(2); GLES30.glGenBuffers(2, ids, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, d.splatCount * AppleFlyoverSource.SPLAT_STRIDE, sb, GLES30.GL_STATIC_DRAW)
            val order = ByteBuffer.allocateDirect(d.splatCount * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
            for (i in 0 until d.splatCount) order.put(i)
            order.position(0)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ids[1])
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, d.splatCount * 4, order, GLES30.GL_DYNAMIC_DRAW)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
            splatVbo = ids[0]; splatIbo = ids[1]
        }
        var splatVao = 0
        if (splatVbo != 0) {
            // Splat layout (pos xyz, colour rgba8, layer u8) + its index buffer, recorded once (the IBO binding is VAO state).
            val st = AppleFlyoverSource.SPLAT_STRIDE
            val va = IntArray(1); GLES30.glGenVertexArrays(1, va, 0); GLES30.glBindVertexArray(va[0])
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, splatVbo)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, st, 0); GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(1, 4, GLES30.GL_UNSIGNED_BYTE, true, st, 12); GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribIPointer(2, 1, GLES30.GL_UNSIGNED_BYTE, st, 16); GLES30.glEnableVertexAttribArray(2)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, splatIbo)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
            splatVao = va[0]
        }
        if (!keep) d.splats = null
        loader.uploaded(k, if (keep) d else null)
        val sb = d.splatCount * (AppleFlyoverSource.SPLAT_STRIDE + 4L) + d.splatCentroids.size * 4L
        bytes += sb
        uploadsSinceLog++
        val t = GlTile(parts, splatVbo, splatIbo, if (splatVbo != 0) d.splatCount else 0, d.splatGroups, d.splatCentroids,
            d.centreLat, d.centreLon, SystemClock.uptimeMillis(), bytes, d.ground, tex, geo, sb).also { it.splatVao = splatVao }
        val ums = (SystemClock.elapsedRealtimeNanos() - tu) / 1e6; if (ums > uploadMsMax) uploadMsMax = ums
        glTiles[k] = t
        loader.mark(k, 6)
        return t
    }

    private fun freeGl(t: GlTile) {
        t.parts.forEach { if (it.vao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(it.vao), 0); GLES30.glDeleteBuffers(1, intArrayOf(it.vbo), 0); GLES30.glDeleteTextures(1, intArrayOf(it.tex), 0)
            if (it.texUv != 0) GLES30.glDeleteTextures(1, intArrayOf(it.texUv), 0) }
        if (t.splatVao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(t.splatVao), 0)
        if (t.splatVbo != 0) GLES30.glDeleteBuffers(2, intArrayOf(t.splatVbo, t.splatIbo), 0)
    }

    /** Keeps GPU bytes under GPU_BUDGET_MB, oldest-used first; the view, its drawn stand-ins and their ancestors are never evicted. */
    private fun evict(protect: Set<Key>, fr: Frame, soft: Set<Key> = emptySet()) {
        var total = glTiles.values.sumOf { it.bytes }
        if (total > gpuCapBytes) {
            // Farthest from the camera target first (least likely to be needed again soon), then least recently used.
            fun dist(t: GlTile) = hypot((t.centreLon - fr.anchorLon) * fr.mLon, (t.centreLat - fr.anchorLat) * 111320.0)
            // `soft` (pre-render, PRE_DISPLACE) goes last: non-pre-render tiles are dropped first.
            for ((k, t) in glTiles.entries.filter { it.key !in protect }.sortedWith(compareBy<Map.Entry<Key, GlTile>> { it.key in soft }.thenByDescending { dist(it.value) }.thenBy { it.value.lastUsed })) {
                if (total <= gpuCapBytes) break
                freeGl(t); glTiles.remove(k); loader.forget(k); total -= t.bytes; evicted++
            }
        }
        gpuBytes = total
        texMB = glTiles.values.sumOf { it.texBytes } / 1_000_000; geoMB = glTiles.values.sumOf { it.geoBytes } / 1_000_000
        splatMB = glTiles.values.sumOf { it.splatBytes } / 1_000_000
    }

    // PERFORMANCE HINT (user 2026-12-02; Android ADPF PerformanceHintManager, API 31+): the GL thread reports each
    // frame's CPU work against a PERF_TARGET_MS target so the system can pick the lowest CPU clock that still meets it.
    // PERF_HINT = 0 closes the session (live).
    private var hintSession: Any? = null; private var hintTarget = 0L; @Volatile private var perfHintState = "off"
    private fun perfHint(workNs: Long) {
        if (Build.VERSION.SDK_INT < 31) { perfHintState = "api<31"; return }
        if (PERF_HINT != 1) { closeHint(); return }
        val target = (PERF_TARGET_MS * 1_000_000).toLong()
        var s = hintSession as? android.os.PerformanceHintManager.Session
        if (s == null) {
            if (perfHintState == "unsupported") return
            s = runCatching { context.getSystemService(android.os.PerformanceHintManager::class.java)?.createHintSession(intArrayOf(android.os.Process.myTid()), target) }.getOrNull()
            if (s == null) { perfHintState = "unsupported"; return }
            hintSession = s; hintTarget = target; perfHintState = "on"
        }
        if (target != hintTarget) { runCatching { s.updateTargetWorkDuration(target) }; hintTarget = target }
        if (workNs > 0) runCatching { s.reportActualWorkDuration(workNs) }
    }
    private fun closeHint() {
        if (Build.VERSION.SDK_INT >= 31) (hintSession as? android.os.PerformanceHintManager.Session)?.let { runCatching { it.close() } }
        hintSession = null; if (perfHintState == "on") perfHintState = "off"
    }

    private fun glRelease() {
        closeHint()
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        glTiles.forEach { (k, t) -> freeGl(t); loader.forget(k) }
        glTiles.clear()
        if (program != 0) { GLES30.glDeleteProgram(program); program = 0 }
        if (splatProgram != 0) { GLES30.glDeleteProgram(splatProgram); splatProgram = 0 }
        if (resolveProgram != 0) { GLES30.glDeleteProgram(resolveProgram); resolveProgram = 0 }
        if (gpuTimer) { GLES30.glDeleteQueries(12, gpuQ, 0); gpuTimer = false }
        freeTargets()
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(eglDisplay, eglSurface); EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglTerminate(eglDisplay)
        eglSurface = EGL14.EGL_NO_SURFACE; eglContext = EGL14.EGL_NO_CONTEXT; eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    /**
     * Loads tiles from Apple via AppleFlyoverSource on 6 background threads (raw bodies disk-cached). States per tile:
     * LOADING -> TileData (ready) | EMPTY (Apple has no tile here). Failures are forgotten so a later camera move retries.
     */
    private class TileLoader(context: Context, private val onReady: () -> Unit) {
        /** Pending loads ordered by (tier, rank, newest); re-sorted whenever the camera's plan changes. */
        private class Job(val k: Key, val seq: Long)
        @Volatile private var tiers: Map<Key, Int> = emptyMap()
        @Volatile private var ranks: Map<Key, Int> = emptyMap()
        private var seq = 0L
        private val queue = PriorityBlockingQueue<Job>(64) { a, b ->
            val ta = tiers[a.k] ?: 3; val tb = tiers[b.k] ?: 3
            if (ta != tb) ta - tb else {
                val ra = ranks[a.k] ?: Int.MAX_VALUE; val rb = ranks[b.k] ?: Int.MAX_VALUE
                if (ra != rb) ra.compareTo(rb) else b.seq.compareTo(a.seq)
            }
        }
        @Volatile private var closed = false
        /** Threads allowed to take jobs (thermal throttle); the rest park until it rises again. */
        @Volatile private var allowed = LOADER_THREADS
        private val gateLock = java.util.concurrent.locks.ReentrantLock(); private val gateCond = gateLock.newCondition()
        fun setAllowed(n: Int) { if (n == allowed) return; gateLock.lock(); try { allowed = n; gateCond.signalAll() } finally { gateLock.unlock() } }
        fun allowedThreads() = "${minOf(allowed, workers.size)}/${workers.size}"
        private val workers = List(LOADER_THREADS) { i ->
            thread(name = "flyover-load-$i", isDaemon = true) {
                // Decode workers below the GL/UI threads (test-app build-2 port; live switch LOADER_BG_PRIORITY, 0 = normal).
                if (FlyoverRules.int("LOADER_BG_PRIORITY", 1) == 1) android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                try {
                    while (!closed) {
                        if (i >= allowed) {
                            gateLock.lock()
                            try { while (i >= allowed && !closed) gateCond.await(1, java.util.concurrent.TimeUnit.SECONDS) } finally { gateLock.unlock() }
                            continue
                        }
                        val k = queue.take().k
                        if (k !in tiers) { state.remove(k, LOADING); continue }   // camera left it while it waited
                        load(k)
                    }
                } catch (_: InterruptedException) {}
            }
        }
        private val state = ConcurrentHashMap<Key, Any>()
        private val source = AppleFlyoverSource(context.cacheDir) { FlyoverTileLog.post(it) }
        /** New camera plan: tier/rank per wanted key (view, stand-ins, pre-render). Tiles outside it still load fully
         *  (tier 3, into the disk cache) but don't keep bitmaps in memory. Queued jobs are re-sorted to the new plan. */
        /** New camera plan: tier/rank per wanted key (view, stand-ins, pre-render). Queued jobs outside it are CANCELLED
         *  (from prJQ ff99842; phone 20:41-20:42 on smooth3: queue 46 -> 5786 in 70 s and half the finished loads had
         *  already left the view); they can be requested again later. Kept jobs are re-sorted. Returns cancelled count.
         *  Jobs already running finish into the disk cache. */
        @Synchronized fun plan(t: Map<Key, Int>, r: Map<Key, Int>): Int {
            tiers = t; ranks = r
            val pending = ArrayList<Job>(); queue.drainTo(pending)
            var dropped = 0
            for (job in pending) { if (job.k in t) queue.offer(job) else { state.remove(job.k, LOADING); dropped++ } }
            return dropped
        }
        fun queued() = queue.size

        private val requestedAt = ConcurrentHashMap<Key, Long>()
        @Synchronized fun request(k: Key) { if (state.putIfAbsent(k, LOADING) == null) { requestedAt[k] = SystemClock.uptimeMillis(); mark(k, 1); queue.offer(Job(k, seq++)) } }
        /** Timeline per tile (uptime ms / durations ms): 0 wanted (first), 1 queued, 2 started, 3 fetchMs, 4 meshMs, 5 ready,
         *  6 uploaded, 8 decWaitMs, 9 decOpenMs, 10 atlas total ms. Consumed by noteShown when the tile is first drawn. */
        val tl = ConcurrentHashMap<Key, LongArray>()
        fun mark(k: Key, i: Int, v: Long = SystemClock.uptimeMillis()) { tl.getOrPut(k) { LongArray(11) }[i] = v }
        /** First time wanted, or wanted again after leaving the view (not in the previous plan): restart the clock. Before
         *  2026-12-02 a tile seen, left and seen again counted the time away as waiting (19:46 'slow tiles' 8-15 s whose
         *  stages added up to ~5 s). */
        fun markWanted(k: Key, t: Long, continuing: Boolean) { val a = tl.getOrPut(k) { LongArray(11) }; if (a[0] == 0L || !continuing) a[0] = t }
        /** Load phase for the gap report: 1 downloading + mesh, 2 decoding atlases. */
        private val phase = ConcurrentHashMap<Key, Int>()
        private val evictedAt = ConcurrentHashMap<Key, Long>()
        /** Why a view tile has nothing to draw (frame summary holeWhy). */
        fun stage(k: Key): String = when (val s = state[k]) {
            null -> if (evictedAt.containsKey(k)) "evicted" else "notRequested"
            LOADING -> when (phase[k]) { 1 -> "downloading"; 2 -> "decoding"; else -> "queued" }
            UPLOADED -> "uploadedNotDrawn"
            EMPTY -> "empty"
            else -> if (s is TileData) "readyNotOnGpu" else "other"
        }
        fun prune(now: Long) {
            tl.entries.removeIf { now - maxOf(it.value[0], it.value[1]) > 60_000 }
            evictedAt.entries.removeIf { now - it.value > 30_000 }
        }
        /** Warm-tier cap in bytes, set from the phone's free RAM (FlyoverTileOverlay.memCaps). */
        @Volatile var warmCapBytes = 0L
        /** Drops the warm tier (and, when the app is hidden, every decoded tile not on the GPU). Returns how many. */
        @Synchronized fun trim(full: Boolean): Int {
            var n = warm.size; warm.clear(); warmBytes = 0
            if (full) for ((k, v) in state) if (v is TileData && state.remove(k, v)) n++
            return n
        }
        fun stats() = source.statsLine()
        fun hasMesh(k: Key) = source.hasMesh(k.z, k.x, k.y)
        /** Idle preload: download + unpack into the disk caches only (no RAM tile, no atlas decode). True if it ran. */
        fun diskOnly(k: Key, stillWanted: () -> Boolean): Boolean {
            if (state.containsKey(k)) return false
            return try { source.loadTile(k.z, k.x, k.y, stillWanted); true } catch (_: Throwable) { false }
        }
        fun isReady(k: Key) = state[k] is TileData || state[k] == UPLOADED
        fun isEmpty(k: Key) = state[k] == EMPTY
        fun ready(k: Key) = state[k] as? TileData
        /**
         * Warm tier (user 2026-12-02 "Ye"): a decoded tile stays in normal RAM after its GPU upload, LRU-capped at
         * WARM_BUDGET_MB. When the GPU budget evicts it, forget() puts it straight back to "ready", so showing it again is
         * a GPU upload only - no disk read, no decode. Called on the GL thread (upload / evict / release).
         */
        private val warm = LinkedHashMap<Key, Pair<TileData, Long>>(64, 0.75f, true)
        private var warmBytes = 0L; private var warmRestores = 0
        @Synchronized fun uploaded(k: Key, keep: TileData? = null) {
            state[k] = UPLOADED
            if (keep == null) return
            warm.remove(k)?.let { warmBytes -= it.second }
            val b = ramBytes(keep); warm[k] = keep to b; warmBytes += b
            val cap = warmCapBytes
            val it = warm.entries.iterator()
            while (warmBytes > cap && it.hasNext()) {
                val e = it.next(); if (e.key == k) continue
                it.remove(); warmBytes -= e.value.second
                // Its GPU copy (if any) is independent; free the bitmaps now unless it is waiting to be uploaded again.
                if (state[e.key] !== e.value.first) e.value.first.parts.forEach { p -> p.bitmap?.recycle(); p.bitmap = null }
            }
        }
        @Synchronized fun forget(k: Key) {
            val w = warm[k]
            if (w != null) { state[k] = w.first; warmRestores++ } else state.remove(k)
            evictedAt[k] = SystemClock.uptimeMillis()
        }
        @Synchronized fun warmStats() = "warmMB=${warmBytes / 1_000_000} warmTiles=${warm.size} warmRestores=$warmRestores"
        private fun ramBytes(d: TileData) = d.parts.sumOf { p -> p.count * 20L + (p.bitmap?.allocationByteCount?.toLong() ?: 0L) +
            (p.yuv?.let { it.y.capacity().toLong() + it.uv.capacity() } ?: 0L) } + (d.splats?.capacity()?.toLong() ?: 0L) + d.splatCentroids.size * 4L
        fun shutdown() { closed = true; workers.forEach { it.interrupt() }; source.shutdown() }

        @Volatile private var loggedDecoders = false
        private fun load(k: Key) {
            val t0 = SystemClock.uptimeMillis()
            val queueMs = t0 - (requestedAt.remove(k) ?: t0)
            mark(k, 2, t0); phase[k] = 1
            try {
                val t = source.loadTile(k.z, k.x, k.y) { k in tiers }
                if (t == null) { state[k] = EMPTY; FlyoverTileLog.post("tile ${k.z}/${k.x}/${k.y} empty (no layer has data)"); return }
                if (k !in tiers) {            // camera moved on: the raw layers are now on disk; don't hold decoded bitmaps
                    state.remove(k)
                    FlyoverTileLog.post("tile ${k.z}/${k.x}/${k.y} cached (no longer in view) ${SystemClock.uptimeMillis() - t0}ms")
                    return
                }
                val parts = ArrayList<Part>()
                phase[k] = 2
                val th = SystemClock.uptimeMillis(); var atlas = ""; var decWait = 0.0; var decOpen = 0.0
                for (p in t.parts) {
                    val fb = ByteBuffer.allocateDirect(p.count * 20).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    fb.put(p.verts); fb.position(0)
                    // Hardware HEVC first (HwAtlasDecoder = our CMPhoto); BitmapFactory (software HEVC) only if that fails.
                    // Live HW_DECODE (user 2026-12-02): 0 = software BitmapFactory on all loader threads in parallel (default),
                    // 1 = hardware MediaCodec (HwAtlasDecoder, one at a time) with software as fallback.
                    // Surface mode wins; the async adaptive alternative is selected when HW_SURFACE is off.
                    // A recent native crash blocks both ImageReader routes; the per-size buffer pool remains available.
                    val hw = if (HW_DECODE == 1) HwAtlasDecoder.decode(p.heic, HW_DECODERS, HW_COPY_MODE, HW_POOL_MAX,
                        surface = HW_SURFACE == 1 && !CrashTrace.surfaceBlocked, surfaceMax = HW_SURFACE_MAX,
                        adaptive = HW_ADAPTIVE == 1 && !CrashTrace.surfaceBlocked, adaptMax = HW_ADAPT_MAX) else null
                    if (!loggedDecoders && HwAtlasDecoder.decoders.isNotEmpty()) { loggedDecoders = true; FlyoverTileLog.post("hevc decoders: ${HwAtlasDecoder.decoders} maxInstances=${HwAtlasDecoder.maxInstances} using=$HW_DECODERS copyMode=$HW_COPY_MODE layout=[${HwAtlasDecoder.layout}]") }
                    if (hw != null) {
                        parts.add(Part(fb, p.count, null, hw)); decWait += hw.waitMs; decOpen += hw.openMs
                        atlas += "${hw.w}x${hw.h}:hw${if (hw.codec.endsWith("/adaptive")) "A" else ""}:${"%.1f".format(hw.ms)}ms:${if (hw.fullRange) "full" else "ltd"}:std${hw.standard}:as${HW_COLOR_RANGE}:wait${hw.waitMs.toInt()}:open${hw.openMs.toInt()}:copy${"%.1f".format(hw.copyMs)} "
                    } else {
                        val bmp = BitmapFactory.decodeByteArray(p.heic, 0, p.heic.size) ?: error("HEIC atlas decode failed (${p.heic.size} B)")
                        parts.add(Part(fb, p.count, bmp)); atlas += "${bmp.width}x${bmp.height}:" + (if (HW_DECODE == 1) "sw(${HwAtlasDecoder.lastFailure}) " else "sw ")
                    }
                }
                val heicMs = SystemClock.uptimeMillis() - th
                val splats = if (t.splatVerts > 0) ByteBuffer.allocateDirect(t.splats.size).order(ByteOrder.nativeOrder()).also { it.put(t.splats); it.position(0) } else null
                // Splat triangle centroids for the per-frame back-to-front sort (positions = first 12 bytes of each corner).
                val src = ByteBuffer.wrap(t.splats).order(ByteOrder.LITTLE_ENDIAN); val st = AppleFlyoverSource.SPLAT_STRIDE
                val cen = FloatArray(t.splatVerts / 3 * 3)
                for (tri in 0 until t.splatVerts / 3) for (a in 0 until 3) {
                    var sum = 0f; for (v in 0 until 3) sum += src.getFloat((3 * tri + v) * st + 4 * a)
                    cen[3 * tri + a] = sum / 3f
                }
                state[k] = TileData(t.centreLat, t.centreLon, parts, splats, t.splatVerts, t.splatGroups, cen, t.ground)
                tl.getOrPut(k) { LongArray(11) }.let { it[3] = t.fetchMs; it[4] = t.decodeMs; it[5] = SystemClock.uptimeMillis()
                    it[8] = decWait.toLong(); it[9] = decOpen.toLong(); it[10] = heicMs }
                FlyoverTileLog.post("tile ${k.z}/${k.x}/${k.y} ok tier=${tiers[k]} heights=${t.heights.size} layers=${t.layers} parts=${parts.size} " +
                    "verts=${t.parts.sumOf { it.count }} splatTris=${t.splatVerts / 3} ground=${"%.1f".format(t.ground)} ${SystemClock.uptimeMillis() - t0}ms " +
                    "queueMs=$queueMs fetchMs=${t.fetchMs} decodeMs=${t.decodeMs} heicMs=$heicMs decWaitMs=${decWait.toLong()} decOpenMs=${decOpen.toLong()} atlas=[${atlas.trim()}] gaps=${t.gaps} fetch=[${t.fetchInfo}]")
                onReady()
            } catch (e: AppleFlyoverSource.NoLongerWanted) {
                state.remove(k)
                FlyoverTileLog.post("tile ${k.z}/${k.x}/${k.y} downloaded, decode skipped (left the view) queueMs=$queueMs fetchMs=${e.fetchMs} fetch=[${e.fetchInfo}]")
            } catch (e: Throwable) {
                state.remove(k)
                FlyoverTileLog.post("tile ${k.z}/${k.x}/${k.y} FAILED ${e.javaClass.simpleName}: ${e.message}")
            } finally { phase.remove(k) }
        }

        companion object {
            val LOADING = Any(); val EMPTY = Any(); val UPLOADED = Any()
        }
    }

    companion object {
        // LIVE SETTINGS (user 2026-12-02): each reads tune.<NAME> from the box rules file
        // (FlyoverRules, fetched once per app open), else the built-in default shown. LOADER_THREADS is read once per start.
        val MAX_TILES get() = FlyoverRules.int("MAX_TILES", 64).coerceIn(4, 400)          // tiles selected per frame (stand-ins come on top)
        val GPU_BUDGET_MB get() = FlyoverRules.long("GPU_BUDGET_MB", 400L).coerceIn(64L, 6000L)    // GPU bytes for meshes+atlases+splats; view + stand-ins are never evicted
        val RING_SCALE get() = FlyoverRules.dbl("RING_SCALE", 1.6).coerceIn(1.0, 4.0)        // pre-render ring: same LOD over a field of view this many times wider
        val AHEAD_S get() = FlyoverRules.dbl("AHEAD_S", 0.8).coerceIn(0.0, 5.0)           // pre-render ahead: where the camera will be in this many seconds of panning
        val PREFETCH_MAX get() = FlyoverRules.int("PREFETCH_MAX", 48).coerceIn(0, 400)       // pre-render tiles per camera change (on top of the view)
        val UPLOADS_PER_FRAME get() = FlyoverRules.int("UPLOADS_PER_FRAME", 2).coerceIn(0, 32)   // pre-render GPU uploads per frame (visible tiles upload unbudgeted)
        val LOADER_THREADS get() = FlyoverRules.int("LOADER_THREADS", 6).coerceIn(1, 16)
        val STANDIN_UP get() = FlyoverRules.int("STANDIN_UP", 1).coerceIn(0, 6)          // coarser stand-ins at most this many levels up (user: "slightly coarser only"; iOS 3)
        val MAX_Z get() = FlyoverRules.int("MAX_Z", 20).coerceIn(13, 20)              // deepest level Apple serves style 98 at (z21 empty, probed 2026-12-01)
        val REFINE_PX get() = FlyoverRules.dbl("REFINE_PX", 1000.0).coerceIn(100.0, 8000.0)      // split a tile while its ground diagonal spans more than this on screen
        val ROOF_M get() = FlyoverRules.dbl("ROOF_M", 450.0)          // culling box height (tallest NYC roofs)
        val H_SPREAD_PX get() = FlyoverRules.dbl("H_SPREAD_PX", 900.0)     // ground-point spread for the camera fit (repro: less = rounding error)
        val DATUM_RELATCH_M get() = FlyoverRules.dbl("DATUM_RELATCH_M", 5000.0) // re-pick the shared height datum after the target moves this far
        val FADE_MS get() = FlyoverRules.long("FADE_MS", 250L).coerceAtLeast(0L)          // a newly shown tile fades in over this long on top of the level it replaces
        val UPLOAD_BUDGET_MS get() = FlyoverRules.dbl("UPLOAD_BUDGET_MS", 4.0).coerceAtLeast(0.5)  // all GPU uploads per GL frame stop after this long (rest next frame)
        val SORT_BUDGET_MS get() = FlyoverRules.dbl("SORT_BUDGET_MS", 3.0).coerceAtLeast(0.0)    // splat re-sorting per GL frame stops after this long (rest on later frames)
        val SORT_REL get() = FlyoverRules.dbl("SORT_REL", 0.02).coerceAtLeast(0.0)         // re-sort a tile when the camera moved this fraction of its distance to the tile
        val WARM_BUDGET_MB get() = FlyoverRules.long("WARM_BUDGET_MB", 256L).coerceIn(0L, 4000L) // decoded tiles kept in RAM after upload (0 = off)
        val HW_DECODE get() = FlyoverRules.int("HW_DECODE", 0)          // 0 = software atlas decode in parallel, 1 = hardware MediaCodec
        val HW_COLOR_RANGE get() = FlyoverRules.int("HW_COLOR_RANGE", 0) // hardware path colour: 0 = 601 limited, 1 = full, 2 = decoder's
        val HW_DECODERS get() = FlyoverRules.int("HW_DECODERS", 3).coerceIn(1, 8)   // hardware decoders used in parallel
        val WARM_AVAIL_PCT get() = FlyoverRules.long("WARM_AVAIL_PCT", 4L).coerceIn(0L, 50L)  // warm tier <= this % of free RAM
        val GPU_TOTAL_PCT get() = FlyoverRules.long("GPU_TOTAL_PCT", 4L).coerceIn(1L, 50L)   // GPU budget <= this % of total RAM
        val HW_POOL_MAX get() = FlyoverRules.int("HW_POOL_MAX", 6).coerceIn(1, 16)            // hardware decoders kept alive, each set up for one atlas size
        val STANDIN_LOAD get() = FlyoverRules.int("STANDIN_LOAD", 1)                          // 1 = load every view tile's ancestors up to STANDIN_UP (after the view)
        val HW_SURFACE get() = FlyoverRules.int("HW_SURFACE", 1)                              // 1 = one decoder set-up for any atlas size (Surface, adaptive playback)
        val HW_SURFACE_MAX get() = FlyoverRules.int("HW_SURFACE_MAX", 2048).coerceIn(512, 4096)  // largest atlas side the surface decoders are set up for
        val PRE_DISPLACE get() = FlyoverRules.int("PRE_DISPLACE", 1)                          // 1 = ready pre-render tiles replace far GPU tiles instead of waiting in RAM
        /** Flyover switched off (Satellite+3D gate closed, not app close): delete the disk caches on a background thread
         *  after the closing overlay's loader stops writing. Live switch CLEAR_ON_FLYOVER_OFF (1 = on). */
        fun clearDiskCache(ctx: Context) {
            if (FlyoverRules.int("CLEAR_ON_FLYOVER_OFF", 1) != 1) return
            kotlin.concurrent.thread(name = "flyover-clear", isDaemon = true) {
                Thread.sleep(1500)
                FlyoverTileLog.post(com.iosmaps.rea.flyover.AppleFlyoverSource.clearDisk(ctx.cacheDir))
            }
        }
        val IDLE_PRELOAD get() = FlyoverRules.int("IDLE_PRELOAD", 1)                          // 1 = use still time to fill the disk caches further out
        val IDLE_POLL_MS get() = FlyoverRules.long("IDLE_POLL_MS", 250L).coerceIn(50L, 5_000L)   // idle thread re-check interval while the loader is busy
        val IDLE_RING_SCALE get() = FlyoverRules.dbl("IDLE_RING_SCALE", 3.0).coerceIn(1.0, 8.0) // idle ring: this many times wider than the view
        val IDLE_MAX get() = FlyoverRules.int("IDLE_MAX", 96).coerceIn(0, 600)                // tiles per idle round
        val ZOOMIN_TILES get() = FlyoverRules.int("ZOOMIN_TILES", 6).coerceIn(0, 32)          // pre-render the next finer level under this many centre tiles (x4)
        val HW_COPY_MODE get() = FlyoverRules.int("HW_COPY_MODE", 1).coerceIn(0, 1)          // decoder output copy: 0 per-byte (old), 1 bulk rows
        val HW_ADAPTIVE get() = FlyoverRules.int("HW_ADAPTIVE", 1)                           // 1 = async ImageReader alternative when HW_SURFACE is off; 0 = per-size pool when HW_SURFACE is off
        val HW_ADAPT_MAX get() = FlyoverRules.int("HW_ADAPT_MAX", 2048).coerceIn(512, 8192)  // KEY_MAX_WIDTH/HEIGHT for the adaptive decoder (bigger atlases use the pool)
        val MOVE_SKIP get() = FlyoverRules.int("MOVE_SKIP", 1)                               // 1 = skip fine tiles that have a stand-in while moving fast
        val MOVE_FAST_REL get() = FlyoverRules.dbl("MOVE_FAST_REL", 1.0).coerceIn(0.05, 20.0) // "fast" = more than this many camera distances per second
        val MOVE_SETTLE_MS get() = FlyoverRules.long("MOVE_SETTLE_MS", 300L).coerceIn(50L, 5000L) // re-plan this long after the last fast camera
        val CENTRE_FIRST get() = FlyoverRules.int("CENTRE_FIRST", 1)                         // 1 = view tiles nearest the screen centre load first
        val THERMAL_GATE get() = FlyoverRules.int("THERMAL_GATE", 1)                         // 1 = heat-aware throttling on
        val THERMAL_HI get() = FlyoverRules.dbl("THERMAL_HI", 0.85)                          // headroom that turns throttling on
        val THERMAL_LO get() = FlyoverRules.dbl("THERMAL_LO", 0.70)                          // headroom that turns it off again
        val HOT_THREADS get() = FlyoverRules.int("HOT_THREADS", 2).coerceIn(1, 16)           // loader threads while hot
        val HOT_PREFETCH get() = FlyoverRules.int("HOT_PREFETCH", 8).coerceIn(0, 400)        // pre-render tiles while hot
        val PERF_HINT get() = FlyoverRules.int("PERF_HINT", 1)                               // 1 = PerformanceHint session for the GL thread
        val PERF_TARGET_MS get() = FlyoverRules.dbl("PERF_TARGET_MS", 16.0).coerceIn(4.0, 100.0) // GL frame CPU work target
        const val GL_TIME_ELAPSED_EXT = 0x88BF   // EXT_disjoint_timer_query
        const val GL_GPU_DISJOINT_EXT = 0x8FBB
        const val BASE_HIDE_AFTER_MS = 500L // screen must stay fully covered this long before Google's base map is hidden
    }
}

/** Box-readable diagnostics for the tile overlay: one daemon worker, 256-line drop-oldest queue, 3 s timeouts. */
private object FlyoverTileLog {
    private val queue = ArrayBlockingQueue<String>(256)
    private val worker = thread(name = "FlyoverTileLog", isDaemon = true) {
        while (true) {
            val line = queue.take()
            runCatching {
                (URL("${BuildConfig.DIAG_HOST}/imelog/iosmaps-flyover-tiles").openConnection() as HttpURLConnection).run {
                    requestMethod = "POST"; doOutput = true; connectTimeout = 3000; readTimeout = 3000
                    setRequestProperty("X-Device", Build.MODEL)
                    outputStream.use { it.write(line.toByteArray(Charsets.UTF_8)) }
                    responseCode; disconnect()
                }
            }
        }
    }

    fun post(line: String) {
        worker.isAlive
        if (!queue.offer(line)) { queue.poll(); queue.offer(line) }
    }
}
