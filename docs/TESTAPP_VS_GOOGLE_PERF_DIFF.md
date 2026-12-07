# Flyover performance: test app (com.iosmaps.renderer.demo) vs Google app (com.iosmaps.rea) — 2026-12-02
Source compared: test app renderer-core/live_flyover.hpp + LiveFlyover.kt (branch claude/5zer-testapp-flyover 44140af)
vs Google app FlyoverTileOverlay.kt + flyover/AppleFlyoverSource.kt (branch claude/5zer-splat-shading). Code read only;
no device measurements compare the two yet.

## In the test app, missing from the Google app
1. Same-pass drawing: Flyover draws in the map's own GL context and frame (NativeGpuRenderer -> drawLive).
   Google app: separate transparent TextureView + own EGL context; 2 offscreen FBOs (fboMesh, fboSplat, L725) +
   resolve pass onto the TextureView (L911), then Android composites that TextureView over Google's map surface.
   = 2 extra full-screen passes + an extra screen-size layer every frame.
2. Native -O2 C++ for draw + splat sort (live_flyover.hpp std::sort, CMake -O2). Google app sorts in Kotlin
   (sortBucket L474: subList().sortedBy{} per bucket = boxed objects + garbage per re-sort).
3. Vertex array objects: live_flyover.hpp records each mesh/splat layout once (glGenVertexArrays L71/L91).
   Google app re-sends glVertexAttribPointer/Enable for every tile draw (L897-899, L993-994). Same fix the base
   renderer got in build 16.
4. Test-app base-renderer lessons that apply to the Google Flyover code (journal RENDERER_PERF_JOURNAL.md):
   - no per-draw GL error checks / resend only changed state (build 15) — Google app checks once per frame (OK).
   - decoded-data disk cache (base map: 488 tiles from decoded cache). Google Flyover caches RAW bodies only
     (AppleFlyoverSource rawDir) -> every reopen re-decodes R3D meshes (already on the CPU queue as "mesh disk-cache").
   - worker threads at THREAD_PRIORITY_BACKGROUND (build 2): Google fetch pool (16 threads, L81) has normal priority.

## In the Google app, NOT in the test app (do not regress when merging)
- Hardware HEIC decode (claude-plan) — test app uses BitmapFactory.
- Separate splat target + linear (encoded-average) resolve = iOS look (quality, costs pass #1 above).
- Ahead-of-motion prefetch + ring prefetch (test app has quadtree + loader priorities but no velocity-ahead set).

## Not portable
Base-map items (parallel vector-tile loader, z-4 prefetch, glide, curve LOD) belong to our own map; the Google
app's base map is Google's SDK and cannot take them.

## CORRECTIONS 2026-12-02 ~15:50 (after reading the code + phone log)
- Item 2 WRONG as written: per-triangle splat sort (sortSplats) already sorts a primitive LongArray, no objects; only
  the small per-layer sortBucket uses objects. Phone log sortMsAvg 0.3-1.6 ms/frame (claude-plan measured 0.2-1.6 ms,
  "not worth it"). NOT porting the C++ sort.
- Glass blur (GlassBackdrop map snapshots) is OFF (IosChrome ChromeGlass.mapBlur = false) -> no snapshot cost.
- PORTED on claude/5zer-splat-shading (uncommitted, building): VAOs per mesh part + per splat tile (upload records
  layout once, drawMesh/splat loop bind VAO only, freeGl deletes); loader + fetch threads THREAD_PRIORITY_BACKGROUND
  behind live tune LOADER_BG_PRIORITY (default 1).
- Decoded-mesh disk cache: left to claude-plan (its queue item 1) to avoid duplicate work.
