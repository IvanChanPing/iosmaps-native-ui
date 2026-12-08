# iosmaps-native-ui — port journal

## CURRENT STATE / NEXT STEP (2026-12-07)
- GOAL: new PUBLIC GitHub repo (IvanChanPing/iosmaps-native-ui) = session 1's iosmaps-rea Compose UI
  (search, place card, directions, profile, home sheets) running on session 2's native renderer map
  (iosmaps-native-test renderer-core/android-demo). Turn-by-turn = session 2's native nav (IosNavView/NavEngine/NavVoice).
- USER DECISIONS (2026-12-07): nav = session 2 native nav; repo = PUBLIC GitHub; base = WAIT until session 2's build is green.
- USER 2026-12-07 (2nd msg, terse: "small layer on the native map that provides them / Do las / An base it on rea"). Read as:
  (a) the map layer (camera-to-latlng, projection, padding, pins, route lines, tap/camera callbacks) is built LAST;
  (b) build the repo starting from iosmaps-rea (the UI app) and swap its map host to the native renderer;
  (c) model the layer's behaviour on REA findings of iOS Maps/VectorKit (use the running retained REA sessions, never one-shot), NOT on Google Map API semantics.
  ORDER: 1 copy iosmaps-rea app -> 2 add renderer-core (green commit) -> 3 remove Nav SDK + wire native nav -> 4 map layer from REA (last) -> 5 build, secret scan, push.
- 2026-12-07 ~16:20 SLICE 1b APPLIED: Codex Sol 6.1 wrote an exact-snippet plan (/tmp/inu-codex2/plan.md, 109 edits, 2 new
  files: Slice1MapTypes.kt local LatLng/LatLngBounds/CameraPosition + CameraUpdate commands; NativeSlice1Map.kt camera
  adapter over NativeMapHost with once-only finish/cancel, layout-deferred requests, null GoogleMap seam for later slices).
  Applied by /tmp/inu-scripts/apply_plan.py (in-memory replay, each OLD unique, abort on mismatch) - all 103 edits + 6
  deletions clean. Reviewed by me: both new files, NativeMapHost touch hook (#104-106), lifecycle-runtime-compose 2.11.0
  VERIFIED on Google Maven. 30 TODO(slice N) markers. Keys/box address scans clean. CI run 47849451948 for 09cece8 = SUCCESS (compiles; not run on a device).
- 2026-12-07 ~16:45 SLICE 2a COMMITTED aed99d4: map/.../NativeMarkerLayer.java (new) + NativeMapHost addMarker/
  setMarkerClickListener, marker hit-test before map tap, layer invalidated in onCameraPublished.
  DECISION (verified by reading code): pins are a Canvas View above NativeMapView and below NavMapOverlay, NOT NavGlLayer,
  because NativeMapView has ONE NavGlLayer DrawList (gpu.nav.submit) that NavMapOverlay.publishNavigation replaces wholesale,
  NavGlLayer.Marker has no alpha/free rotation, and NativeMapView is final (no subclass merge) -> GL route would need
  renderer-core edits. Same pattern as NavMapOverlay's own Canvas mode (NAV_GL_LAYER=0). Known limit: pins may trail
  the GL map by <=1 frame while panning (UNVERIFIED on device). Info window = flag + log only; iOS selected-pin title
  look not yet read from REA (OPEN ITEM).
- SLICE 2b IN PROGRESS: Codex Sol 6.1 planning app-side port (brief /tmp/inu-codex3/brief.txt -> /tmp/inu-codex3/plan.md,
  rc in /tmp/inu-codex3/rc); CI run 47851636609 for aed99d4 = SUCCESS (compiles; not run on a device). Then: apply_plan.py dry run -> review -> --write ->
  gh-commit-files.sh -> CI.
- 2026-12-07 ~15:35 SLICE 2b APPLIED: Codex plan /tmp/inu-codex3/plan.md (40 edits, all OLD unique, dry run + write OK).
  ResultPinMotion now takes NativeSlice1Map and uses NativeMarkerLayer.Marker + Bitmap caches (immutable copies);
  favourites + Home/Work markers wired again; marker click via NativeSlice1Map.setOnMarkerClickListener (host discards the
  Boolean; no Google default camera-jump/info-window). Still guarded: route time labels (slice 3), POI taps, browse
  my-location dot. Reviewed by me (full diff). Committed 79d60f2; CI run 47855630610 = SUCCESS (compiles; not run on a device). NEXT: slice 3 (route lines + labels).
- 2026-12-07 ~15:50 SLICE 3a (map side): NativeMarkerLayer gains Polyline (setPoints per reveal frame, ARGB colour, px width,
  round caps/joins, zIndex+insertion order, visible, clickable, tag, remove); every polyline draws BELOW every marker
  (Google semantics); host.addPolyline + setPolylineClickListener; tap order = marker, then clickable polyline (half width
  + touch slop, topmost), then map tap. Slice 3b (app): Codex plan /tmp/inu-codex4/plan.md -> RouteLineMotion Track +
  drawRoutes + selection + polyline click + route time labels on native markers.
  3a committed 6451a7a, CI run 47857006493 = SUCCESS (compile only).
- 2026-12-07 ~16:00 SLICE 3b APPLIED (Codex plan /tmp/inu-codex4/plan.md, 28 edits, dry run + write OK, full diff reviewed):
  RouteVisual/RouteLineMotion.Track use NativeMarkerLayer.Polyline (setPoints {lat,lng} per reveal frame); drawRoutes
  creates casing (hidden, z2, #004DE9) + stroke (clickable, z1, #9CC9F5, tag=index) on the host; polyline click via
  NativeSlice1Map.setOnPolylineClickListener (moved out of the dead Google map setup into onCreate); route time labels are
  native markers with immutable Bitmap icons; LatLng.toGoogle deleted; every TODO(slice 3) resolved. Remaining guards:
  slice 2 POI taps + browse location dot, slice 4 modes/styles/glass, slice 5 nav. Committed d1e56b8 (CI pending at write time).
- 2026-12-07 ~16:10 USER: "Turn back on was already buil / If you could por it in" = turn-by-turn already exists in the
  native app -> port it now (slice 5 moved ahead of slice 4).
- SLICE 5a (map side, NativeMapHost): hosts the native IosNavView (GONE, setGlassMap) and mirrors MapActivity 1:1:
  startNavigation(lat,lng,name,steps) = NavSession.start + attachLive (setDroppedPin(null), enterNavMap unless steps,
  navView.startLive(s, overlay)); resumeRunningNavigation(); savedTrip/clearSavedTrip; isNavigating;
  closeNavigationSettingsForBack; setNavigationInsets; NavigationEndListener(destLat,destLng,destName | NaN/null demo);
  end = navView.stop + leaveNavMap + fade out. VERIFIED HAZARD: NavMapOverlay has ONE onCamera slot; IosNavView.startLive
  sets it to compass::invalidate and detachSession (called only from start/stop/release/startLive) nulls it -> host would
  lose camera events + pin redraw. Fix: reinstallCameraHook() after startLive/stop/release installs combined
  (onCameraPublished + compass found by content description "Compass").
  OPEN (5c): NavService notification PendingIntent targets MapActivity.class (renderer-core NavService.java:194) -> tapping
  the trip notification opens the native DEMO activity, not this app. Needs a fix that keeps renderer-core byte-identical.
  SLICE 5b (app): Codex plan /tmp/inu-codex5/plan.md -> GO starts native trip, safety alert + permissions, browse chrome
  hidden while navigating, End -> place card, resume on create, back, insets.
  5a committed 03136ac (CI 47860952889 SUCCESS); pins hidden in nav 095a098 (CI 47861129527 SUCCESS) per user
  "Pins disappear in nav" (marker layer GONE during trip incl. resume; hit tests ignore it while hidden).
- 2026-12-07 ~16:25 SLICE 5b APPLIED (Codex plan /tmp/inu-codex5/plan.md: 41 edits + 2 new + 2 deleted, dry run + write OK,
  full MainActivity diff reviewed). GO -> Drive-only gate (Walk/Cycle and multi-stop show a toast, no silent Drive) ->
  place-ID resolve on a worker if no coords -> one-time 'Getting There Safely' (same text + prefs key safetyAck, app glass
  PillDialog) -> location (+33 notifications, non-blocking) -> NativeMapHost.startNavigation. Avoid tolls/highways copied
  to the native prefs keys. Browse chrome placed off-screen + semantics cleared while navigating; Back closes nav settings
  else ends the trip (old app behaviour). End -> Directions.close + PlaceSearch.openPlace(destination). Resume: live
  session re-attaches on create; process-death 'Resume Route to X' banner from savedTrip. NavigationSession.kt + NavLayout.kt
  DELETED; Google nav deps still in build files (slice 6). Host gained endNavigation() + 5-int setNavigationInsets.
  KNOWN GAPS (Codex table, plan.md L1277): native nav is drive-only/single destination, recomputes its own route (not the
  previewed alternative), no forced night mode, notification tap still opens MapActivity (5c).
  Committed b130566; CI run 47865126516 = SUCCESS (compile only; not run on a device). NavLayout.kt/NavigationSession.kt
  confirmed deleted on GitHub (contents API 404). NEXT: 5c notification target, then slice 4 (modes/styles/glass),
  slice 2 leftovers (POI taps, browse location dot), slice 6 (drop Google deps).
- 2026-12-07 ~16:45 USER: "It should definitely match the route you picked" + "The other things should be on a later list".
  -> later items moved to docs/FIX_LATER.md (not being worked on). VERIFIED CAUSE of mismatch: Directions previews =
  Google Routes API computeRoutes (Directions.kt:396); native trip = NavRoute.fetch -> AppleDirections (iOS directions.arpc)
  fetched fresh on the first GPS fix (NavSession.onLocation LOCATING -> requestRoute). Two providers -> different routes.
  SLICE 5d map side: new public map/.../NativeRoutes.java (fetchDrive -> Option{seconds,meters,name,label,points,steps,
  hidden NavRoute}, main-thread callback); NavSession.startWithRoutes(ctx,lat,lng,name,steps,routes) installs routes[0]
  (= picked) + alternates at once, preRouted flag makes the first fix guide on it (no fetch); NativeMapHost.startNavigation(
  lat,lng,name,steps,routes,picked). RENDERER-CORE NOW DIVERGES from upstream iosmaps-native-test: NavSession.java only
  (startWithRoutes + preRouted + one onLocation branch). Slice 5d app side: Codex plan /tmp/inu-codex6/plan.md. 5d map side committed bcd12c1, CI 47881826527 SUCCESS.
- 2026-12-07 ~17:00 USER: "the blue line drawn in the Directions card should seamlessly transition to the blue nav line".
  NativeMapHost.attachLive now fades the preview layer (pins + preview lines) 1->0 over 450 ms IOS_EASE_IN_OUT (iOS
  ModeTransitionController 0.45 s, REA) over the nav GL line drawn underneath, then GONE; setTappable(false) from start;
  End restores alpha 1 + VISIBLE + tappable. With the 5d app side (picked route handed over) the geometries are identical.
- 2026-12-07 ~17:00 USER: "Defer more work" (screenshot: session 89% used, context 79%) -> hand Codex more of the work
  (planning, reviews, diff checks); Claude only applies via script, spot-checks, commits. NEXT: when /tmp/inu-codex6/rc
  appears: apply_plan.py dry run -> --write -> ask Codex to review the applied diff -> gh-commit -> CI.
  NEXT: then slice 2 (pins via
  NavGlLayer markers).
- 2026-12-07 ~15:45 CI 47837617424 (7dbc572) GREEN: NativeMapHost compiles in :map.
  USER: "a lot of that work was already done in the native app, right?" -> DECISION: maximise reuse of the native app's own
  pieces; slices 2-3 draw pins/preview routes through NavGlLayer DrawList / NavMapOverlay (not new renderers), slice 5 =
  IosNavView + NavSession as-is. Native app already has: gestures+zoom/tilt/glide tweens, NavMapOverlay (live route,
  alternate-route tap, dropped pin, car, follow camera, northUp, live-route overview), IosNavView/NavSession, NavGlLayer
  markers/lines, Map/3D/Flyover/Satellite modes, projection + setNavCamera. NOT present (why NativeMapHost exists): generic
  animate/fit with callbacks, 4-edge padding, move-start/idle events, many tagged markers, preview-route collections.
- 2026-12-07 ~15:30 SLICE 1a: map/src/main/java/com/iosmaps/renderer/demo/NativeMapHost.java (public FrameLayout in the
  renderer package; owns NativeMapView + NavMapOverlay + TileStore). Camera in Google units (zoom level, tilt deg, bearing
  deg cw), padded target, moveCamera, animateCamera (iOS EaseInEaseOut 0.42,0,0.58,1; default duration iOS
  clamp(1300*|dpos|,0.2,1)s), cancel on touch, fitBounds (north-up flat, margin, deferred until layout), toScreen/fromScreen/
  visibleBounds, setMapPadding, move-start(reason)/move/idle(120 ms) events, long-press, tap; touches observed only.
  REA VERIFIED: easeInEaseOut/easeOut names via dyld-cache GOT read; control points via Apple docs JSON
  (memory reference_ios_camera_animation_rea_2026_12_07). Compile-only target: CI :map. NEXT (slice 1b): :app depends on
  :map, delete :app flyover dupes + Google Flyover overlay files, swap MainActivity's camera/projection/padding/listeners.
- 2026-12-07 ~14:50 USER: "use scripts and let codex do easy work" (memory feedback_iosmaps_native_ui_scripts_and_codex).
  Codex Sol 6.1 wrote docs/GOOGLE_API_INVENTORY.md (c5b58dd): every Google op -> call sites, native equivalent/gap, slice
  function ranges. Key facts: NavMapOverlay owns NativeMapView camera/touch/tap slots (forwards camera via setOnCamera);
  the layer therefore observes touches from a wrapping FrameLayout (non-consuming) and listens via overlay.setOnCamera.
  Do NOT delete the shared com.iosmaps.rea.flyover helpers wholesale (native code uses them) — only rea's overlay/view +
  :app's duplicate copies (identical FQCNs exist in :map).
  REA (VectorKit session 12063, requests-route.jsonl) queued 14:52: durationToAnimateToMapRegion 0x1b6af3830,
  setMapRegion 0x1b6af3c28, _animateToPosition 0x1b6a7816c, setCenterCoordinate..animationStyle 0x1b6a736e4,
  EaseInOut 0x1b6a79d9c, EaseOut 0x1b6a6d3c0 -> evidence/inu-*.json (bg watch brtgz66b5).
  NEXT: read those 6 -> write slice-1 NativeMapHost (map/src/main/java/com/iosmaps/renderer/demo) with iOS timing.
- 2026-12-07 ~14:20 USER CHOICE: map layer is built NOW with the swap (not last), REA-based, one feature group per
  GitHub commit, app buildable after each. CI 47828671316 (0d48d0a) green, srcDir warning gone.
  LAYER DESIGN (from reading NativeMapView.java in full, 932 lines, 9c90543):
  * Native camera = centerX/centerY in z12 tile units (0..4096, Web Mercator), zoom (unit = 512*zoom px per tile unit),
    pitch rad (0..60deg), bearing rad. VERIFIED helpers: worldX/worldY/latOf/lngOf (static), screenToLatLng,
    latLngToScreen (NavProjection), metersPerPixel, setNavCamera(lat,lng,zoom,bearing,pitch,yFrac) [instant, stops motion],
    zoomValue(), bearingRad(), pitch(), centerLat/Lng(), setMode(MODE_MAP/3D/FLYOVER/SATELLITE), listeners: setTapListener,
    setLongPressListener, setUserTouchListener, setCameraListener (fires every publishFrame), setNavDrawList.
    MOST ARE PACKAGE-PRIVATE -> layer lives in package com.iosmaps.renderer.demo inside :map's own map/src/main/java
    (renderer-core stays byte-identical).
  * Zoom mapping: Google level Z <-> native zoom = density * 2^(Z-13) (native world 2^21*zoom px; Google 256*2^Z*density px;
    matches code comment z21 = 256*density).
  * MainActivity Google-map surface (grep 14:15): ~100 call sites / ~40 fns: camera (cameraPosition, moveCamera,
    animateCamera newLatLngZoom/newLatLngBounds/newCameraPosition + CancelableCallback, followMyLocation, minZoomLevel),
    projection (toScreenLocation, visibleRegion), markers (favourites, home/work, result pins, route labels), polylines
    (routes, clickable, zIndex, tag), padding, snapshot (glass), mapType/style/traffic/buildings/colorScheme, listeners
    (move-started+reason, move, idle, marker/poi/polyline click, long click, map loaded), NavigationView + Navigator.
  * SLICES (riskiest first): 1 camera+projection+padding+listeners; 2 pins/markers; 3 route polylines+labels;
    4 modes (map/3D/flyover/satellite) + chrome; 5 nav = IosNavView/NavSession; 6 delete Google deps + rea flyover files.
    Each slice: REA lookup for iOS behaviour (running sessions: Maps UI 41912 rea-maps-ui, VectorKit 12063, nav voice 17034).
- 2026-12-07 ~14:05 CI run 47827165374 (22b8cfa) GREEN: :map:assembleDebug + :app:assembleRelease, artifact
  iosmaps-native-ui-apk 40,255,551 B. Renderer .kt compiled (warning cites AppleFlyoverSource.kt:671 -> kotlin set works).
  Session-1 uncommitted code compiled too. Follow-up: srcDir() deprecated -> `directories +=` (AGP's own warning).
  WORKFLOW (user): every edit is committed ON GITHUB via ~/.claude/tools/gh-edit/gh-commit-files.sh (first: 1e5244c).
  APK still = iOSMapsREA on Google map (step 3 not started). NEXT: step 3 — delete rea Flyover files, swap Google map +
  Nav SDK for :map NativeMapView/IosNavView in MainActivity/MainScreen, add :map dependency to :app.
- 2026-12-07 ~13:45 USER: "Native app has flyover" -> DECISION: Flyover comes from the native renderer only. Step 3 deletes
  rea's Google-map Flyover: app/.../FlyoverTileOverlay.kt, FlyoverOverlayView.kt and app/.../rea/flyover/ (4 files; this also
  removes the duplicate-class clash with :map). Users today: MainActivity.kt, CrashTrace.kt, IosMapsApp.kt (grep 13:45).
  Native Flyover = NativeMapView mode switch (upstream MapActivity buttons Map/3D/Flyover/Satellite, LiveFlyover.kt) -> wire
  the UI's map-mode tiles to that. IosMapsApp's FlyoverRules.refreshOnce stays (resolves to :map's copy, which the native
  renderer reads in MapActivity:137).
- 2026-12-07 ~13:40 CI run 47825707140 (4cb2b06) FAILED at configuration: ClassCastException at map/build.gradle.kts:33
  (`sourceSets.getByName("main"){}` typed as OLD com.android.build.gradle.api.AndroidLibrarySourceSet; AGP 9.2 container
  holds com.android.build.api.dsl.AndroidLibrarySourceSet — VERIFIED via javap on gradle-api-9.2.0.jar). FIX 22b8cfa:
  extensions.configure<com.android.build.api.dsl.LibraryExtension>{ sourceSets.named("main"){ java+kotlin+assets srcDir,
  manifest.srcFile } } (kotlin set needed: built-in Kotlin compiles .kt only from it — developer.android.com/build/
  migrate-to-built-in-kotlin). Pushed; CI watch = bg task b7l32daca. NEXT: read its result.
- 2026-12-07 ~13:20 REPO LIVE: https://github.com/IvanChanPing/iosmaps-native-ui (PUBLIC), first commit 4cb2b06 pushed
  (no Claude trailer). USER: "use newest from session 1 and 2" -> re-imported session-1 WORKING TREE (5cecfd0 + its
  uncommitted edits + new BlurPreferences/NativePhotoBackdrop/PlaceHeaderBackdrop/drawable-nodpi; excluded .validation*,
  diagnostics/, docs/ios-reference/, backups, apks) and renderer-core @ 9c90543. USER DECISIONS: SF font committed with
  NOTICE-FONT.md "replace later"; box address injected at build time (IOSMAPS_DIAG_HOST, blank = all uploaders off;
  re-apply via `SCRUB_HOST=<host> python3 -I tools/scrub_diag_host.py` after every app/ re-import); build on GitHub
  Actions (.github/workflows/build.yml, :map:assembleDebug + :app:assembleRelease). applicationId = com.iosmaps.nativeui
  (standalone). CI signs with runner debug key (no update-over yet; add keystore secret later).
  NEXT: read first CI result (bg watch -> /tmp/inu-ci-watch.log); then step 3 (drop rea flyover dupes + Google map/Nav SDK,
  host :map NativeMapView + IosNavView in MainScreen), step 4 map layer from REA.
- 2026-12-07 ~13:05 STEP 1+2 DONE (files only, not built, not committed): git init (branch main) in this folder;
  iosmaps-rea a5fb7aa imported via git archive minus backups/ and *.apk; renderer-core @ 1bc6866 imported byte-identical;
  new :map library module (map/build.gradle.kts + map/src/main/AndroidManifest.xml) reads renderer sources in place,
  no launcher; root build.gradle.kts += com.android.library; settings += :map; local.properties = sdk.dir only (gitignored).
  CONFLICTS FOUND (step 3 work): com.iosmaps.rea.flyover.{AppleFlyoverSource,FlyoverRules,HwAtlasDecoder,R3dCodec} exist in
  BOTH modules (AppleFlyoverSource/HwAtlasDecoder diverged) -> plan: drop rea's copies + Google-map FlyoverTileOverlay/
  FlyoverOverlayView, use :map's; NavService notification opens upstream MapActivity; RendererApp's DiagLog.init must move
  into IosMapsApp.
  BLOCKERS -> asked user: (a) app/src/main/res/font/sf_ui_original.ttf = Apple SFUI.ttf from iOS (redistribution) in a public
  repo; (b) box address hardcoded in 8 rea files/58 hits (renderer-core already has it in 3 files, already public);
  (c) local build unsafe: ~1 GB RAM free + another session's Gradle daemon (pid 50824) -> prefer GitHub Actions build.
- STATUS (superseded): waiting. Session 2 (session_01MDqRVU4ZD5BBYZtiRwxTPk) was asked to message this session
  (porting session = session_01MDqRVRqboEB2EJPFVbo12z) when renderer-core builds green.
- NEXT: when green -> copy renderer-core at that commit + iosmaps-rea app UI into this folder, write MapHost adapter, build.

## Sources (VERIFIED 2026-12-07)
- UI source: worktree /mnt/HC_Volume_105518598/agent-work/worktrees/iosmaps-android-5zer-splat-shading
  (branch claude/5zer-splat-shading, a5fb7aa; repo projects/iosmaps-rea/android), pkg com.iosmaps.rea, ~15.9k lines Kotlin/Compose.
- Map source: worktree /mnt/HC_Volume_105518598/agent-work/worktrees/iosmaps-nav-screens (github IvanChanPing/iosmaps-native-test,
  branch claude/nav-screens, HEAD 5233451 at check), renderer-core/android-demo, pkg com.iosmaps.renderer.demo, Java.
  SUPERSEDED 12:45 UTC (msg from session 2): the protobuf error came from a plain-javac check without Gradle deps, NOT a real break.
  CI (build-native-test-apk.yml): last GREEN = 67c0901 (run 47821230166) and 5eabd13. 71af1b5 failed (missing GLES30 import);
  fix 1bc6866, CI run 47822909038 in progress; session 2 will message the green hash. Base = that hash (fallback 67c0901).

## Coupling map (VERIFIED by grep 2026-12-07)
- Google map calls live almost entirely in MainActivity.kt: cameraPosition x14, animateCamera x7, projection x4,
  moveCamera x3, mapType x3, addMarker x3, addPolyline x2, isTrafficEnabled, setPadding, setMapStyle, uiSettings,
  listeners (camera move/start/idle, marker/poi/polyline click, long-click). Also MainScreen.setPadding,
  ResultPinMotion.addMarker, FlyoverTileOverlay/FlyoverOverlayView projection+cameraPosition, NavigationSession (Nav SDK).
- Nav SDK files (NavigationSession, NavLayout, layoutcustomization imports) get DROPPED -> replaced by native IosNavView.
- NativeMapView public API today: zoomAt, resetCamera, save/restoreCamera, refreshVisible, pitch(), mode()/setMode,
  setAppleColors, setResourceLoading, setTileStore, setRenderErrorListener. MISSING for the port: lat/lng camera move/animate,
  projection (latlng<->screen), padding, markers/pins, polylines, tap/long-press/camera listeners -> must be added as a MapHost adapter.

## Public-repo hazards
- iosmaps-rea local.properties holds MAPS_API_KEY (AIza...) -> never commit local.properties; .gitignore it; scan for AIza before push.
- Strip Claude co-author trailer before push (github rule).

- 2026-12-07 slice 5d app side: Drive previews from NativeRoutes; GO passes the picked option set+index to NativeMapHost.startNavigation. Codex static review OK (/tmp/inu-codex7/review.md). Compile via CI only; on-device UNVERIFIED.
- 2026-12-07 20:05 resume: CI run 47886717368 for 5886840 = SUCCESS (compile only). All user-requested items done (native nav port, pins hidden in nav, picked route driven, preview->nav line fade). Everything left is in docs/FIX_LATER.md; waiting for the user to pick the next item.
- 2026-12-07 tile 403 ROOT CAUSE: NativeTileClient kept "?flags=..." on the tile URL; Apple Fastly route (Chicago DNS) 403s every flagged tileset, iOS sends a plain URL with the query moved into Maps-Tile-Style. Fixed in renderer-core NativeTileClient (now diverges from upstream). Box probes /tmp/tileprobe/*.py.
- 2026-12-07 item 10 browse blue location dot (Codex plan /tmp/inu-codex8/plan.md, 15 edits): native marker from ios_puck_circle.png, hidden while navigating. Item 9 POI taps BLOCKED: renderer has no label hit-test or place IDs; taps only logged ("map tap unresolved poi"). Compile via CI only.
- 2026-12-07 item 2 (map modes): Codex plan /tmp/inu-codex9/plan.md applied; Explore/Driving/Transit -> native MODE_MAP, Satellite -> MODE_SATELLITE via NativeMapHost.setMapMode; traffic/labels/hybrid/night = logged no-ops. Compile via CI pending; phone UNVERIFIED.
- 2026-12-07 23:2x item 2b: 3D button now switches native modes — Map<->3D (vector buildings) and Satellite<->Flyover (live photo-3D); 3D state kept across Map/Satellite switches; old camera-only applyPitch removed. Compile via CI; phone UNVERIFIED.
- 2026-12-07 23:4x pulled test-app main 3f02fff renderer-core into renderer-core (3-way vs base 9c90543): 15 files taken as-is, NativeTileClient merged clean (keeps local plain-URL fix), GroundRaster.java added. Local NavSession/NativeMapHost edits untouched.
- 2026-12-07 23:3x USER 'Always use same key': fixed keystore /root/.config/keystores/iosmaps-native-ui.keystore (SHA-256 07:39:CF:38...E6:3C, alias androiddebugkey/android), repo secret INU_DEBUG_KEYSTORE_BASE64, CI restores to RUNNER_TEMP + INU_DEBUG_KEYSTORE_FILE; gradle debug signingConfig reads it. One last uninstall needed.
- 2026-12-08 ~04:00 PIN ANCHORING core (Codex plan /tmp/inu-codex11/plan.md, analysis /tmp/inu-codex10/plan.md): browse pins, preview lines and blue dot now drawn inside the map's GL frame (NavGlLayer browse channel, same scene/matrix/viewport as map), taps hit-tested against the drawn frame; NativeMarkerLayer API unchanged. Steps 5 (ground disc) and 6 (surface height) deferred. 66 edits / 7 files. Compile via CI; phone UNVERIFIED.
- 2026-12-08 USER CONFIRMED on phone: pin/blue-dot anchoring fix 71cc2de "Works". Deferred: plan steps 5 (ground disc) and 6 (surface height).
- 2026-12-08 BLUE DOT GROUND DISC (user request; Codex plan /tmp/inu-codex12/plan.md = step 5): browse location dot is now a GROUND_DISC quad projected corner-by-corner through the map frame matrix (lies flat, rotates with map, perspective-correct). Pins stay upright. 21 edits / 3 files. Compile via CI; phone UNVERIFIED. iOS reference look for tilted puck NOT verified (no REA/memory evidence).
- 2026-12-08 USER CONFIRMED on phone: blue dot ground disc 1f3d7d3 works. Remaining from pin plan: step 6 (surface height). Next important item: #4 notification tap target.
- 2026-12-08 DOT BEHIND BUILDINGS (user request; Codex plan /tmp/inu-codex13/plan.md): browse channel gets the nav occlusion gate (zoom>15, same lift); the browse location ground disc carries occluded artwork (circle #719DDF, alpha 0.6, live hooks as nav puck) drawn via the existing 3-pass building-stencil test. Pins unchanged (always on top). Look reuses iOS nav occluded-puck style from REA; iOS browse-dot occluded style NOT separately verified. 23 edits / 5 files. CI compile; phone UNVERIFIED.

## 2026-12-08 address search
- VERIFIED: search = Google Places API (New) (PlaceSearch.kt), key read from manifest meta-data com.google.android.geo.API_KEY <- local.properties MAPS_API_KEY (app/build.gradle.kts:32). local.properties here has no MAPS_API_KEY and build.yml passes none, so CI APKs have an empty key -> every autocomplete/searchText fails.
- Key exists in iosmaps-blur-test / applemaps-nav local.properties; reusing it was blocked by the permission classifier -> waiting on user OK.
- NEXT: user picks (a) add that key as repo secret + build.yml env + gradle reads env, or (b) Apple forward geocode.
- 2026-12-08 DECISION (user): "Search should use iOS" -> Apple dispatcher.arpc search/autocomplete/lookup verified live (memory reference_apple_search_autocomplete_dispatcher_2026_12_08). Codex plan running /tmp/inu-codex14 -> apply with /tmp/inu-scripts/apply_fileplan.py, commit, CI build. REA follow-up: photos/ratings/hours/place-card components.
- 2026-12-08 682497e Apple search built (run 48050883968 green, fixed key 0739cf38) and served; phone UNVERIFIED. NEXT: user tests search; then REA for photos/ratings/hours.
- 2026-12-08 VERIFIED: Apple autocomplete ADDRESS centre is approximate ("1024 Gates Ave" -73.93195 vs SEARCH -73.92256 = user screenshot pin off). Fix: AppleSearch.exactAddress (SEARCH "main, secondary", first result) used by pickSuggestion + Directions.addStop; fallback rough centre.
- 2026-12-08 user asked: Google tints selected building red; does iOS? Codex REA check running /tmp/inu-codex15 (VectorKit session 12063). Apple lookup for 1024 Gates has ENTITY.buildingId 198400403573833792 (verified).
- 2026-12-08 sim run: iosmaps-rea-macos dfaf752 testH_BuildingHighlight (Gates Ave, ESB 350 5th/20 W 34th, Starbucks Reserve) flat+3D via sim-maps-full.yml; Codex REA building-highlight check /tmp/inu-codex15 still running.
- 2026-12-08 user recordings: screen-record start reloads tiles (VERIFIED NativeMapView.java:87 setPreserveEGLContextOnPause(false)); also zoom-out blanks, top wedge, flat dot, grey circles, sparse street level. Codex diagnosis+plan /tmp/inu-codex16.

- 2026-12-08 Codex 15 (building highlight, /tmp/inu-codex15/answer.md): iOS default styles give NO selection tint — selected vs ordinary building queries (attr 65538) resolve to the same BuildingFootprint style in all 3 STYL variants; only Maps.app caller of setSelectedBuildingFeatureIds is route-destination (_enhancedPlacement.buildingIds). Source-derived (27.2 binaries), not observed; sim run 48055825489 screenshots pending to confirm visually.

- 2026-12-08 Applied Codex 16 plan (/tmp/inu-codex16/plan.md, 22 edits/7 files): preserve EGL context on pause; coarsest z-4 coverage tier requested first + exempt from speculative idle/pressure hold (still admission-bounded) + pinned; GPU prepares ancestors before exact; lifecycle/context/coverage logs routed via app OTel. Not changed (no proof): blue dot size, grey circles (touch spots vs result badges). Sim 48055825489 viewed: iOS 3D light shows NO building tint for Gates / 20 W 34th (ESB) — only pin + dot.

- 2026-12-08 Diag build of 43da934: run 48061211461 success, signer 0739cf38, served iosmaps-native-ui-43da934-diag.apk. NEXT: after user test, read diaglog (mapLifecycle/mapContextCreated/coverageDemand/coverageReady/view) from Loki to confirm no context recreate on recording consent + coarse-first coverage.

- 2026-12-08 Compared test-app main bf263cd vs ours: 22 commits after our import base 3f02fff, none in ours (our renderer files == 3f02fff except our own edits; GlPerfHint/TileLod/baseline-prof missing). Overlap with our 43da934: test 006e428 (z-2/z-4 prefetch without idle/low-mem hold + pinned ancestors), d265139 (z-4 ring), 5e4b8b9 (edge ring normal priority), 4866a2e/c47af5a/d8dba6e (one-level whole-view swap + crossfade) cover the same zoom-out blanks more fully. Test app still has setPreserveEGLContextOnPause(false). Test OOM fix 865020b needs onTrimMemory forwarded (test does it in MapActivity; our MainActivity does not). Proposed: 3-way merge all 22, keep our EGL+lifecycle logs, drop our coverage-tier edit in favour of theirs. Awaiting user.

- 2026-12-08 Merged test-app main bf263cd (22 commits after 3f02fff) into renderer-core via 3-way (base 3f02fff, ours 898f278 = pre-43da934, theirs bf263cd): 10 files clean, NativeGpuRenderer 1 conflict (onDrawFrame -> GlPerfHint wrapper + drawFrameBody; kept PickRequest line). Dropped our 43da934 coverage-tier edits in favour of test 006e428/d265139/5e4b8b9/4866a2e/c47af5a/d8dba6e. Re-applied plan blocks 0,8,9,11,12 (EGL preserve, mapContextCreated trace, gl->trace, view-line diagnostics). Wired onTrimMemory: MainActivity -> NativeSlice1Map -> NativeMapHost -> TileStore+NativeMapView (test MapActivity filter). Not ported: baseline-prof.txt + profileinstaller (test app module only). javac: only classpath noise.

- 2026-12-08 Merge build 2323d29 run 48065906262 done (see output above in session); served iosmaps-native-ui-2323d29-diag.apk if HTTP 200. NEXT: user tests recording start + zoom-out + 3D; read diaglog.

- 2026-12-08 Pulled test-app main bf263cd..7046941 (12 commits: FrameDiag, stencil single-pass, per-zoom sort, GPU bench off, 60/90/120 Hz, grey-road/building all-or-none, label depth ring). 3-way merge: 9 files clean; NativeGpuRenderer 3 conflicts resolved (kept our surfaceGeneration/publishHits/PickRequest/nav HitFrame code + their TESTAPP_GPU_BENCH gate, counter reset, FrameDiag NAV/GLASS laps); renderer CHANGELOG took theirs. New FrameDiag.java + verify_stencil_once.cpp. Ported refresh-rate pin as NativeMapHost.applyRefreshRate called from MainActivity.onCreate, hook NATIVE_UI_HZ default 120. NEXT: diag CI build, serve, user tests smoothness.
- 2026-12-08 User: 90 Hz max for battery, only 90 or 60. NATIVE_UI_HZ default 90, NativeMapHost clamps >60->90 else 60.
