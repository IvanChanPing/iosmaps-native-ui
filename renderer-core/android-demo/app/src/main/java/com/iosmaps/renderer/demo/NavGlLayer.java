package com.iosmaps.renderer.demo;

import android.graphics.Bitmap;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.GLUtils;

import com.iosmaps.rea.flyover.FlyoverRules;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Purpose: composite separately owned navigation and browse channels in the map frame before glass.
 * Invocation: NativeGpuRenderer.onDrawFrame after drawMapFrame, with the SAME Scene/native camera/viewport.
 * Contract: UI publishes independent immutable DrawLists via volatile swaps. All projection, GL names,
 * uploads, retirement and draw calls belong to GL. No View/session/rule reads on that thread.
 * Uses GLES20 drawing/shaders; the host already requires GLES3, so GLES30 VAO isolation avoids
 * corrupting native attribute pointers. Restores every touched GL state, even on failure.
 * Visual: pixel-width strokes, upright billboards and browse ground discs with explicit anchors;
 * nav course/ground-badge policies are retained. Browse geometry uses z=0; optional occluded artwork
 * opts markers, including ground discs, into the existing building/tree depth test.
 * Verification: shared projection JVM tests, source invariants and API37 javac. Device/GPU
 * rendering and Canvas-vs-GL edge filtering have not been exercised by those tests.
 */
final class NavGlLayer {
    interface Item { }

    /** Purpose: immutable witness for one completed map draw; all overlay projection uses this matrix.
     * Invocation: GL after drawMapFrame/copyCamera, before nav, browse and glass composition.
     * Contract: native flat-pixel camera, physical GL viewport and the same captured Scene; no View reads.
     * Visual: plane-anchored billboards and true perspective ground discs; surface-height policy is deferred.
     * Verification: matrix parity and source-order checks; a draw ID is not a presentation acknowledgment. */
    static final class Frame {
        final NativeGpuRenderer.Scene scene;
        final long id, surface;
        final int width, height, matrixHash;
        private final float[] camera;
        Frame(NativeGpuRenderer.Scene scene, long id, long surface, int width, int height, float[] camera) {
            this.scene = scene; this.id = id; this.surface = surface; this.width = width; this.height = height;
            this.camera = camera.clone(); matrixHash = java.util.Arrays.hashCode(this.camera);
        }
    }

    /** Purpose: retain the exact projected primitives used to draw browse overlays, without retaining bitmaps.
     * Invocation: GL constructs; UI reads after volatile publication or a requested-frame callback.
     * Contract: stable handle IDs, line segments or four clockwise quad corners, copied at construction.
     * Alpha-zero clickable items retain geometry. No mutable-camera projection is allowed while picking.
     * Verification: rotated-quad/segment arithmetic and stale-handle review; real taps require device acceptance. */
    static final class Hit {
        final long id;
        final boolean marker;
        private final float[] points;
        private final float halfWidth;
        Hit(long id, boolean marker, float[] points, float halfWidth) {
            this.id = id; this.marker = marker; this.points = points.clone(); this.halfWidth = halfWidth;
        }
        boolean contains(float x, float y, float slop) {
            if (marker) {
                boolean positive = false, negative = false;
                for (int i = 0; i < 4; i++) {
                    int a = i * 2, b = ((i + 1) & 3) * 2;
                    double cross = (points[b] - points[a]) * (y - points[a + 1])
                            - (points[b + 1] - points[a + 1]) * (x - points[a]);
                    positive |= cross > 0; negative |= cross < 0;
                }
                return !(positive && negative);
            }
            double tolerance = halfWidth + slop;
            for (int i = 0; i < points.length; i += 4) {
                double ax = points[i], ay = points[i + 1], dx = points[i + 2] - ax, dy = points[i + 3] - ay;
                double length = dx * dx + dy * dy;
                double t = length == 0 ? 0 : Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy) / length));
                if (Math.hypot(ax + t * dx - x, ay + t * dy - y) <= tolerance) return true;
            }
            return false;
        }
    }

    static final class HitFrame {
        final Frame frame;
        final long generation;
        final boolean tappable;
        final List<Hit> hits;
        HitFrame(Frame frame, DrawList browse, List<Hit> hits) {
            this.frame = frame; generation = browse.generation; tappable = browse.enabled && browse.tappable;
            this.hits = Collections.unmodifiableList(new ArrayList<>(hits));
        }
    }

    // One retained frame and one pending tap bound memory; context loss invalidates screen geometry.
    private volatile HitFrame hitFrame;
    HitFrame hitSnapshot() { return hitFrame; }
    void publishHits(HitFrame value) { hitFrame = value; }

    /** Purpose: route bounded map-frame evidence through the host app's existing DiagLog uploader.
     * Invocation: NativeMapHost.setMarkerDiagnostics; app DiagLog.init installs its existing post function.
     * Contract: sampled on GL; a registered renderer sink owns SDK export on the caller thread.
     * Without that sink, retain the latest-only main-looper bridge. No network work in a frame or second collector.
     * Verification: source wiring; actual collector receipt is part of the diagnostic-device run. */
    private static volatile java.util.function.Consumer<String> diagnostics;
    static void setDiagnostics(java.util.function.Consumer<String> value) { diagnostics = value; }
    private static final android.os.Handler DIAG_MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final java.util.concurrent.atomic.AtomicReference<String> diagnosticLine =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicBoolean diagnosticPosted =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final Runnable DRAIN_DIAGNOSTIC = new Runnable() {
        @Override public void run() {
            try {
                String line = diagnosticLine.getAndSet(null);
                java.util.function.Consumer<String> sink = diagnostics;
                if (line != null && sink != null) sink.accept(line);
            } finally {
                diagnosticPosted.set(false);
                if (diagnosticLine.get() != null) scheduleDiagnostic();
            }
        }
    };
    private static void scheduleDiagnostic() {
        if (diagnosticPosted.compareAndSet(false, true)) DIAG_MAIN.post(DRAIN_DIAGNOSTIC);
    }
    static void trace(String line) {
        DiagLog.log(line);
        if (DiagLog.hasDiagnostics() || diagnostics == null) return; // the app exporter already received this record
        diagnosticLine.set(line); // latest-only: a stalled UI cannot accumulate frame-summary callbacks
        scheduleDiagnostic();
    }

    /** UI-owned input becomes immutable here, including each lat/lng pair. */
    static final class Polyline {
        private final double[] ll;
        Polyline(List<double[]> points) {
            ll = new double[Math.multiplyExact(points.size(), 2)];
            for (int i = 0; i < points.size(); i++) {
                double[] p = points.get(i); ll[2 * i] = p[0]; ll[2 * i + 1] = p[1];
            }
        }
        Polyline(double[] points) { ll = points.clone(); }
        int size() { return ll.length / 2; }
    }

    /** [from,to) range; widths are full pixel widths, casingWidth includes the fill.
     * Overlay may use separate ordered casing/fill commands to preserve alternate layering. */
    static final class Line implements Item {
        final Polyline points;
        final int from, to, color, casingColor;
        final float width, casingWidth;
        /** routeHiddenColor: colour drawn only where a 3D building is in front of this line (0 = no depth handling). */
        final int occludedColor;
        final long id;
        final boolean clickable;
        Line(Polyline points, int from, int to, int color, float width, int casingColor, float casingWidth) {
            this(points, from, to, color, width, casingColor, casingWidth, 0);
        }
        Line(Polyline points, int from, int to, int color, float width, int casingColor, float casingWidth, int occludedColor) {
            this(points, from, to, color, width, casingColor, casingWidth, occludedColor, 0, false);
        }
        Line(Polyline points, int from, int to, int color, float width, int casingColor, float casingWidth,
             int occludedColor, long id, boolean clickable) {
            this.points = points; this.from = Math.max(0, from); this.to = Math.min(points.size(), to);
            this.color = color; this.width = width; this.casingColor = casingColor; this.casingWidth = casingWidth;
            this.occludedColor = occludedColor; this.id = id; this.clickable = clickable;
        }
    }

    /** Immutable software bitmap, normalized anchor, screen pixel offsets. NaN course = upright.
     * The owner never recycles published artwork; retaining CPU pixels permits context recovery. */
    static final class Marker implements Item {
        final Bitmap image;
        final double lat, lng, course;
        final float anchorX, anchorY, offsetX, offsetY;
        final float opacity, screenRotation;
        final long id;
        final boolean clickable;
        /** groundBadge: lies flat on the map (iOS nav puck), so camera pitch foreshortens it; false = upright billboard. */
        final boolean ground;
        /** Browse-only true ground quad; independent of the legacy navigation ground-badge policy. */
        final boolean groundDisc;
        Marker(Bitmap image, double lat, double lng, float ax, float ay, float ox, float oy, double course) {
            this(image, lat, lng, ax, ay, ox, oy, course, false);
        }
        Marker(Bitmap image, double lat, double lng, float ax, float ay, float ox, float oy, double course, boolean ground) {
            this(image, lat, lng, ax, ay, ox, oy, course, ground, null);
        }
        /** occluded: artwork drawn instead of image where a building/tree is in front (iOS occluded puck styles, user
         * 2026-12-07 "nav puck colour behind buildings"); null = always draw image. Same 3-pass test as the route. */
        final Bitmap occluded;
        Marker(Bitmap image, double lat, double lng, float ax, float ay, float ox, float oy, double course, boolean ground,
               Bitmap occluded) {
            this(image, lat, lng, ax, ay, ox, oy, course, ground, occluded, 1f, Float.NaN, 0, false, false);
        }
        /** Browse sway is clockwise screen rotation; never subtract camera bearing from it. */
        Marker(Bitmap image, double lat, double lng, float ax, float ay, float opacity, float screenRotation,
               long id, boolean clickable) {
            this(image, lat, lng, ax, ay, opacity, screenRotation, id, clickable, false);
        }
        /** The facade publishes geometry as a boolean so renderer-core has no dependency on its public enum. */
        Marker(Bitmap image, double lat, double lng, float ax, float ay, float opacity, float screenRotation,
               long id, boolean clickable, boolean groundDisc) {
            this(image, lat, lng, ax, ay, opacity, screenRotation, id, clickable, groundDisc, null);
        }
        /** Browse artwork uses the nav marker's existing optional hidden-image contract; null stays on top. */
        Marker(Bitmap image, double lat, double lng, float ax, float ay, float opacity, float screenRotation,
               long id, boolean clickable, boolean groundDisc, Bitmap occluded) {
            this(image, lat, lng, ax, ay, 0, 0, Double.NaN, false, occluded, opacity, screenRotation, id, clickable, groundDisc);
        }
        private Marker(Bitmap image, double lat, double lng, float ax, float ay, float ox, float oy, double course,
                       boolean ground, Bitmap occluded, float opacity, float screenRotation, long id, boolean clickable,
                       boolean groundDisc) {
            if (image.isMutable() || image.isRecycled()) throw new IllegalArgumentException("Immutable live artwork required");
            if (occluded != null && (occluded.isMutable() || occluded.isRecycled())) throw new IllegalArgumentException("Immutable occluded artwork required");
            this.image = image; this.lat = lat; this.lng = lng; anchorX = ax; anchorY = ay;
            offsetX = ox; offsetY = oy; this.course = course; this.ground = ground; this.occluded = occluded;
            this.opacity = opacity; this.screenRotation = screenRotation; this.id = id; this.clickable = clickable;
            this.groundDisc = groundDisc;
        }
    }

    static final class DrawList {
        private static final java.util.concurrent.atomic.AtomicLong IDS = new java.util.concurrent.atomic.AtomicLong();
        static final DrawList EMPTY = new DrawList(true, Collections.emptyList());
        static final DrawList CANVAS = new DrawList(false, Collections.emptyList());
        final boolean enabled, tappable;
        final long generation;
        final float alpha;
        private final List<Item> items;
        /** Route-behind-buildings: active above this map zoom (NaN = off); ground lift in px for the depth test. */
        final float occlusionMinZ, occlusionLiftPx;
        DrawList(boolean enabled, List<Item> items) { this(enabled, items, Float.NaN, 0f); }
        DrawList(boolean enabled, List<Item> items, float occlusionMinZ, float occlusionLiftPx) {
            this(enabled, items, occlusionMinZ, occlusionLiftPx, 1f, false, IDS.incrementAndGet());
        }
        /** UI-only browse publication: share nav's zoom gate/lift hooks; artwork still opts in per marker. */
        DrawList(boolean enabled, List<Item> items, float alpha, boolean tappable, long generation) {
            this(enabled, items,
                    FlyoverRules.INSTANCE.dbl("NAV_ROUTE_OCCLUSION", 1d) > 0d
                            ? (float) FlyoverRules.INSTANCE.dbl("NAV_ROUTE_OCCLUDED_MIN_Z", 15d) : Float.NaN,
                    (float) FlyoverRules.INSTANCE.dbl("NAV_ROUTE_DEPTH_LIFT_PX", 2d),
                    alpha, tappable, generation);
        }
        private DrawList(boolean enabled, List<Item> items, float occlusionMinZ, float occlusionLiftPx,
                         float alpha, boolean tappable, long generation) {
            this.enabled = enabled; this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.occlusionMinZ = occlusionMinZ; this.occlusionLiftPx = occlusionLiftPx;
            this.alpha = alpha; this.tappable = tappable; this.generation = generation;
        }
    }

    private volatile DrawList published = DrawList.EMPTY;
    void submit(DrawList list) { published = list; }
    DrawList snapshot() { return published; }
    private volatile DrawList browse = DrawList.EMPTY;
    void submitBrowse(DrawList list) { browse = list; }
    DrawList browseSnapshot() { return browse; }

    private final IdentityHashMap<Bitmap, Integer> textures = new IdentityHashMap<>();
    private int program, vao, vbo, ebo, uSize, uRadius, uMode, uColor, uTex, uOpacity;
    private long loggedAt;
    private int vertices, lines, markers;
    private ByteBuffer scratch = ByteBuffer.allocateDirect(4096).order(ByteOrder.nativeOrder());
    private final float[] xy = new float[2];
    private final float[] quad = new float[20]; // x,y,u,v,disk for four corners
    private final float[] groundQuad = new float[28]; // clip x,y,z,w,u,v,disk; never pre-divided for GL
    private final float[] groundScreen = new float[8]; // diagnostics/picking only, strip order TL,TR,BL,BR
    private String groundDiagnostic; // at most one sampled disc witness, forwarded with its frame summary

    /** Purpose: forget names from the destroyed context while retaining published CPU artwork.
     * Invocation: onSurfaceCreated on GL, before first new frame. Contract: never delete old-context
     * names in a new context; fresh shaders/buffers/textures are created lazily on the next draw.
     * Verification: source lifecycle checks; actual pause/resume requires device acceptance. */
    void contextLost() {
        program = vao = vbo = ebo = 0; depthProgram = 0; markerDepthProgram = 0; textures.clear(); loggedAt = 0;
        hitFrame = null;
    }

    /** Purpose: execute independent nav/browse channels in one map frame before glass.
     * Invocation: renderer captures both lists and the native matrix once.
     * Contract: retire textures against their union, preserve nav order/depth policy, then draw browse
     * lines and billboards in their UI-sorted order. Frame hits come from these exact projected primitives.
     * A zero-opacity clickable bitmap still publishes its quad, preserving the public Marker contract.
     * Verification: source/channel/geometry checks; no device result is implied. */
    HitFrame draw(Frame frame, DrawList navigation, DrawList browse) {
        NativeGpuRenderer.Scene s = frame.scene;
        int width = frame.width, height = frame.height;
        float[] camera = frame.camera;
        checkError("before overlays");
        long start = System.nanoTime();
        boolean sampleDiagnostics = start - loggedAt >= 1_000_000_000L;
        groundDiagnostic = null;
        vertices = lines = markers = 0;
        ArrayList<Hit> hits = new ArrayList<>();
        State saved = new State();
        try {
            retireTextures(navigation, browse);
            for (DrawList list : new DrawList[]{navigation, browse}) {
                if (!list.enabled || list.items.isEmpty()) continue;
                if (program == 0) init();
                GLES20.glViewport(0, 0, width, height);
                GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_STENCIL_TEST);
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE);
                GLES20.glColorMask(true, true, true, true);
                GLES20.glEnable(GLES20.GL_BLEND);
                GLES20.glBlendEquationSeparate(GLES20.GL_FUNC_ADD, GLES20.GL_FUNC_ADD);
                GLES20.glBlendFuncSeparate(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA,
                        GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                GLES20.glUseProgram(program); GLES30.glBindVertexArray(vao);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
                GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, ebo);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glUniform1i(uTex, 0); GLES20.glUniform2f(uSize, width, height);
                channelAlpha = list.alpha;
                collectHits = list == browse && browse.tappable ? hits : null;
                // Route-behind-buildings gate: iOS clears the hidden-route pass at zoom <= 15 (context+0x90, 0x1b6ad1a0c).
                float zoom = (float) (Math.log(16.0 * s.unit / s.density) / Math.log(2));
                boolean occlusion = camera != null && !Float.isNaN(list.occlusionMinZ) && zoom > list.occlusionMinZ
                        && s.pitch > 0f && android.opengl.Matrix.invertM(inverse, 0, camera, 0);
                markerOcclusion = occlusion; frameCamera = camera; frameLift = list.occlusionLiftPx;
                // Same polyline/range is shared by casing and fill. Project/tessellate once per range/frame.
                IdentityHashMap<Polyline, Map<Long, StrokeMesh>> projected = new IdentityHashMap<>();
                for (Item item : list.items) {
                    GLES20.glUniform1f(uOpacity, list.alpha);
                    if (item instanceof Line) {
                        Line line = (Line) item;
                        Map<Long, StrokeMesh> ranges = projected.get(line.points);
                        if (ranges == null) { ranges = new java.util.HashMap<>(); projected.put(line.points, ranges); }
                        long key = ((long) line.from << 32) | (line.to & 0xffffffffL);
                        StrokeMesh path = ranges.get(key);
                        float margin = Math.max(line.width, line.casingWidth) / 2 + 2;
                        if (path == null || path.margin < margin) { path = projectLine(line, s, width, height); ranges.put(key, path); }
                        if (collectHits != null && line.clickable && line.id != 0)
                            collectHits.add(new Hit(line.id, false, path.segments, line.width / 2f));
                        if (path.vertices.length == 0) continue;
                        uploadLine(path);
                        if (occlusion && line.occludedColor != 0) {
                            // routeVisiblePart: normal colour only where nothing is in front (depth LEQUAL);
                            // routeHiddenPart: faint iOS #006DDC only where a building is in front (depth GREATER).
                            // Only building/tree pixels (stencil bit 0x80, TileGpuRenderer::markBuildingStencil) can hide
                            // the route; raised kerbs/sidewalks/decks also write depth and hid it on open road (user shots).
                            GLES20.glEnable(GLES20.GL_STENCIL_TEST); GLES20.glStencilMask(0);
                            GLES20.glStencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_KEEP);
                            GLES20.glStencilFunc(GLES20.GL_EQUAL, 0, BUILDING_STENCIL_BIT);
                            depthStroke(path, line.color, line.width, GLES20.GL_ALWAYS, camera, list.occlusionLiftPx, width, height);
                            GLES20.glStencilFunc(GLES20.GL_EQUAL, BUILDING_STENCIL_BIT, BUILDING_STENCIL_BIT);
                            depthStroke(path, line.color, line.width, GLES20.GL_LEQUAL, camera, list.occlusionLiftPx, width, height);
                            // Hidden colour is see-through: round joins/caps overlap, so each pixel takes it once (bit 0x40
                            // set on first draw; user shots 8:34 showed stacked dark circles at turns). Cleared per line.
                            GLES20.glStencilMask(DRAWN_STENCIL_BIT);
                            GLES20.glStencilFunc(GLES20.GL_EQUAL, BUILDING_STENCIL_BIT, BUILDING_STENCIL_BIT | DRAWN_STENCIL_BIT);
                            GLES20.glStencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_INVERT);
                            depthStroke(path, line.occludedColor, line.width, GLES20.GL_GREATER, camera, list.occlusionLiftPx, width, height);
                            GLES20.glClear(GLES20.GL_STENCIL_BUFFER_BIT);   // mask 0x40: clears only the drawn bit
                            GLES20.glDisable(GLES20.GL_STENCIL_TEST); GLES20.glStencilMask(0xff);
                            GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glUseProgram(program);
                            lines++;
                            continue;
                        }
                        if (line.casingWidth > 0) stroke(path, line.casingColor, line.casingWidth);
                        stroke(path, line.color, line.width);
                        lines++;
                    } else if (item instanceof Marker) {
                        Marker marker = (Marker) item;
                        if (list == browse && marker.groundDisc) drawGroundDisc(marker, frame, sampleDiagnostics);
                        else drawMarker(marker, s, width, height);
                    }
                }
            }
            checkError("overlay draw");
        } finally {
            collectHits = null;
            saved.restore();
        }
        long now = System.nanoTime();
        // One bounded sample per second of drawn frames. Forward both lines in ONE latest-only bridge slot.
        if (sampleDiagnostics) {
            loggedAt = now;
            String summary = String.format(Locale.US, "markerFrame draw=%d scene=%d surface=%d matrix=%08x viewport=%dx%d"
                            + " camera=%.9f,%.9f unit=%.6f pitch=%.6f bearing=%.6f mode=%d"
                            + " navGen=%d browseGen=%d groupAlpha=%.3f lines=%d markers=%d hits=%d ms=%.3f",
                    frame.id, s.id, frame.surface, frame.matrixHash, width, height, s.x, s.y, s.unit,
                    s.pitch, s.bearing, s.mode, navigation.generation, browse.generation, browse.alpha,
                    lines, markers, hits.size(), (now - start) / 1e6);
            trace(groundDiagnostic == null ? summary : summary + "\n" + groundDiagnostic);
        }
        return new HitFrame(frame, browse, hits);
    }
    private List<Hit> collectHits;
    private float channelAlpha = 1f;

    /** Reuse the canonical round-strip builder after frame projection, with horizon breaks.
     * Empty/single-point subpaths match Canvas Path stroke behavior (a move alone draws nothing).
     * Packed segment quads and analytic disk quads reuse the project's existing tessellator;
     * StrokeMesh connects its four-corner quads into one triangle strip with degenerate connectors.
     * Pixel positions remain camera-relative floats; no tile/world float precision loss.
     * Reject segments whose bounds miss the stroke-expanded viewport before tessellation,
     * so a long intercity route does not allocate offscreen quads every camera frame. */
    // TILE-HEIGHT REWORK (2026-12-07): the route is projected onto a FLAT map plane (z = 0). Once tiles carry ground height the
    // polyline must be draped on the terrain (per-vertex ground height) before projecting.
    private StrokeMesh projectLine(Line line, NativeGpuRenderer.Scene s, int w, int h) {
        TilePath path = new TilePath();
        boolean have = false, open = false;
        float px = 0, py = 0;
        float[] segments = new float[Math.max(0, line.to - line.from - 1) * 4];
        int segmentFloats = 0;
        float margin = Math.max(line.width, line.casingWidth) / 2 + 2; // include MSAA edge samples
        for (int i = line.from; i < line.to; i++) {
            if (!project(line.points.ll[2 * i], line.points.ll[2 * i + 1], s, w, h)) { have = open = false; continue; }
            if (!have) { px = xy[0]; py = xy[1]; have = true; continue; }
            segments[segmentFloats++] = px; segments[segmentFloats++] = py;
            segments[segmentFloats++] = xy[0]; segments[segmentFloats++] = xy[1];
            if ((px < -margin && xy[0] < -margin) || (px > w + margin && xy[0] > w + margin)
                    || (py < -margin && xy[1] < -margin) || (py > h + margin && xy[1] > h + margin)) {
                open = false; px = xy[0]; py = xy[1]; continue;
            }
            if (!open) { path.moveTo(px, py); open = true; }
            path.lineTo(xy[0], xy[1]);
            px = xy[0]; py = xy[1];
        }
        path.prepare(true);
        return new StrokeMesh(path, margin, java.util.Arrays.copyOf(segments, segmentFloats));
    }

    /** Purpose: reuse TilePath's packed round quads with the requested GL_TRIANGLE_STRIP topology.
     * Invocation: after frame projection. Contract: four packed corners per quad; duplicate last/first
     * indices connect adjacent independent quads with zero-area triangles, preserving their coverage.
     * No altered joins/caps; choose uint16/uint32 from the canonical vertex count. Empty is legal.
     * Verification: packed format read from TilePath.pack; javac/source checks. */
    private static final class StrokeMesh {
        final byte[] vertices, indices;
        final float[] segments;
        final boolean wide;
        final int count;
        final float margin;
        StrokeMesh(TilePath path, float margin, float[] segments) {
            vertices = path.vertexBytes(); wide = path.wideIndices(); this.margin = margin; this.segments = segments;
            int quads = path.vertexCount() / 4;
            count = quads == 0 ? 0 : Math.subtractExact(Math.multiplyExact(quads, 6), 2);
            ByteBuffer out = ByteBuffer.allocate(Math.multiplyExact(count, wide ? 4 : 2)).order(ByteOrder.nativeOrder());
            for (int q = 0; q < quads; q++) {
                int base = q * 4;
                if (q > 0) { index(out, base - 1); index(out, base); }
                for (int k = 0; k < 4; k++) index(out, base + k);
            }
            indices = out.array();
        }
        private void index(ByteBuffer out, int i) { if (wide) out.putInt(i); else out.putShort((short) i); }
    }

    private boolean project(double lat, double lng, NativeGpuRenderer.Scene s, int w, int h) {
        return NavProjection.projectMatrix(lat, lng, s.x, s.y, s.unit, frameCamera, w, h, xy);
    }

    private ByteBuffer bytes(byte[] data) {
        ensureScratch(data.length); scratch.clear(); scratch.put(data).flip(); return scratch;
    }
    private void ensureScratch(int size) {
        if (scratch.capacity() < size) scratch = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
    }
    private void uploadLine(StrokeMesh path) {
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, path.vertices.length, bytes(path.vertices), GLES20.GL_STREAM_DRAW);
        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, path.indices.length, bytes(path.indices), GLES20.GL_STREAM_DRAW);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 12, 0);
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_BYTE, true, 12, 8);
        GLES20.glVertexAttribPointer(2, 1, GLES20.GL_BYTE, false, 12, 10);
        GLES20.glUniform1i(uMode, 0);
    }
    private void stroke(StrokeMesh path, int argb, float width) {
        if (!(width > 0) || (argb >>> 24) == 0) return;
        float a = (argb >>> 24) / 255f;
        GLES20.glUniform4f(uColor, ((argb >> 16) & 255) / 255f * a,
                ((argb >> 8) & 255) / 255f * a, (argb & 255) / 255f * a, a);
        GLES20.glUniform1f(uRadius, width / 2);
        GLES20.glDrawElements(GLES20.GL_TRIANGLE_STRIP, path.count,
                path.wide ? GLES20.GL_UNSIGNED_INT : GLES20.GL_UNSIGNED_SHORT, 0);
        vertices += path.count;
    }

    /** Purpose: one route stroke tested against the scene's building depth. The stroke mesh is in screen pixels, so the
     * fragment shader recovers the ground depth of each pixel: it intersects the pixel's ray (inverse camera) with the
     * map plane lifted by liftPx, re-projects that point with the same camera and writes gl_FragDepth. Depth writes
     * stay off, so the scene depth is only read. Verification: javac only; GPU/device behaviour UNVERIFIED. */
    // TILE-HEIGHT REWORK (2026-12-07): DFS recovers each route pixel's depth by intersecting its ray with the flat plane z = liftPx.
    // With terrain the route sits at ground height, so this flat-plane depth (and the px lift) must come from the
    // terrain surface instead, or the hidden/visible split will be wrong on hills.
    private void depthStroke(StrokeMesh path, int argb, float width, int func, float[] camera, float liftPx, int w, int h) {
        if (!(width > 0) || (argb >>> 24) == 0) return;
        if (depthProgram == 0) initDepth();
        GLES20.glUseProgram(depthProgram);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glDepthMask(false); GLES20.glDepthFunc(func);
        GLES20.glUniform2f(dSize, w, h);
        GLES20.glUniformMatrix4fv(dCam, 1, false, camera, 0);
        GLES20.glUniformMatrix4fv(dInv, 1, false, inverse, 0);
        GLES20.glUniform1f(dLift, liftPx);
        float a = (argb >>> 24) / 255f;
        GLES20.glUniform4f(dColor, ((argb >> 16) & 255) / 255f * a, ((argb >> 8) & 255) / 255f * a, (argb & 255) / 255f * a, a);
        GLES20.glUniform1f(dRadius, width / 2);
        GLES20.glDrawElements(GLES20.GL_TRIANGLE_STRIP, path.count, path.wide ? GLES20.GL_UNSIGNED_INT : GLES20.GL_UNSIGNED_SHORT, 0);
        vertices += path.count;
    }

    private static final int BUILDING_STENCIL_BIT = 0x80;   // = TileGpuRenderer::kBuildingStencilBit
    private static final int DRAWN_STENCIL_BIT = 0x40;      // hidden-route pixel already painted this line
    private final float[] inverse = new float[16];
    private int depthProgram, dSize, dCam, dInv, dLift, dColor, dRadius;
    private static final String DVS = "#version 300 es\nlayout(location=0) in vec2 aPos; layout(location=1) in vec2 aAux;"
            + "layout(location=2) in float aDisk; uniform vec2 uSize; uniform float uRadius; out vec2 vAux; out float vDisk;"
            + "void main(){ vec2 p=aPos+aAux*uRadius;"
            + "gl_Position=vec4(p.x/uSize.x*2.0-1.0,1.0-p.y/uSize.y*2.0,0.0,1.0); vAux=aAux; vDisk=aDisk; }";
    private static final String DFS = "#version 300 es\nprecision highp float; uniform vec4 uColor; uniform vec2 uSize;"
            + "uniform mat4 uCam; uniform mat4 uInv; uniform float uLift; in vec2 vAux; in float vDisk; out vec4 o;"
            + "void main(){ if(vDisk>0.5 && dot(vAux,vAux)>1.0) discard;"
            + "vec2 n=gl_FragCoord.xy/uSize*2.0-1.0; vec4 a=uInv*vec4(n,-1.0,1.0); vec4 b=uInv*vec4(n,1.0,1.0);"
            + "a/=a.w; b/=b.w; float d=b.z-a.z; float t=abs(d)<1e-6?1.0:(uLift-a.z)/d;"
            + "vec4 c=uCam*vec4(mix(a.xyz,b.xyz,t),1.0); gl_FragDepth=clamp(c.z/c.w*0.5+0.5,0.0,1.0); o=uColor; }";
    private void initDepth() {
        int vs = shader(GLES30.GL_VERTEX_SHADER, DVS), fs = 0;
        try { fs = shader(GLES30.GL_FRAGMENT_SHADER, DFS); }
        catch (RuntimeException error) { GLES20.glDeleteShader(vs); throw error; }
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs); GLES20.glAttachShader(p, fs); GLES20.glLinkProgram(p);
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs);
        int[] ok = new int[1]; GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("Nav depth link: " + GLES20.glGetProgramInfoLog(p));
        dSize = GLES20.glGetUniformLocation(p, "uSize"); dCam = GLES20.glGetUniformLocation(p, "uCam");
        dInv = GLES20.glGetUniformLocation(p, "uInv"); dLift = GLES20.glGetUniformLocation(p, "uLift");
        dColor = GLES20.glGetUniformLocation(p, "uColor"); dRadius = GLES20.glGetUniformLocation(p, "uRadius");
        depthProgram = p;
        DiagLog.log("iosnav gl-layer route-behind-buildings program ready");
    }

    /** Purpose/Visual: textured billboard around the frame-projected geographic anchor.
     * Contract: GLUtils uploads retained premultiplied software bitmaps on GL only; GL_ONE blending.
     * UV top row is v=0 (Android bitmap upload). Retired textures are deleted, bitmaps never recycled.
     * Verification: Android GLUtils contract and javac; no rendered texture test. */
    // TILE-HEIGHT REWORK (2026-12-07): markers (car puck, traffic lights, pin) are anchored at z = 0, and the ground puck is squashed
    // by cos(pitch) assuming LEVEL ground. With terrain: anchor at ground height and tilt by the local slope.
    private void drawMarker(Marker m, NativeGpuRenderer.Scene s, int w, int h) {
        if (!project(m.lat, m.lng, s, w, h)) return;
        float x = xy[0] + m.offsetX, y = xy[1] + m.offsetY;
        double radians = Float.isNaN(m.screenRotation)
                ? (Double.isNaN(m.course) ? 0 : Math.toRadians(m.course) - s.bearing)
                : Math.toRadians(m.screenRotation);
        double cos = Math.cos(radians), sin = Math.sin(radians);
        // ground badge (iOS puck lies on the map and tilts with the camera, real capture native-nav-t966/t1330): rotate in
        // the ground plane, then foreshorten the screen-vertical axis by cos(pitch); upright billboards skip the squash
        double squash = m.ground ? Math.cos(s.pitch) : 1d;
        float minX = Float.POSITIVE_INFINITY, minY = minX, maxX = Float.NEGATIVE_INFINITY, maxY = maxX;
        for (int i = 0; i < 4; i++) {
            float u = (i & 1), v = (i >> 1);
            float lx = (u - m.anchorX) * m.image.getWidth(), ly = (v - m.anchorY) * m.image.getHeight();
            float sx = (float) (x + lx * cos - ly * sin), sy = (float) (y + (lx * sin + ly * cos) * squash);
            int j = i * 5; quad[j] = sx; quad[j + 1] = sy; quad[j + 2] = u; quad[j + 3] = v; quad[j + 4] = 0;
            minX = Math.min(minX, sx); maxX = Math.max(maxX, sx); minY = Math.min(minY, sy); maxY = Math.max(maxY, sy);
        }
        if (maxX < 0 || maxY < 0 || minX > w || minY > h) return;
        if (collectHits != null && m.clickable && m.id != 0) {
            // GL strip order 0,1,2,3 becomes perimeter 0,1,3,2 for the same rotated quad.
            collectHits.add(new Hit(m.id, true, new float[]{quad[0], quad[1], quad[5], quad[6],
                    quad[15], quad[16], quad[10], quad[11]}, 0));
        }
        if (!(m.opacity > 0f) || !(channelAlpha > 0f)) return;
        GLES20.glUniform1f(uOpacity, channelAlpha * m.opacity);
        int texture = textureFor(m.image);
        ensureScratch(80); scratch.clear(); scratch.asFloatBuffer().put(quad); scratch.limit(80);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 80, scratch, GLES20.GL_STREAM_DRAW);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 20, 0);
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 20, 8);
        GLES20.glVertexAttribPointer(2, 1, GLES20.GL_FLOAT, false, 20, 16);
        if (markerOcclusion && m.occluded != null) {
            depthMarker(texture, textureFor(m.occluded), w, h, channelAlpha * m.opacity);
            vertices += 4; markers++;
            return;
        }
        GLES20.glUniform1i(uMode, 1);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4); vertices += 4; markers++;
    }

    /** Purpose/Visual: attach browse artwork to the map plane using four true perspective corners.
     * Invocation: browse GROUND_DISC only, using this draw's captured Frame, matrix and physical viewport.
     * Contract: choose the anchor's wrapped world once; bitmap pixels / unit are local Mercator offsets.
     * East is +X, south is -Y after conversion to native flat pixels. z=0; no screen rotation or cosine squash.
     * GL receives clip XYZW and ordinary UVs, retaining W for hardware clipping and perspective interpolation.
     * Projected screen corners serve diagnostics/hits only. A quad crossing the eye/near/far plane is still
     * submitted to GL, but has no unambiguous four-corner hit polygon; the browse dot is non-clickable.
     * Reuses texture ownership, geometry arrays, scratch backing storage, alpha, VAO and state restoration.
     * FloatBuffer views/hit snapshots may allocate; diagnostic formatting uses the existing one-second gate.
     * Verification: matrix/UV arithmetic and buffer-layout checks; actual GLES rendering is a separate check. */
    private void drawGroundDisc(Marker m, Frame frame, boolean sampleDiagnostics) {
        NativeGpuRenderer.Scene s = frame.scene;
        float[] camera = frame.camera;
        if (sampleDiagnostics) groundDiagnostic = "markerGroundDisc draw=" + frame.id + " id=" + m.id + " status=invalid-input";
        if (camera.length != 16 || frame.width <= 0 || frame.height <= 0
                || !Double.isFinite(s.unit) || !(s.unit > 0) || !Double.isFinite(s.x) || !Double.isFinite(s.y)
                || !Double.isFinite(m.lat) || !Double.isFinite(m.lng)
                || !Float.isFinite(m.anchorX) || !Float.isFinite(m.anchorY)) return;
        double dx = NavProjection.worldX(m.lng) - s.x;
        dx -= Math.floor((dx + 2048.0) / 4096.0) * 4096.0;
        double dy = NavProjection.worldY(m.lat) - s.y;
        boolean hitReady = true;
        for (int i = 0; i < 4; i++) {
            float u = i & 1, v = i >> 1;
            double east = dx + (u - m.anchorX) * m.image.getWidth() / s.unit;
            double south = dy + (v - m.anchorY) * m.image.getHeight() / s.unit;
            double x = east * s.unit, y = -south * s.unit;
            int j = i * 7;
            for (int k = 0; k < 4; k++) {
                groundQuad[j + k] = (float) (camera[k] * x + camera[4 + k] * y + camera[12 + k]);
                if (!Float.isFinite(groundQuad[j + k])) return;
            }
            groundQuad[j + 4] = u; groundQuad[j + 5] = v; groundQuad[j + 6] = 0;
            float cw = groundQuad[j + 3], cz = groundQuad[j + 2];
            groundScreen[2 * i] = cw == 0 ? Float.NaN : (float) ((groundQuad[j] / (double) cw + 1) * frame.width * 0.5);
            groundScreen[2 * i + 1] = cw == 0 ? Float.NaN : (float) ((1 - groundQuad[j + 1] / (double) cw) * frame.height * 0.5);
            hitReady &= cw > 0 && cz >= -cw && cz <= cw
                    && Float.isFinite(groundScreen[2 * i]) && Float.isFinite(groundScreen[2 * i + 1]);
        }
        float opacity = channelAlpha * m.opacity;
        if (sampleDiagnostics) {
            groundDiagnostic = String.format(Locale.US,
                    "markerGroundDisc draw=%d scene=%d surface=%d matrix=%08x id=%d status=%s"
                            + " cornersPx=[(%.3f,%.3f),(%.3f,%.3f),(%.3f,%.3f),(%.3f,%.3f)]"
                            + " clipW=[%.6f,%.6f,%.6f,%.6f] alpha=%.3f",
                    frame.id, s.id, frame.surface, frame.matrixHash, m.id, opacity > 0 ? "clip-submitted" : "alpha-zero",
                    groundScreen[0], groundScreen[1], groundScreen[2], groundScreen[3],
                    groundScreen[4], groundScreen[5], groundScreen[6], groundScreen[7],
                    groundQuad[3], groundQuad[10], groundQuad[17], groundQuad[24], opacity);
            groundDiagnostic += " imagePx=" + m.image.getWidth() + "x" + m.image.getHeight()
                    + " pitchDeg=" + Math.toDegrees(s.pitch) + " unit=" + s.unit;
        }
        if (collectHits != null && m.clickable && m.id != 0 && hitReady) {
            collectHits.add(new Hit(m.id, true, new float[]{groundScreen[0], groundScreen[1],
                    groundScreen[2], groundScreen[3], groundScreen[6], groundScreen[7],
                    groundScreen[4], groundScreen[5]}, 0));
        }
        if (!(opacity > 0f)) return;
        int normal = textureFor(m.image);
        ensureScratch(112); scratch.clear(); scratch.asFloatBuffer().put(groundQuad); scratch.limit(112);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 112, scratch, GLES20.GL_STREAM_DRAW);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 28, 0);
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 28, 16);
        GLES20.glVertexAttribPointer(2, 1, GLES20.GL_FLOAT, false, 28, 24);
        if (markerOcclusion && m.occluded != null) {
            // Keep the original clip XYZW/UVs; MFS changes only test depth to nav's lifted ground plane.
            depthMarker(normal, textureFor(m.occluded), frame.width, frame.height, opacity, true);
            if (sampleDiagnostics) groundDiagnostic += "\nbrowseLocationOcclusion active draw=" + frame.id
                    + " id=" + m.id + " liftPx=" + frameLift + " passes=ALWAYS/LEQUAL/GREATER";
        } else {
            GLES20.glUniform1f(uOpacity, opacity); GLES20.glUniform1i(uMode, 2);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
        vertices += 4; markers++;
    }

    /** Purpose: GL texture for retained marker artwork (created once, bound to unit 0). */
    private int textureFor(Bitmap image) {
        Integer texture = textures.get(image);
        if (texture == null) {
            int[] name = new int[1]; GLES20.glGenTextures(1, name, 0); texture = name[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, image, 0);
            textures.put(image, texture);
        } else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        return texture;
    }

    /** Purpose: ground marker (car puck) behind buildings. Same stencil/depth contract as the route: no building pixel ->
     * normal art; building pixel -> normal art where the puck is in front (LEQUAL), occluded art where a building is in
     * front (GREATER). The quad's ground depth is recovered per fragment by MFS (the puck lies on the map).
     * Verification: javac only; GPU/device behaviour UNVERIFIED. */
    private void depthMarker(int normal, int hidden, int w, int h, float opacity) {
        depthMarker(normal, hidden, w, h, opacity, false);
    }
    /** Same three passes and MFS for both layouts. Nav keeps screen XY; browse discs retain clip W.
     * Invocation: GL with the caller's existing vertex pointers; no depth/stencil writes or bitmap work. */
    private void depthMarker(int normal, int hidden, int w, int h, float opacity, boolean groundDisc) {
        if (markerDepthProgram == 0) initMarkerDepth();
        GLES20.glUseProgram(markerDepthProgram);
        GLES20.glUniform1i(mGroundDisc, groundDisc ? 1 : 0);
        GLES20.glUniform2f(mSize, w, h); GLES20.glUniform1f(mRadius, 0f); GLES20.glUniform1i(mTex, 0);
        GLES20.glUniformMatrix4fv(mCam, 1, false, frameCamera, 0);
        GLES20.glUniformMatrix4fv(mInv, 1, false, inverse, 0);
        GLES20.glUniform1f(mLift, frameLift); GLES20.glUniform1f(mOpacity, opacity);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glDepthMask(false);
        GLES20.glEnable(GLES20.GL_STENCIL_TEST); GLES20.glStencilMask(0);
        GLES20.glStencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_KEEP);
        GLES20.glStencilFunc(GLES20.GL_EQUAL, 0, BUILDING_STENCIL_BIT);
        GLES20.glDepthFunc(GLES20.GL_ALWAYS);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, normal); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glStencilFunc(GLES20.GL_EQUAL, BUILDING_STENCIL_BIT, BUILDING_STENCIL_BIT);
        GLES20.glDepthFunc(GLES20.GL_LEQUAL); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDepthFunc(GLES20.GL_GREATER);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hidden); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisable(GLES20.GL_STENCIL_TEST); GLES20.glStencilMask(0xff);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glUseProgram(program);
    }
    private boolean markerOcclusion;
    private float[] frameCamera;
    private float frameLift;
    private int markerDepthProgram, mSize, mCam, mInv, mLift, mRadius, mTex, mOpacity, mGroundDisc;
    // Marker-only vertex adapter: the route's DVS and the shared MFS depth reconstruction stay unchanged.
    private static final String MVS = "#version 300 es\nlayout(location=0) in vec4 aPos; layout(location=1) in vec2 aAux;"
            + "layout(location=2) in float aDisk; uniform vec2 uSize; uniform float uRadius; uniform int uGroundDisc;"
            + "out vec2 vAux; out float vDisk; void main(){ if(uGroundDisc!=0) gl_Position=aPos;"
            + "else { vec2 p=aPos.xy+aAux*uRadius; gl_Position=vec4(p.x/uSize.x*2.0-1.0,1.0-p.y/uSize.y*2.0,0.0,1.0); }"
            + "vAux=aAux; vDisk=aDisk; }";
    private static final String MFS = "#version 300 es\nprecision highp float; uniform sampler2D uTex; uniform vec2 uSize;"
            + "uniform mat4 uCam; uniform mat4 uInv; uniform float uLift; uniform float uOpacity; in vec2 vAux; in float vDisk; out vec4 o;"
            + "void main(){ vec4 t=texture(uTex,vAux)*uOpacity; if(t.a<=0.0) discard;"
            + "vec2 n=gl_FragCoord.xy/uSize*2.0-1.0; vec4 a=uInv*vec4(n,-1.0,1.0); vec4 b=uInv*vec4(n,1.0,1.0);"
            + "a/=a.w; b/=b.w; float d=b.z-a.z; float tt=abs(d)<1e-6?1.0:(uLift-a.z)/d;"
            + "vec4 c=uCam*vec4(mix(a.xyz,b.xyz,tt),1.0); gl_FragDepth=clamp(c.z/c.w*0.5+0.5,0.0,1.0); o=t; }";
    private void initMarkerDepth() {
        int vs = shader(GLES30.GL_VERTEX_SHADER, MVS), fs = 0;
        try { fs = shader(GLES30.GL_FRAGMENT_SHADER, MFS); }
        catch (RuntimeException error) { GLES20.glDeleteShader(vs); throw error; }
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs); GLES20.glAttachShader(p, fs); GLES20.glLinkProgram(p);
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs);
        int[] ok = new int[1]; GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("Nav marker depth link: " + GLES20.glGetProgramInfoLog(p));
        mSize = GLES20.glGetUniformLocation(p, "uSize"); mCam = GLES20.glGetUniformLocation(p, "uCam");
        mInv = GLES20.glGetUniformLocation(p, "uInv"); mLift = GLES20.glGetUniformLocation(p, "uLift");
        mRadius = GLES20.glGetUniformLocation(p, "uRadius"); mTex = GLES20.glGetUniformLocation(p, "uTex");
        mOpacity = GLES20.glGetUniformLocation(p, "uOpacity");
        mGroundDisc = GLES20.glGetUniformLocation(p, "uGroundDisc");
        markerDepthProgram = p;
        DiagLog.log("iosnav gl-layer puck-behind-buildings program ready");
    }

    private void retireTextures(DrawList... lists) {
        IdentityHashMap<Bitmap, Boolean> retained = new IdentityHashMap<>();
        for (DrawList list : lists) for (Item item : list.items) if (item instanceof Marker) {
            retained.put(((Marker) item).image, Boolean.TRUE);
            if (((Marker) item).occluded != null) retained.put(((Marker) item).occluded, Boolean.TRUE);
        }
        Iterator<Map.Entry<Bitmap, Integer>> it = textures.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Bitmap, Integer> entry = it.next();
            if (!retained.containsKey(entry.getKey())) {
                GLES20.glDeleteTextures(1, new int[]{entry.getValue()}, 0); it.remove();
            }
        }
    }

    // Modes 0/1 retain pixel-space lines/billboards; mode 2 preserves the ground quad's clip W.
    private static final String VS = "attribute vec4 aPos; attribute vec2 aAux; attribute float aDisk;"
            + "uniform vec2 uSize; uniform float uRadius; uniform mediump int uMode;"
            + "varying mediump vec2 vAux; varying mediump float vDisk;"
            + "void main(){ vec2 p=aPos.xy; if(uMode==0) p+=aAux*uRadius;"
            + "if(uMode==2) gl_Position=aPos; else gl_Position=vec4(p.x/uSize.x*2.0-1.0,1.0-p.y/uSize.y*2.0,0.0,1.0);"
            + "vAux=aAux; vDisk=aDisk; }";
    private static final String FS = "precision mediump float; uniform mediump int uMode; uniform vec4 uColor;"
            + "uniform sampler2D uTex; uniform float uOpacity; varying mediump vec2 vAux; varying mediump float vDisk;"
            + "void main(){ if(uMode==1 || uMode==2){gl_FragColor=texture2D(uTex,vAux)*uOpacity;return;}"
            + "if(vDisk>0.5 && dot(vAux,vAux)>1.0)discard; gl_FragColor=uColor*uOpacity; }";

    private void init() {
        int vs = shader(GLES20.GL_VERTEX_SHADER, VS), fs = 0;
        try { fs = shader(GLES20.GL_FRAGMENT_SHADER, FS); }
        catch (RuntimeException error) { GLES20.glDeleteShader(vs); throw error; }
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs); GLES20.glAttachShader(program, fs);
        GLES20.glBindAttribLocation(program, 0, "aPos"); GLES20.glBindAttribLocation(program, 1, "aAux");
        GLES20.glBindAttribLocation(program, 2, "aDisk"); GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs);
        int[] ok = new int[1]; GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("Nav GL link: " + GLES20.glGetProgramInfoLog(program));
        uSize = GLES20.glGetUniformLocation(program, "uSize"); uRadius = GLES20.glGetUniformLocation(program, "uRadius");
        uMode = GLES20.glGetUniformLocation(program, "uMode"); uColor = GLES20.glGetUniformLocation(program, "uColor");
        uTex = GLES20.glGetUniformLocation(program, "uTex"); uOpacity = GLES20.glGetUniformLocation(program, "uOpacity");
        GLES30.glGenVertexArrays(1, ok, 0); vao = ok[0]; GLES30.glBindVertexArray(vao);
        GLES20.glGenBuffers(1, ok, 0); vbo = ok[0]; GLES20.glGenBuffers(1, ok, 0); ebo = ok[0];
        for (int i = 0; i < 3; i++) GLES20.glEnableVertexAttribArray(i);
    }
    private static int shader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source); GLES20.glCompileShader(shader);
        int[] ok = new int[1]; GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader); GLES20.glDeleteShader(shader);
            throw new IllegalStateException("Nav GL shader: " + log);
        }
        return shader;
    }

    /** Purpose: make driver errors visible through NativeGpuRenderer.fail, rather than silently omit artwork.
     * Invocation: GL pass boundaries. Contract: never retry a failed context; renderer owns the failure UI.
     * Verification: Khronos GetError contract/source checks; driver failure injection not exercised. */
    private static void checkError(String where) {
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) throw new IllegalStateException("Nav GL " + where + " error=0x" + Integer.toHexString(error));
    }

    /** Purpose: isolate a Java GLES20 pass from native map and Java glass owners.
     * Invocation: each nav draw, including resource creation/retirement. Contract: VAO owns
     * attribute enables/pointers and EBO binding; framebuffer/depth mask are never modified.
     * Verification: touched-state audit against GlassBlurPass; runtime GPU state not exercised. */
    private static final class State {
        final int program = get(GLES20.GL_CURRENT_PROGRAM), vao = get(GLES30.GL_VERTEX_ARRAY_BINDING);
        final int array = get(GLES20.GL_ARRAY_BUFFER_BINDING), active = get(GLES20.GL_ACTIVE_TEXTURE);
        final int srcRGB = get(GLES20.GL_BLEND_SRC_RGB), dstRGB = get(GLES20.GL_BLEND_DST_RGB);
        final int srcA = get(GLES20.GL_BLEND_SRC_ALPHA), dstA = get(GLES20.GL_BLEND_DST_ALPHA);
        final int eqRGB = get(GLES20.GL_BLEND_EQUATION_RGB), eqA = get(GLES20.GL_BLEND_EQUATION_ALPHA);
        final int unpack = get(GLES20.GL_UNPACK_ALIGNMENT), depthFunc = get(GLES20.GL_DEPTH_FUNC);
        final boolean[] depthMask = new boolean[1];
        final int[] viewport = new int[4];
        final boolean[] mask = new boolean[4];
        final int[] caps = {GLES20.GL_BLEND, GLES20.GL_DEPTH_TEST, GLES20.GL_STENCIL_TEST, GLES20.GL_SCISSOR_TEST, GLES20.GL_CULL_FACE};
        final boolean[] enabled = new boolean[caps.length];
        final int texture;
        State() {
            GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, viewport, 0); GLES20.glGetBooleanv(GLES20.GL_COLOR_WRITEMASK, mask, 0);
            for (int i = 0; i < caps.length; i++) enabled[i] = GLES20.glIsEnabled(caps[i]);
            GLES20.glGetBooleanv(GLES20.GL_DEPTH_WRITEMASK, depthMask, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); texture = get(GLES20.GL_TEXTURE_BINDING_2D);
        }
        void restore() {
            GLES20.glUseProgram(program); GLES30.glBindVertexArray(vao);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, array);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
            GLES20.glActiveTexture(active); GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, unpack);
            GLES20.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            GLES20.glColorMask(mask[0], mask[1], mask[2], mask[3]);
            GLES20.glDepthMask(depthMask[0]); GLES20.glDepthFunc(depthFunc);
            GLES20.glBlendEquationSeparate(eqRGB, eqA); GLES20.glBlendFuncSeparate(srcRGB, dstRGB, srcA, dstA);
            for (int i = 0; i < caps.length; i++) { if (enabled[i]) GLES20.glEnable(caps[i]); else GLES20.glDisable(caps[i]); }
        }
        private static int get(int key) { int[] value = new int[1]; GLES20.glGetIntegerv(key, value, 0); return value[0]; }
    }
}
