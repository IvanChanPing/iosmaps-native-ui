# Flyover overlay — invisible resource savings plan (2026-12-01, session 5zer)

<!--HK:NOW-->
> **NOW (2026-12-05 21:05):** 2026-12-05 21:01 — Seven ranked lag source fixes applied; 11 Kotlin PSI parses passed; no compilation, git or runtime/UI verification.  ·  **NEXT:** 2026-12-05 21:01 — Source-edit scope COMPLETE; future authorized build and phone run must assess perf: timings, halo/header appearance and guidance safe areas.
<!--/HK:NOW-->

User goal (20:50Z, 21:0xZ): full quality, no stutter, never max out the GPU — and "plan it so the user wouldn't
notice anything but it uses fewer resources". Rule for every item below: **nothing that changes a pixel the user
can see** (no lower texture precision, no coarser stand-ins, no shorter fades — all three were tried and rejected).
Base: branch claude/5zer-splat-shading 5a88b8d (APK splat-perf4-81c1b62e). Builds on coord/iosmaps/FLYOVER_GPU_LAG_PLAN.md.

## Baseline (VERIFIED from data this session)
| Fact | Source |
|---|---|
| GPU budget pinned: gpuMB 387–398 of 400, evictions 11–16 per 2 s, re-uploads 9 per 2 s | phone log 20:38–20:39 (gpu-lag build) |
| Tile load p50 855 ms with stale queue (46→5786 in 70 s), p50 501 ms without | phone log 20:38–20:42 |
| Half the finished loads (66/134) were already off screen = decoded for nothing | same |
| Splat re-sorts ~430 tiles/s on the GL thread (before perf4) | same |
| GL draw ~2.5–3 ms/frame avg (gpu-lag build, no splat sort) — draw itself is cheap | same |
| z20 atlases are small: atlas-0 208–832 px, plus atlas-1/2 at half size; the app uploads atlas-0 only | ispe boxes of 8 decoded Vegas z20 tiles on the box |
| Mesh verts 3k–118k per tile at 20 B (f32 pos + f32 uv, de-indexed) ≈ 0.06–2.4 MB; splats 16–20 B/corner | tile log + code |
| NOT KNOWN yet: atlas sizes at z13–z17, how many bytes are texture vs geometry on the phone, real camera→screen lag | needs the perf4 telemetry + item 0 |

## Items, ranked by saving ÷ risk
0. **Measure what holds the 400 MB** (log only): per tile atlas WxH, texture bytes, vertex bytes, splat bytes;
   per-frame totals by z-level. Decides how much items 1–3 are worth. Invisible.
1. **Indexed + quantized meshes** (FLYOVER_GPU_LAG_PLAN C4). Keep R3D's shared vertices instead of expanding every
   triangle corner: unique (position, uv) pairs + 16/32-bit index buffer. Positions as 16-bit normalized in the
   tile's own box: z20 tile ≈ 38 m → 0.6 mm steps, z15 tile ≈ 1.2 km → 1.9 cm steps; UV as 16-bit normalized
   (1/80 of a texel on an 832 px atlas). Expected ~60–75% less vertex memory and bandwidth.
   Why invisible: error far below one screen pixel at the distances each level is drawn. Proven before shipping by
   rendering the same tiles old vs new on the box (Mesa, existing splatcheck harness) and requiring a pixel diff of 0
   above noise.
2. **Splat corners shrunk** the same way (pos 16-bit in tile box, colour stays 8-bit RGBA, group byte kept):
   20 → 12 B per corner. Same box pixel-diff gate.
3. **Skip decode for loads that finished after the camera left** (plan E10): fetch still fills the disk cache, but no
   R3D/HEIC decode and no bitmap until the tile is wanted again. Pure CPU/RAM saving, invisible.
4. **Separate download and decode workers** (plan B2): ~6 network threads, decode threads = big cores − 1, so decoding
   never runs 6-wide against the map's own threads (less heat, fewer dropped frames). Invisible.
5. **One upload time budget for everything** (plan C2): visible + pre-render uploads together ≤ 4 ms per frame,
   visible first. Keeps frames even; a tile not yet uploaded keeps its (≤3-level) stand-in, as today.
6. **Smarter eviction instead of a bigger budget**: when over budget, drop what is farthest from the camera and
   outside the pre-render ring first (not just least recently used), never the view, its stand-ins or the ring.
   With items 1–2 the same 400 MB should hold far more tiles, so re-uploads → ~0; then lower the cap step by step
   (400 → 320 → 256 MB) only while evictions stay ~0 while panning inside the ring. Invisible by construction.
7. **Idle = zero GPU work** (verify, not new code): with coalesced redraw + Choreographer only while fading, a still
   map should log glFrames ≈ 0 per 2 s. If not, find the waker.
8. **Tiny far splats**: discard splat triangles whose screen size is < 1 px in the vertex shader (they contribute
   < 1/255 alpha). Box pixel-diff gate as in item 1.

Rejected (visible): RGB_565 or compressed textures (ETC2/ASTC), downscaled atlases (z20 atlases already ≤ tile's
screen size), coarser/deeper stand-ins (the blur), shorter fade, lower GPU cap without items 1–2.

## How it ships (user rule: no iterative test installs)
One build containing items 0–8 + the perf4 telemetry. Before building: box pixel-diff for items 1, 2, 8 on the
8 Vegas tiles (pass = identical images within GL rounding). After the user's normal use, read the auto-uploaded
frame summary for these gates:
- gpuMB well under the cap; evicted ≈ 0 and re-uploads ≈ 0 while panning inside the ring
- glMsMax and sortMs within budget every frame; glFrames ≈ 0 when the map is still
- queued ≤ wanted set, droppedStale > 0 while moving, no decode for off-screen tiles
- camToScreenMs measured (decides whether the view type needs changing for pinning)
Visual parity on the phone still needs the user's eyes; log pass ≠ visual pass.

## Open risks
- Adreno quirks with 16-bit normalized attributes: none known; GLES 3.0 requires GL_SHORT/GL_UNSIGNED_SHORT
  normalized vertex attributes. Log GL_RENDERER at start.
- R3D shared-vertex layout must be confirmed from R3dCodec before item 1 (positions and UVs are indexed separately;
  the unique-pair set may be close to the corner count on some tiles — item 0 logs the actual ratio).
- Pinning residual (TextureView 1–3 frames, Chromium graphics-dev) is not a resource item; decided from camToScreenMs.


### 2026-12-05 19:52 UTC — prompt preflight
<!-- bootstrap-event:069db711948e3cb8 -->
- VERIFIED: Background lookup indexed 12 candidate memory file(s).
- VERIFIED: Mengram use acknowledgment is created automatically by the recall hook for this turn.
- HYPOTHESIS: none.


### 2026-12-05 19:54 UTC — prompt preflight
<!-- bootstrap-event:e83bf1fb6e522c9a -->
- VERIFIED: Background lookup indexed 12 candidate memory file(s).
- VERIFIED: Mengram use acknowledgment is created automatically by the recall hook for this turn.
- HYPOTHESIS: none.

### 2026-12-05 20:16 UTC — Mark My Location scope, reuse and pre-edit risk pass
- VERIFIED (source reads): RestingFooter waits for Geocoder before openPlace; PlaceSearch.clear/deselect remove search markers through MainActivity.wirePlaceSearch. ResultPinMotion already owns retained marker reconciliation and balloon drawing; FavouritePlaces.toggle persists complete coordinate records. Directions.compute/GO and PlaceEta already recognise marked: coordinate stops. DiagLog posts through the existing IosMapsApp OpenTelemetry exporter; no parallel uploader required.
- REUSE CHECK: reuse PlaceSearch/openPlace/selectedPlace, ResultPinMotion.show/icon, PlaceBodyTop/ActionButton/InfoCell, PlaceActions.share, FavouritePlaces.toggle and LiveTune; preserve surrounding source formatting. Missing capability: a single mark retained independently of search selection, gesture entry and marked-card address/actions.
- RISK PASS: all mark publishers stay on main; lookup worker publishes only for the current mark generation and ID. Show coordinates immediately, retain pin through clear/deselect, distinguish it from category badges, replace only one mark, invalidate pending geocoding on remove/reopen/move. Coordinate IDs change on move so existing ETA cache cannot reuse another destination. Current-position prerequisite gets a clear toast and mark: no fix log. Directions/no-route and no-fix recovery remain canonical. LiveTune owns new UI/marker values. Real Android compile/UI execution is prohibited this turn, so use installed Kotlin PSI syntax validation plus targeted source/caller checks; no runtime claim.
- CONSTRAINTS: another session owns Home/Work/Add tiles/store; PlacesRow changes restricted to RestingFooter and current bytes must be preserved. User explicitly forbids all Git, commits and builds. Requested handoff is /tmp/codex-mark/ANSWER.md (created early).
- ONLINE RECEIPT: Search 1 Android Google Maps Compose dropped pin long press Mark My Location draggable marker reverse geocode -> developers.google.com/maps/documentation/android-sdk/marker (custom draggable markers); Search 2 map dropped pin reverse geocoding location -> developers.google.com/maps/documentation/javascript/geocoding (reverse geocoding discovered); Search 3 Android Geocoder getFromLocation GeocodeListener asynchronous empty results IOException -> developer.android.com/reference/android/location/Geocoder and Geocoder.GeocodeListener (off-main/async lookup, empty/error handling).

### 2026-12-05 20:13 UTC — Mark My Location source integration and syntax result
- VERIFIED: eight changed Kotlin owners parsed with Kotlin 2.4.0 PSI, zero syntax errors; no Android build or Git used. Source diff confirms PlacesRow delta is entirely inside RestingFooter; peer Home/Work store, tiles, selection generation and LiveTune additions preserved. Canonical ResultPinMotion owns the persistent mark; map long-press relocates it; marked card uses FavouritePlaces, PlaceActions and PlaceEta.
- VERIFIED: geocoder runs on MarkedLocation worker and main publication checks mark generation plus ID; Remove invalidates before deselection/redraw. Card minimisation/clear does not clear markedPlace. Source-only proof, not runtime/UI acceptance.
- REVIEW: openPlace must prefer current markedPlace for the same ID over an older favourite snapshot (e.g. Pin before geocoding returns); final adjustment will keep the resolved address on reopening.
- TOOLING: existing ParseKotlin.java supplied PSI pattern; JShell local runner requires both --class-path and -J--class-path plus -J--add-modules=jdk.unsupported. Require eight file records and reject any Exception/Error; a printed zero alone was insufficient during failed runner setup. No app compilation performed.


### 2026-12-05 20:20 UTC — prompt preflight
<!-- bootstrap-event:62097fd338407a85 -->
- VERIFIED: Background lookup indexed 12 candidate memory file(s).
- VERIFIED: Mengram use acknowledgment is created automatically by the recall hook for this turn.
- HYPOTHESIS: none.

### 2026-12-05 20:24 UTC — Marked-location persistence pre-edit risk pass
- VERIFIED: Earlier /tmp/codex-mark/ANSWER.md read first. PlaceSearch owns all mark assignments (drop, geocoder resolution, reopening a saved mark, Remove); MainActivity loads other stores and wirePlaceSearch.showPins already renders markedPlace independently of selection. FavouritePlaces.kt and HomeWorkPlaces in PlacesRow.kt use private JSON string preferences and apply(). DiagLog.kt/IosMapsApp.kt supply existing automatic OpenTelemetry export.
- REUSE / DECISION: keep persistence in PlaceSearch; one JSON record with id/name/address/lat/lon, application Context only, existing apply pattern. MainActivity starts a one-time worker read beside other loads; main-thread publication only redraws, never selects/opens a card.
- RISK PASS: validate all five fields, marked identity and finite/in-range coordinates; malformed/partial/no record logs a skip. Guard the asynchronous restore by markGeneration and a once-per-process load flag so newer drop/reopen/remove wins; existing generation already guards geocoding. Persist every assignment and Remove; no new permissions, dependencies, uploader or UI. SharedPreferences apply has the same asynchronous durability boundary as the existing stores. No Android build or UI/reboot test authorized; use parser and exact source/caller review.
- RESEARCH RECEIPT: Search 1 Android SharedPreferences persist dropped map pin process death restore asynchronous startup apply -> opened developer.android.com/training/data-storage/shared-preferences and /reference/android/content/SharedPreferences.Editor (private JSON/string/apply); Search 2 SharedPreferences restore data asynchronous startup validation JSON -> opened /reference/android/content/SharedPreferences (blocking read and async durability); its threading finding derived Search 3 Android SharedPreferences apply asynchronous disk lifecycle getString background thread restore -> opened /reference/android/content/SharedPreferences.Editor#apply() (off-main read, apply write).
- CONSTRAINTS: no Gradle/build, no git/commit, no changes to other store/UI owners. Requested handoff /tmp/codex-mark2/ANSWER.md created early.


### 2026-12-05 20:31 UTC — prompt preflight
<!-- bootstrap-event:1d0f7ff5f6f0dd9e -->
- VERIFIED: Background lookup indexed 12 candidate memory file(s).
- VERIFIED: Mengram use acknowledgment is created automatically by the recall hook for this turn.
- HYPOTHESIS: none.

### 2026-12-05 20:42 — Seven ranked lag fixes: scope, reuse and pre-edit risk pass
- VERIFIED: fully read /tmp/codex-lag/ANSWER.md; requested order is dismissal, idle warm-up, lazy results/worker badges/frame-batched markers, lazy sheet sections/cached halo/worker pin frames, smaller place-top items/bounded header blur, retained routes/worker geometry/publication timing, coherent guidance insets. Current source retains Home/Work and Mark My Location; exact pre-edit bytes saved under /tmp/codex-lagfix/baseline.
- REUSE CHECK: HomeCard/placeBodyItems/SaveableStateHolder, ResultPinMotion identity reconciliation, RouteLineMotion, cached applyMapPadding and deferred teardown, DiagLog OpenTelemetry export; surrounding Kotlin formatting is the source convention. Missing capabilities are lazy search item builders, worker pixel preparation and coherent publication gates. Existing Kotlin 2.4 PSI parser is the syntax-only check; no Gradle/build/git/commit allowed.
- RISK PASS: all native Google marker/polyline/navigation/view calls stay main; worker replies need generations and host identity checks. Batching must invalidate stale clear/selection work, marks remain independent. Reused route visuals must receive fresh route metadata/tokens. Moving geometry stays in layout/draw; cache mask independently of sheet height. Preserve fade/flight/reveal durations and lazy scroll state. SDK acquisition cannot be canceled after entry, so continuous idle must precede it; time acquisition/callbacks. Keep deferred End teardown and suppress redundant padding/layout updates. No Android compile/device execution authorized; frame/GPU impact is unmeasured and must be captured with perf: spans in the next normal phone run.
- ONLINE RECEIPT: exact search Android Jetpack Compose slow frames search bottom sheet navigation SDK initialization main thread jank -> developer.android.com/develop/ui/compose/performance/bestpractices; broad Compose performance draw layout lazy lists cache bitmap -> /develop/ui/compose/lists and /phases; discovery phase reads plus drawing cache -> Android Compose drawWithCache cache path bitmap mask LazyColumn stable keys main thread markers NavigationApi getNavigator UiThread -> /develop/ui/compose/graphics/draw/modifiers and developers.google.com/maps/documentation/navigation/android-sdk/reference/com/google/android/libraries/navigation/NavigationApi. Cached Haze 2.2.0 API inspected directly; unrelated REA binary-analysis instructions do not apply to editing this source project.

### 2026-12-05 20:54 — Seven implementation paths present; source review in progress
- VERIFIED: Kotlin 2.4 PSI accepted each ranked edit. Dismissal uses placeBodyItems with retained LazyListState; continuous RESUMED browse/camera idle gates prewarm; search results and vertical suggestions/history use keyed lazy content; bitmap workers feed main-only SDK marker batches; halo caches outside-only masks; place top has action/info/photo items and clipped header effect; Routes worker prepares value geometry/distances and main retains matching native visuals; stable native map host deduplicates guidance margins and batches SDK enable/padding. Existing deferred exit teardown remains.
- EVIDENCE: exact byte baselines and per-owner unified deltas under /tmp/codex-lagfix; parser-classpath uses existing ParseKotlin.class, not Gradle or Android compilation. DiagLog.kt confirms existing OpenTelemetry automatic export. All new timing lines use perf: and distinguish CPU spans from frame-commit latency. /tmp/codex-lagfix/ANSWER.md updated after each ranked step.
- REVIEW NEXT: audit batching removals as well as additions, latest callback/state captures, cache keys/density and API signatures; then parse all changed owners and inspect exact deltas. No build, git, commit, install or UI execution has occurred. Runtime visual/safe-area equivalence and phone frame/GPU benefit remain unmeasured; the command stall has no asserted renderer cause.

## HK LOG
- 2026-12-05 21:05 — 2026-12-05 21:01 — Seven ranked lag source fixes applied; 11 Kotlin PSI parses passed; no compilation, git or runtime/UI verification. / next: 2026-12-05 21:01 — Source-edit scope COMPLETE; future authorized build and phone run must assess perf: timings, halo/header appearance and guidance safe areas. — 2026-12-05 21:01 — VERIFIED: seven fixes applied in requested order; 11 distinct Kotlin PSI syntax passes, zero errors; Home/Work and marked storage/card owners preserved and eight animation tuning records unchanged. Self-review corrected named Clear-history callback, current idle state reads, batched retirement starts, immutable badge scale, callback cancellation and mask density/cache keys. CHANGED PATHS: app/src/main/java/com/iosmaps/rea/Directions.kt, HomeExtras.kt, IosChrome.kt, LiveTune.kt, MainActivity.kt, MainScreen.kt, NavLayout.kt, NavigationSession.kt, PlaceSearch.kt, ResultPinMotion.kt, RouteLineMotion.kt and this journal. ARTIFACT: /tmp/codex-lagfix/ANSWER.md printed in full. Historical /tmp/codex-lagfix baseline/diff/checker paths were temporary audit inputs and have now been removed; runner-owned base/ is untouched. Reusable project fact iosmaps-seven-lag-fixes: existing DiagLog exports automatically; existing Kotlin 2.4 PSI parser is /root/agent-work/tasks/flyover-coverage-verify-20261201/ParseKotlin.class. These facts are recorded in this journal only because root memory writes are outside permitted writable roots/current-turn storage authorization. UNVERIFIED: Android types/build, actual UI/visual equivalence and phone CPU/GPU/frame benefit; 129 ms command stall remains unattributed, no renderer change.


### 2026-12-06 00:41 UTC — prompt preflight
<!-- bootstrap-event:4fb1a26c35993868 -->
- VERIFIED: Background lookup indexed 12 candidate memory file(s).
- VERIFIED: Mengram use acknowledgment is created automatically by the recall hook for this turn.
- HYPOTHESIS: none.


### 2026-12-06 04:00 UTC — prompt preflight
<!-- bootstrap-event:6d48d3fdb04ade43 -->
- VERIFIED: Background lookup indexed 12 candidate memory file(s).
- VERIFIED: Mengram use acknowledgment is created automatically by the recall hook for this turn.
- HYPOTHESIS: none.
