# Changelog

- 2026-12-08 UTC — The map now runs at 90 Hz at most (instead of 120) to save battery; it can also be set to 60 Hz.

- 2026-12-08 UTC — Brought in the test app's newest map work: smoother frames (see-through shapes drawn in one step, less re-sorting while pinching, no hidden graphics speed test at start), the map now runs at the screen's full 120 Hz instead of 60, grey road surfaces and building shapes now show everywhere or nowhere (no more hard line across a tilted map), and the map now logs how each slow frame spent its time.

- 2026-12-08 UTC — Brought in the test app's latest map updates: fewer memory crashes (the flat map no longer keeps 3D data, and the map frees memory when the phone runs low), zoom-out now shows one complete blurrier view and fades to the sharp one instead of tiles popping in one by one, a ring of tiles around the view loads early so panning and zooming out leave fewer gaps, tilted 3D loads far areas at lower detail with buildings from zoom 15 rising in at the edge, faster tile loading, and smoother frames. The fix that keeps the map loaded when you start a screen recording stays.

- 2026-12-08 UTC — Map loading fixes: starting a screen recording (or any short pause) no longer wipes the map and reloads it. When you zoom out, a blurry overview of the new area now loads first instead of leaving blank patches while street detail loads. The map also logs what it is loading so these gaps can be measured.

- 2026-12-08 UTC — Fixed: picking an address from the search suggestions dropped the pin in the wrong spot (up to a few blocks away). The app now looks up the exact building before showing the pin; this also applies to Add Stop.

- 2026-12-08 UTC — Search now uses Apple's (iOS Maps) place search instead of Google's, so it works without a Google key: typing suggestions (addresses, businesses, "Search Nearby"), full search, Search Here, and Add Stop. Place cards show name, address, category, phone and website; photos, ratings and hours are hidden for now.

- 2026-12-07 UTC — The app now draws its map with the native iOS-tile map instead of Google's. Moving, zooming, fitting results and the camera buttons go through the new map layer. Pins, route lines, map styles and turn-by-turn are switched off for now and come back in the next steps. The old Google-based Flyover layer is gone (the native map has its own Flyover).

- 2026-12-07 UTC — New repo iosmaps-native-ui: the iOSMapsREA app's screens (newest version incl. station Departures and unfinished header/blur work) plus the native iOS-tile map from iosmaps-native-test (9c90543) as a separate map module. Installs as its own app next to the original. Still shows Google's map for now; the native map is wired in next. Logging is off in public builds.

- 2026-12-07 UTC — Source only (not built yet): train and subway stations now show iOS-style Departures on their place card (one box per line with its coloured badge, "Downtown to … Now, 6 min" with a live signal, or "Service resumes …"), plus who provides the times. Tapping a departure opens the line with its upcoming trains (On-time / Delays) and any service alerts; the alerts open a full Advisories list.

- 2026-12-06 UTC — (APK iosmaps-rea-searchfade-753993c2.apk) Tapping the search bar now fades smoothly from Home/Work/Places to the suggestions, instead of switching in one jump.

- 2026-12-06 UTC — (APK iosmaps-rea-homework2-937cb214.apk) The round Done buttons now show their check mark (it showed as a dot), and the Suggested Places in search are loaded ahead of time so they no longer pop in and push Recents down after you tap the search bar.

- 2026-12-06 UTC — Home, Work and Add now work like iOS (APK iosmaps-rea-homework-967f7f7d.apk, sha256 967f7f7d). Tapping them opens a "Set up Home" / "Set up Work" / "Add Pin" sheet with a search box; picking a place for Home or Work shows a Details page (label, address, type) before saving. A saved Home or Work tile turns cyan (Home) or brown (Work), shows the drive time, opens directions when tapped, and a long press offers Edit Details (with Refine Location on the Map) or Unpin. Saved Home and Work also show as round badges on the map.

- 2026-12-06 UTC — Source only (not built yet): Map Modes opens faster (its pictures are loaded ahead of time); Look Around loads faster (all six photo pieces download at once); the blank space under the photos on a half-open place card is fixed.

- 2026-12-06 19:40 UTC — Compiled and delivered header release with16dp blur, header hit target, native body sizing and phase2 blur options. APK SHA256 9dd4157a9396a86e3e14224244b649e340a69729254b3fbd28b2fe4eac81dab6,51130789bytes; <DIAG_HOST>/trackers/static/iosmaps-rea-header-9dd4157a9396.apk. Parent evidence7af674: build2359 exit0, BUILD SUCCESSFUL3m14s, all148input checksums match, package com.iosmaps.rea min26target36, signer eeb79952331b990758e4345fe3413406059468286132d30701ac32ad2cf31cf7, HTTPS200 full byte match. Build contract updated to direct Compose BOM2026.11.01 and compileSDK37.2. Device UI acceptance and COUI jitter remain unverified; remaining six alternatives incomplete.


- 2026-12-06 19:15 UTC — Source only: reduced shared place header blur radius from 24dp to 16dp in LiveTune.kt. One-line delta, Kotlin PSI parse and whitespace checks passed in parent evidence; no compile or APK for this adjustment. COUI scroll jitter diagnosis and runtime correction remain incomplete.

- 2026-12-06 UTC — Place card header now looks like iOS: a white frosted area instead of a see-through bar, with no hard bottom edge (it fades softly into the list), plain white when the list is at the top, and the title stays dark over photos. APK iosmaps-rea-header.apk (sha256 e84c88c1).

- 2026-12-06 UTC — Less lag: closing a place card fades the card already on screen instead of building a copy; opening search lays the list out once at its final size; the card shadow is only saved once the card stops moving; the header blur is off while the header is solid; the home list waits for the header size at startup; opening search no longer fires twice. APK iosmaps-rea-lagfix2.apk (sha256 d1b8da75).

- 2026-12-06 UTC — Fixed a crash in the search results list (it could crash when results or suggestions changed while showing). APK iosmaps-rea-crashfix.apk (sha256 c57e4642).

- 2026-12-06 UTC — The profile sheet now slides up from the bottom and the map darkens behind it, like iOS; Places, Reports, Offline Maps and Preferences each slide up as their own sheet. Preferences now has the full iOS list: Walking, Cycling and Transit options plus Maps Settings and Enable Notifications links. Transit choices change transit routes; the walking/cycling options are saved but do not change routes yet. APK iosmaps-rea-profile.apk (sha256 fed0b7ce).

- 2026-12-05 UTC — Smoother app: closing a place card, search results, scrolling the sheet, opening a place, Directions and GO/End now do less work while things move (only visible rows are built, map pins are added a few per frame, route lines are reused, the card shadow is not redrawn from scratch every frame). Places Home/Work/Add tiles work, and Mark My Location keeps its pin after closing the app or restarting the phone. APK iosmaps-rea-lagfix.apk (sha256 58f90e4d).

- 2026-12-05 UTC — Batch of iOS look changes: place card header stays white until you scroll; "Share My Location", "Mark My Location" and "Terms" at the bottom of the resting sheet; Pin and "Claim This Place" buttons at the bottom of place cards; iOS search chips (Restaurants, Fast Food, Gas Stations, Lunch) with typed letters shown bold in suggestions; "Search The Way You Talk" tip and Suggested Places nearby when you tap search; a "More" tile that opens a photo grid; soft shadow along the top of the card; Directions now opens over the place card instead of hiding it; a new profile sheet (Places, Reports, Offline Maps, Preferences with default travel mode and avoid tolls/highways, plus Appearance). APK iosmaps-rea-iosbatch.apk (sha256 1a86ec6e).

- 2026-12-05 UTC — Search results refresh by themselves for the area on screen when you finish moving the map; the 'Search here' button only shows while you pan. APK iosmaps-rea-searcharea.apk (sha256 c0c75fd9).

- 2026-12-05 UTC — Results no longer refresh by themselves when you move the map; a 'Search here' button appears only after you pan, and tapping it searches the area on screen. APK iosmaps-rea-searcharea.apk (sha256 d4abd011).

- 2026-12-05 UTC — After a search, moving the map now refreshes the results for the area you are looking at, and a 'Search here' button appears above the sheet while you pan. The map and sheet stay where you put them. APK iosmaps-rea-searcharea.apk (sha256 c0c75fd9).

- 2026-12-05 UTC — Closing a place you opened from search now goes back to your results with the sheet lowered to the search bar, so the map is visible and you can pull the results back up. APK iosmaps-rea-searchback.apk (sha256 46de7173).

- 2026-12-05 UTC — Resting search sheet like iOS: 'Places' round tiles (Home, Work, your favourites, Add) then Your Guides; Recents only after tapping the field. Home/Work can be set from the tiles. Place X now goes back to the search results it came from (home if the place was opened directly). Fixed: tapping a gold star or a Places tile now opens the place card. APK iosmaps-rea-places.apk (sha256 3bff87fc).

- 2026-12-05 UTC — Place card header like iOS: when fully open a big title + 'Category · Area ›' line appears under Share/X; the pinned header is a see-through blur the card scrolls behind (Haze 2.2.0), with a white title while photos pass under it; businesses get the 4th 'Order' button. LiveTune switches for each. APK iosmaps-rea-header.apk (sha256 d53109ea).

- 2026-12-05 UTC — Place card Directions button shows the driving time (e.g. '5 min') once it is known, like iOS; one Routes API request per opened place (cached). LiveTune.directionsEta. APK iosmaps-rea-eta.apk (sha256 5a00ee91).

- 2026-12-05 UTC — Place card: 'Accepts' info cell with the Apple Pay logo when Apple lists Apple Pay (iOS ribbon); sections now follow the iOS order (About, Ratings, Good to Know, Also at This Location, then Hours and Details). LiveTune.acceptsCell / iosSectionOrder. APK iosmaps-rea-accepts.apk (sha256 3433ac91).

- 2026-12-05 UTC — White place-card tiles (reviews, ratings box, Also at This Location) use iOS-size rounded corners (26dp, measured from the iOS sim screenshot; LiveTune.tileCorner). APK iosmaps-rea-tiles.apk (sha256 7a71db7e).

- 2026-12-05 UTC — Place card: section tiles now solid white (iOS sim screens); Distance cell shows the iOS route glyph; rating cell shows Apple "N Ratings" with thumbs-up % when Apple has an Overall rating (Google stars otherwise). Map: every favourite place gets a gold star badge; tapping it opens the place card. All behind LiveTune switches. APK iosmaps-rea-favstar.apk (sha256 8f0dc35d).
- 2026-12-05 UTC — Home card bottom corners now match the top corners at every height, as in the iOS 26 simulator screenshots (02_main, 13_place_ggbridge_expanded). Equal corners keep Android on the fast rounded clip/shadow path at every drag position. LiveTune.homeCardRoundBottom (false = old square/shrinking bottom). APK iosmaps-rea-roundcard.apk (sha256 caf0a859).
- 2026-12-05 UTC — Codex lag list (item 7, from user trace 2026-12-05 07:56): in-sheet place body lazy (only visible sections composed); home-card geometry read in layout/draw instead of composition; fewer per-recomposition allocations (hours Regex compiled once + remembered, distance cell remembered, search rows derived only when lists change, glyph keyword lists hoisted); map scale bar uses one long-lived effect and draws its bar in layout/draw; tapping a search-result pin no longer also runs the SDK default camera move/info window (listener returns true). Icon pre-prepare parked until a trace names the uploaded icons. APK iosmaps-rea-codex7.apk (sha256 2fe9703b). Phone effect unverified.
- 2026-12-04 19:45 UTC — (1) Reverted the 17:45 'card values in layout/draw' change (98c9cea): in the user's 19:27 recording a swipe moved the card state 336->40 dp (Loki DBG/drag) and the side buttons followed, but the sheet itself stayed full size (video 2.0-4.7 s) - card back to .height(visibleHeight.dp). (2) Far place fly is now a real flight: van Wijk & Nuij 2003 zoom-out/pan/zoom-in path ported from MapLibre flyTo (camera.ts 4.7.0; curve 1.42, speed 1.2, CSS ease), driven by a TimeAnimator + moveCamera per frame; >50 km only, duration clamped 0.9-6 s (LiveTune.placeFlyArc/ArcMinKm/Curve/Speed/MinMs/MaxMs); cancels on finger gesture or if another animation moves the camera; onCameraIdle work skipped while flying; logs 'camera flight ...' start/end/cancel. Bushwick->London Bridge: zooms out to ~z4 mid-Atlantic. APK iosmaps-rea-flyto.apk.
- 2026-12-04 19:39 UTC — Removed the DBG one-shot method sampler (search/fly/Look Around). Evidence: in the 18:17 London Bridge test its 'Sampling Profiler' thread froze all app threads 698x (+0.23..+3.7 s), and in the user's 19:27 recording the search close (card settle Small at 19:27:36.453) ran inside the sampler window 19:27:34.554-37.074 -> close drawn in 2 frames. The user's own system trace (no sampler) shows 1639 frames, 8 >16.7 ms. Also: picking a search suggestion now flies the camera once (PlaceSearch.onResultsShown gains flyCamera; pickSuggestion passes false, select() flies) instead of two 900 ms animateCamera calls 4 ms apart. APK iosmaps-rea-nosampler.apk (sha256 4cf2aa56).
- 2026-12-04 17:45 UTC — Sheet lag (zero-dropped-frames item 1): method traces showed HomeCardFrame/HomeCard recomposing every frame while the card moved (~194 ms of a 2.5 s sample) because the card height/progress were read in composition. All frame-varying card values (height, float inset, nav lift, bottom safe padding, consumed insets, headroom, corner radii, glass fill) are now lambdas read only in layout or the layer/draw phase (liveCardSurface/liveBottomPadding/liveHeight/liveBottomInsets); composition only sees showContent (derivedStateOf, flips once). Look unchanged by design; remeasure while the card's size changes remains. Accessibility semantics walks (~400-500 ms/sample) run because an accessibility service is on — not changed. APK iosmaps-rea-cardlag.apk (sha256 d6b7acc3).
- 2026-12-04 17:33 UTC — Search-result map pins: unselected results are now small 23dp category markers (white ring, red fill, white glyph from placeGlyph: tram/fork-knife/fuel/pin), only the selected place grows into the big balloon (existing grow+sway). User: pins "too big / wrong icon" (59-unit balloon was used for every result; reference collapsed size 23/59). LiveTune.resultMarkerDp. Transit style (17:12) logs styleOk=true but user screenshot shows no visible change — open. APK iosmaps-rea-pins.apk.
- 2026-12-04 17:12 UTC — Public Transport mode now changes the map (was identical to Explore): JSON style greys roads, hides businesses, forces transit lines (weight 2.5) + stations visible (MainActivity TRANSIT_RULES). Search badge 30 -> 25dp (iOS close-up ratio 0.47 x row pitch, LiveTune.searchBadgeDp) and glyph per place type (station/transit -> tram, food -> fork-knife, gas -> fuel; iOS draws the category icon, REA _SearchResultTableViewCell getDefaultImage 0x10075a988). DBG: one method sample on the first far-place fly (placefly lag: 28/100 janky, max 225 ms). APK iosmaps-rea-transit.apk.
- 2026-12-04 14:44 UTC — Map Modes: selected button (picture + its own blue border) now shrinks together by 4.5dp over 200 ms (user: no extra ring, border shrinks with the button). DBG/search-trace: first 2 search opens per process record a 2.5 s ART method sample (3 ms interval) auto-uploaded via Outbox, to find the ~18 ms FrameMetrics draw phase behind search-open jank (Loki: 22-24 janky of ~125 frames, p95 56-76 ms). APK iosmaps-rea-ringshrink.apk.
- 2026-12-04 14:33 UTC — In-sheet place card (placeInSheet mode = same sheet): replaced the slide-over with a content crossfade inside the sheet (place header/body fade in 250 ms; on close a copy of the place content fades out 200 ms over the restored search content). LiveTune.placeSwapFade/placeSwapInMs/placeSwapOutMs; the separate-card mode keeps its own slide. Map Modes selected-tile inset now animates (tween 200 ms, LiveTune.modeTileInsetMs). APK iosmaps-rea-cardfade.apk.
- 2026-12-04 14:26 UTC — Map Modes tile selection matched to frame-by-frame of the user's iOS video: 2dp blue ring on the tile frame with the selected picture inset 4.5dp inside it (LiveTune.modeTileSelInset); unselected pictures fill the frame; dark-mode hairline white 15%. Instant (no animation), per REA _updateBorder. APK iosmaps-rea-cardslide2.apk.
- 2026-12-04 14:22 UTC — Place card present/dismiss now animates (user video: Recents <-> BADABOOM swapped in one frame). iOS (REA Maps.app ContainerTransitionManager 0x100148c58 + block 0x100778ff4) presents the place card as its own UIKit sheet and hides the search card (setContaineesHidden), dismiss slides it away over the restored search card. Ported as a card slide-up on present (450 ms) and a slide-down overlay on close (350 ms); flag LiveTune.iosPlaceSheetSlide (false = old instant swap). Durations are tunable, UIKit curve not read. Also Map Modes tile: iOS instant 2pt blue border / hairline (MapViewModeGridButtonView._updateBorder), LiveTune.iosModeTileBorder. APK iosmaps-rea-cardslide.apk.
- 2026-12-04 14:25 UTC — Dark mode for search / Map Modes / place card chrome (user iOS 26 dark screenshots): grey fills now follow MapsAppearance.night — row/chip groups (ExtrasProvisional.groupColor 0x14767680 -> 0x2E767680 dark), circle buttons, search field, search X and add tile (ChromeGlass.circleFill 0x1F767680 -> 0x3D767680 dark), Directions groups, photo placeholders, Map Modes Traffic/Labels box; white rings on circle buttons and mode tiles drop to 12-15% in dark. Dark values matched by eye to the screenshots. Files: IosChrome.kt, HomeExtras.kt, MainScreen.kt, Directions.kt.
- 2026-12-04 14:15 UTC — Search close: the search body (Find Nearby chips + Recents) stays on screen while the keyboard drops and the card lowers, instead of popping to the home list the instant search ends (user: "pill should not pop away when search closes"). New MainScreen SearchCloseHold flag set in collapse(), cleared when that collapse animation ends or a new search cancels it. A/B result (Loki 14:02-14:05): search-open lag is the same with chips on or off (prev look 16 jank/max 85 ms; iOS look 13/73, 4/72, 12/56); chips compose 1.0-1.8 ms vs Recents 4.5-6.7 ms -> chips are not the cause. File: MainScreen.kt.
- 2026-12-04 14:10 UTC — Search pull-up lag A/B (user: "search pull up anim seems laggier than before"). Loki data: today 10-11 janky frames, max 107-144 ms in the first 1.5 s after "search focused" vs 1-3 frames, max 37-64 ms on 12-02; compose suggestions 13-16 ms per open. Cause not proven. Added a runtime "Search look" switch in the profile Appearance menu (persists ios_search_look; flips LiveTune.iosSearchLook without a rebuild) and per-part compose timings (searchChips / searchRecents / searchNearbyOld) so both looks can be compared from phone logs. Files: MapsAppearance.kt, HomeExtras.kt.
- 2026-12-04 08:10 UTC — Place photos: tap a loaded photo to open a black full-screen viewer (new PhotoViewer.kt): swipe between photos, pinch 1-5x / double-tap 2.5x zoom, pan while zoomed, X closes; pager snap tween(300). Search (behind LiveTune.iosSearchLook, default on; false = previous look): Find Nearby shown as capsule chips with coloured glyphs above Recents; suggestion/result rows get 30dp round badges (grey query, orange place) with white glyphs. Chip/badge colours matched by eye to the user's iOS screenshots. Files: PhotoViewer.kt (new), IosChrome.kt, HomeExtras.kt, PlaceSearch.kt, LiveTune.kt. Phone look unverified.
- 2026-12-04 07:45 UTC — Ratings & Reviews like the iOS screenshot: "Open Yelp" link beside the title (rating attribution web URL), rating-source logo image in the rating tile, review cards show a round reviewer avatar, star rating above grey "Name · Last month", and open the vendor review on tap. Parser now reads Apple review rating{score,maxScore}, reviewer.image.photoVersion, reviewTime (s since 2001-01-01) and viewReviewActionUrl, plus attribution attributionUrls/logoUrls (contract read from the live maps.apple.com page for Townhouse Diner). Small cached https image loader with DiagLog on failure. Files: ApplePlaceModels.kt, ApplePlaceClient.kt, ApplePlaceCard.kt. Phone look unverified.
- 2026-12-04 07:20 UTC — Place card pass 2 (user iOS 26 screenshots): sections sit on the card with no white boxes (LiveTune.platterBoxes=false); Hours = "Hours" title, Open/Closed left + today's hours right, "Normal Hours" + chevron folds the week, hours right-aligned; rating tile = source on top, stars over "3.8 (148)"; review/rating/chip/related tiles use a light tile fill. Dark mode: place-card text, muted text, lines, icon circles and tiles now follow MapsAppearance.night (were fixed light colours). Look Around open/close back to 380/320 ms expo-out by default; LiveTune.lookAroundIosTiming=true selects the iOS 0.45 s easeInEaseOut. Files: ApplePlaceCard.kt, LiveTune.kt, LookAroundViewer.kt. Phone look unverified.
- 2026-12-04 07:30 UTC — Place card / Map Modes / Look Around values from iOS 24B156 via REA (MapsUI extracted with ipsw 3.1.758; Maps.app): place header name = Title3 Bold 20 (was 17 Semibold), category line = Footnote Semibold 13 (MUPlaceHeaderView); section titles ("About", "Ratings & Reviews") = Title3 Semibold 20 (was 24 Bold; _MUPlaceSectionHeaderFont); Map Modes tile corner 10 (MapViewModeGridButtonView setCornerRadius:10, was 12); Look Around enter/exit 450 ms ease-in-out (LookAroundContainerViewController animateToModeTransition: CATransaction 0.45 s EaseInEaseOut, was 380/320 ms expo-out; panorama fling easing unchanged); Look Around Done pill corner 22 (LookAroundFloatingButtons fixedRadius 22). Not ported yet: title growth x(1+0.4*expansion), platter corner (= UIKit _UITableViewDefaultSectionCornerRadiusForTraitCollection, not read), row/text colour getters (REA returned no source mapping). Files: IosChrome.kt, ApplePlaceCard.kt, LiveTune.kt, LookAroundViewer.kt. Phone look unverified.
- 2026-12-04 04:38 UTC — Nav entry fade-in: on GO the turn card and bottom ETA sheet/buttons now fade in over 450 ms (ease-in-out) instead of popping in. Value from iOS Maps 24B156 via REA: ModeTransitionController.transitionDuration = 0.45 s, alpha 0 -> 1. Knob LiveTune.navEnterFadeMs (0 = off). Files: NavLayout.kt, LiveTune.kt. Compile-only; phone look unverified.
- 2026-12-04 04:50 UTC — Nav entry changed from fade to SLIDE (user): turn card slides down from the top, ETA sheet + buttons slide up from the bottom, 450 ms ease-in-out (LiveTune.navEnterFadeMs). NavLayout.kt. Compile-only.
- 2026-12-04 05:25 UTC — Map Modes tiles use the real iOS artwork (Maps.app Assets.car mswitch-explore/driving/transit light+dark @3x, xxhdpi), light/dark by appearance, cropped to the square tile. Satellite keeps the drawn stand-in: its decoded copy is corrupt below an LZFSE block seam. IosChrome.kt + 6 PNGs. Compile-only.
- 2026-12-04 06:20 UTC — Satellite Map Modes tile: recreated from real iOS satellite imagery (gspe11 style 7 v10491, z18, rotated -32 deg, cropped 486x342) since the Assets.car copy decodes corrupt. drawable-xxhdpi/mswitch_satellite.png + IosChrome modeArt. Compile-only.
- 2026-12-01 03:25 Same-screen navigation (user: GO must not open a new screen, the map reorients into nav like Google Maps). The home map is now the Navigation SDK NavigationView (browse = nav UI off); GO starts the trip on the same map: iOS chrome hides, SDK nav UI turns on in place, guidance swings to the tilted follow camera, End (SDK bottom control) / Back / Close returns to browse + Directions. Loading/error/route-review is a bottom sheet over the live map (NavOverlay.kt). NavActivity removed. Only documented SDK APIs (setNavigationUiEnabled, followMyLocation(TILTED), showRouteOverview, setCustomControl). Files: MainActivity.kt, NavigationSession.kt, Directions.kt, NavOverlay.kt (new), AndroidManifest.xml, IosChrome.kt (comment). Build OK, signer eeb79952...1cf7 (unchanged). Device/UI NOT tested.

- 2026-11-30 01:54 [C7/B04] Cancel keyboard-delayed close on newer search, selection, Directions open or direct/nested user drag. Keep the 350 ms IME fallback and Foundation drag/fling ownership; generation check prevents stale settle. MainScreen.kt/HomeCardNestedScroll.kt; syntax checks passed, real IME/race/gesture acceptance pending.

- 2026-11-30 01:51 [C6b/B05] Keep HomeCard composed but unplaced and noninteractive through Directions exit; gate drag/nested-scroll/search input and clear hidden semantics. Disable outgoing Directions actions, scrolling, stop gestures and text focus. MainScreen.kt/Directions.kt; syntax/diff checks passed, real touch/IME/TalkBack acceptance pending.

- 2026-11-30 01:48 [C6a/B05] Capture Directions presentation before close clears logical state; retain route rows, status, modes, stops and suggestions through AnimatedVisibility exit, then release. Directions.kt/MainScreen.kt; two-file syntax checks passed. B05 input gating and real UI acceptance still pending.

- 2026-11-30 01:46 [C5/B12] Retain per-route casing/stroke and converted points; alternative selection restyles only the old/new route and preserves the camera when selected geometry fits the current padded viewport. New results/close release prior lines. MainActivity.kt; syntax/diff checks only, runtime performance and camera acceptance pending.

- 2026-11-30 01:44 [C4/B03] Reject obsolete weather successes and failures with a main-thread generation guard; destruction invalidates queued replies. Preserve the 5 km refresh threshold and worker fetch. Kotlin syntax and diff checks passed; Android compilation and runtime acceptance remain pending. Undo with the exact C4 commit revert.

- 2026-11-30 01:39 [C3/B02] Read cached user position for place distances, Directions and Look Around; seed off-main and observe passive foreground fixes with epoch/order guards. Recenter remains unchanged. Syntax-only validation; no APK build/install. Revert exact C3 commit.

- Removes the building-hiding map style (reverts 8b21813 + 32b31fb), so non-satellite modes apply only the labels-off rule and building footprints show again.

- Starts navigation on the same map screen using Google's built-in nav UI, and Back returns to the browse map without reloading it.

- Flyover vegetation splats now use Apple's per-tile alpha shading and back-to-front sorting, and are combined with the mesh in linear light through offscreen targets (the debug log line now includes splatSorts).

- Flyover splats are now sorted one height layer at a time, and layers across tiles are ordered with a port of iOS's plane-partition sortBucket, so trees and other splats blend in the same order as on iOS.

- Replaces the DiagLog HTTP uploader with OpenTelemetry log export, adds ACRA crash reports, WorkManager, the IosMapsApp application class, a BuildConfig.DIAG switch (-PiosmapsDiag=false) and LiveTune settings for AppTrace/MethodTrace, and bumps compileSdk to 37.

- Adds non-blocking per-pass GPU timing (gpuMs/gpuMsMax/gpuTimed) to Flyover frame logs, switches mesh and splat draws to upload-time VAOs, and adds HIDE_GOOGLE_BASE=2 to keep Google's base map hidden while Flyover draws.
- Flyover overlay renders hardware-decoded YUV atlases, fills missing tiles from finer child tiles before using a coarser parent, and logs stand-in and hole counts per frame.

- Flyover keeps decoded tiles in an LRU warm RAM tier capped by WARM_BUDGET_MB, defaults atlas colour to BT.601 limited and decoding to software (both switchable live), logs CPU/thermal/battery and warm-tier stats, rewinds buffers before GPU upload, and avoids dividing by zero when FADE_MS is 0.

- Flyover sets its warm-cache and GPU memory caps from the phone's RAM, drops cached tiles when memory runs low or the app is hidden, loads tiles from the screen centre outward, holds back fine tiles until the camera stops moving, and logs per-tile load timings.

- Flyover keeps an LRU pool of idle hardware HEVC decoders set up for their atlas size (live HW_POOL_MAX, freed on trimMemory/lowMemory), pre-renders the next finer zoom level under the centre tiles (live ZOOMIN_TILES), and logs pool hits/reconfigs, zoom-in readiness, and app PSS/graphics/native memory.
- Adds Apple-style place card sections (About, Hours, Address, Good to Know, Reserve/Order, Reviews, Airport, Also here) under place details, loaded on a background thread, with layout values in LiveTune.

- Adds a "Ratings" box listing Apple's per-category thumbs-up percentages and rating counts, places the place-card sections on a #F2F2F2 backdrop with 20dp side margins, and adds LiveTune settings for the backdrop colour, side margin, row title size and row padding.

- Removes the light-grey backdrop behind the Apple place card sections, so the white boxes sit directly on the card glass.

- Flyover now loads each view tile's ancestors up to STANDIN_UP levels as stand-ins, queued after the view tiles and kept from eviction, to cover holes while zooming; set the live STANDIN_LOAD switch to 0 to restore the old parent-only behaviour, and standInLoad/standInReady/standInUp are now logged.

- Adds an idle disk preload (IDLE_PRELOAD) and pre-render displacement of far GPU tiles (PRE_DISPLACE), plus summary stats for want-to-queue time, idle progress and hardware-decoder surface use.

- Adds a disk cache for decoded Flyover meshes so reopened tiles skip R3D decoding, with an on/off switch, a 300 MB size cap and hit/miss stats.

- Turns HW_SURFACE decoding off for 10 minutes after a native crash and uploads the tombstone to imelog once per crash, clears the Flyover disk caches when Flyover is switched off, and logs surfBlocked and mesh-vs-raw cache sizes.

- Flyover mesh cache format is now v2: vertex floats and splats are zlib-compressed, reads are bounds-checked, and v1 files are rebuilt instead of skipped by preload.

- 2026-12-03 19:43 Port richer Apple place-card sections and category ratings from e05601f into codex/google-flyover-order; preserve Google actions/photos and existing map/Flyover behavior; syntax/resources checked only, no APK/UI validation.

- 2026-12-03 20:38 Add at most three bounded Apple place lookup stage summaries through existing OTel DiagLog to diagnose phone no-match despite successful Sunrise/Sunset host lookup. Matching/UI unchanged; syntax checked, no APK compiled and missing-data cause unresolved.

- 2026-12-03 20:55 Google SDK card now reuses canonical web full-search data directly and exposes loading/Apple-only Retry. Release build and real compiled Sunrise/Sunset data checks pass; APK773f47d6 verified/served, phone UI untested. Generated APK excluded from Git (>1MB).

- Nav entry now fades in the turn card and bottom ETA sheet over 450 ms (ease-in-out) on GO; set LiveTune.navEnterFadeMs to 0 to disable it

- Nav entry slides instead of fading: the turn card comes down from the top and the ETA sheet and buttons come up from the bottom over 450 ms with ease-in-out (LiveTune.navEnterFadeMs; 0 turns it off).

- Map Modes Explore, Driving and Transit tiles show the real iOS artwork in light and dark; Satellite keeps the drawn stand-in.

- Satellite Map Modes tile now shows artwork rebuilt from real iOS satellite imagery (gspe11 style 7, z18, rotated -32°, 486x342) in place of the drawn stand-in.

- Place header name is now Title3 Bold 20 with a Footnote Semibold 13 category line, section titles are Title3 Semibold 20, Map Modes tiles use a 10 corner radius, Look Around enter/exit runs 450 ms ease-in-out, and the Done pill uses a 22 corner radius, all from iOS 24B156 via REA.

- Remove the white boxes from place-card sections (LiveTune.platterBoxes=false), redo the Hours section (Open/Closed with today's hours, a "Normal Hours" fold, right-aligned times) and the rating tile (stars above "3.8 (148)"), use a light tile fill on review, rating, chip and action tiles, and make place-card colours follow dark mode.

- Ratings & Reviews now shows an "Open Yelp" link, the rating-source logo, and review cards with avatar, stars, relative date and tap-to-open vendor review

- Add a full-screen place photo viewer (swipe, pinch/double-tap zoom, pan, close) and an iOS 26 search look with Find Nearby chips and coloured result badges, switchable with LiveTune.iosSearchLook.

- Adds a "Search look" toggle to the profile Appearance menu (persisted as ios_search_look) and per-part compose timings (searchChips, searchRecents, searchNearbyOld) to A/B the search pull-up lag.

- Grey fills and rings in search, Map Modes, Directions and the place card now follow dark mode, and the search body stays visible while search closes.

- Place card now slides up on present (450 ms) and slides down on dismiss (350 ms) instead of swapping instantly (LiveTune.iosPlaceSheetSlide; durations tunable). Map Modes tiles show an instant 2pt blue border when selected and a hairline when not (LiveTune.iosModeTileBorder).

- Map Modes tile selection now matches iOS: the selected picture sits 4.5dp inside a 2dp blue ring with no animation, unselected pictures fill the tile, and the dark-mode hairline is 15% white.

- In-sheet place card now crossfades its content inside the sheet (fade in 250 ms, copy fades out 200 ms on close; LiveTune.placeSwapFade/placeSwapInMs/placeSwapOutMs), and the Map Modes selected-tile inset animates over 200 ms (LiveTune.modeTileInsetMs).

- Map Modes selected button (picture and its blue border) now shrinks together by 4.5dp over 200 ms, and the first 2 search opens per process record an auto-uploaded 2.5 s method sample to diagnose search-open jank (APK iosmaps-rea-ringshrink.apk).

- Public Transport mode now has its own transit-focused map style. Search result badges are 25dp and show a tram, fork-and-knife or fuel icon by place type, and the first far-place fly records a debug method trace.

- Search-result map pins: unselected results are now small 23dp category markers (white ring, red fill, white glyph for tram/fork-knife/fuel/pin), and only the selected place grows into the full balloon (LiveTune.resultMarkerDp).

- Home card no longer recomposes every frame while the sheet moves: its changing values are read in layout and draw. The card looks the same.

- Removes the debug method sampler that froze the app during search close, and makes picking a search suggestion fly the camera once instead of twice.

- Fly to places over 50 km away along a zoom-out/pan/zoom-in arc (0.9–6 s, tunable in LiveTune, cancelled by a finger gesture or another camera animation), and restore the home card's direct height binding so the sheet resizes on swipe again.

- Far place flights zoom out until the whole route fits on screen (LiveTune placeFlyFitRoute/FitMargin/PanStart/PanEnd), and search results use iOS POI badges (rail, metro, tram, bus, fuel, restaurant, cafe, hotel, parking, generic).

- Adds temporary JankStats dropped-frame capture with UI-state tags, iosmaps:flightFrame/cameraMove trace sections and Compose runtime tracing, turns the main-thread Looper printer off by default (LiveTune.mainMsgLog), and closes the keyboard and drops the sheet to half height when search results arrive (LiveTune.searchResultsDetent); not yet tested on a phone.

- Adds app/src/main/baseline-prof.txt with HSPL wildcard rules for the app's own packages so ART AOT-compiles them; on sideloaded installs it applies only after background dexopt or a forced speed-profile compile (not yet tested on a phone).

- Adds an ADPF CPU performance hint (PerfHint.kt, LiveTune.adpfHint) that starts in onResume and stops in onPause, and moves Look Around face download and decode onto a single background-priority thread.

- Close search from the place-card X, add an iOS-style clear button to the search field, use a simple outline on the home card, and skip the duplicate ADPF session when debug.hwui.use_hint_manager=true

- Makes the place card body lazy, reads home-card geometry in layout/draw, cuts per-recomposition allocations (AM/PM Regex compiled once, distance cell and search rows remembered), gives the scale bar one long-lived effect, and stops search-pin taps from also running the SDK's default camera move and info window.

- Home card bottom corners now match the top corners at every height, as in iOS 26 (LiveTune.homeCardRoundBottom, false = old look).

- Place card section tiles are now solid white, the Distance cell shows the iOS route glyph, the rating cell shows Apple "N Ratings" with thumbs-up % when available, and favourite places get a tappable gold star on the map, all behind LiveTune switches.

- Place-card white tiles (reviews, ratings box, Also at This Location) now use 26dp iOS-size rounded corners via LiveTune.tileCorner.

- Place card shows an 'Accepts' cell with the Apple Pay logo when Apple lists Apple Pay, and sections now follow the iOS order (About, Ratings, Good to Know, Also at This Location, then Hours and Details).

- Place card Directions button shows the driving time (e.g. "5 min") once known, using one cached Routes request per opened place (LiveTune.directionsEta).

- Place card header now matches iOS: large title with a "Category · Area ›" line when fully open, a see-through blurred pinned header (Haze 2.2.0) whose title turns white over photos, and an Order button for businesses, each with its own LiveTune switch.

- Resting search sheet shows iOS-style Places tiles (Home, Work, favourites, Add) and Your Guides; Recents appear only after tapping the field, place X returns to the previous results, and gold stars and Places tiles now open the place card.

- Closing a place opened from search now returns to your results with the sheet lowered to the search bar, so the map shows and you can pull the results back up.

- After a search, moving the map refreshes the results for the area on screen, and a "Search here" button appears while you pan; the map and sheet stay where you left them.

- Results no longer refresh on their own when you move the map; a Search here button appears after you pan, and tapping it searches the area on screen.

- Search results refresh by themselves for the area on screen when you finish moving the map; the 'Search here' button only shows while you pan.

- Adds iOS-style Pin/Claim This Place buttons, US search chips with Suggested Places, a resting-sheet footer, a More photo grid, Directions over the place card, and a profile sheet whose route preferences set Directions' default mode and avoids.

- Adds the missing Dec 5-6 CHANGELOG entries for the Home/Work/Add setup flow, header blur and filled buttons, lag and crash fixes, the profile sheet and release APK builds.

- Records in the Home/Work add spec that the debug Kotlin compile passed (MapView resolves via Navigation SDK 8.1.0) and imports `async` in LookAroundViewer.

- Round Done buttons show their check mark again, and Suggested Places load ahead of time so they no longer push Recents down when you open search.

- Tapping the search bar now fades smoothly from Home/Work/Places to the search suggestions instead of switching in one jump.

- 2026-12-06 UTC — Built APK iosmaps-rea-searchfade-753993c2.apk with the search-bar crossfade from Home/Work/Places to suggestions (not phone-tested yet).

- Station place cards now show iOS-style Departures (per-line badges, live times or service-resumes notes, provider), with tap-through to line departures and service Advisories (source only, not yet built).

## 2026-12-05 — iosmaps-rea-aotprof.apk (signer eeb799)
- Trace (user 07:56, perfsession/runs/user-20261205-0756): 1278 main-thread frames / 35 s, 17 over 11.1 ms, 5 over 33 ms; slow frames = Compose:recompose 7-20 ms self time + draw recording; 168 "JIT compiling (kind=Baseline)" of our place/home-card code during those frames. Merged release profile had 5369 library rules, 0 for app code.
- Added app/src/main/baseline-prof.txt (HSPL wildcard rules for com/iosmaps/rea, com/example/applemaps, streetlevel) so ART AOT-compiles our code. Sideloaded installs only take effect after background dexopt (idle+charging) or `cmd package compile -m speed-profile -f com.iosmaps.rea`. UNVERIFIED on phone.

## 2026-12-05 — iosmaps-rea-jankcap.apk (signer eeb799, sha 7efdb5ed)
- Dropped-frame capture for one run (DBG/jankstats, temporary): androidx JankStats 1.0.0 replaces the hand-rolled FrameMetrics listener; every late frame (multiplier 1.0) goes to Loki tagged with what was happening (card drag/settle, search open, camera gesture/api, far flight). Named system-trace sections iosmaps:flightFrame / iosmaps:cameraMove; Compose runtime-tracing (composable names in system traces). Main-thread Looper message printer turned OFF by default (AOSP Looper builds two Strings per message when a printer is set) — LiveTune.mainMsgLog.
- Search: when results arrive the keyboard closes and the sheet drops to half height (LiveTune.searchResultsDetent medium|small|stay; iOS behaviour unverified).
- UNVERIFIED on phone.

## 2026-12-04 20:20 UTC — iosmaps-rea-fitfly.apk (signer eeb799)
- Far place flight now zooms out until the whole route fits on screen (fit-route peak, e.g. NYC->London peak z2.6), pans only while that far out, then zooms in. Google Maps SDK has no tile-preload API, so the cruise reuses the world-level tiles already on screen instead of streaming new ones at z4 (user: "a lot of blank tiles on the way"; 10 s spec speed rejected). Live hooks: LiveTune.placeFlyFitRoute/FitMargin/PanStart/PanEnd. Duration unchanged (6 s cap). UNVERIFIED on phone.
- Search-result map markers and search-row badges now use the real iOS POI badges (VectorKit style 11, from the decoded Default_Icons atlas): rail, metro, tram, bus, fuel, restaurant, cafe, hotel, parking, iOS generic. Files: PlaceSearch.kt (placeGlyph), ResultPinMotion.kt (smallIcon), res/drawable-nodpi/ios_poi_*.png. UNVERIFIED on phone.

## [LT3-REVERT] 2026-11-30 05:35 UTC — Building-hiding style removed (user: "revert it all back")
- Reverted 8b21813 + 32b31fb: the map style is back to the labels-off rule only; building footprints show as before.
- Why: user cancelled the landscape.man_made approach (hiding = ground turns green; recolour changes the base map).

## 2026-11-30 05:15 UTC — [LT2] 2D/3D settings live in the app, no server checking (SOURCE ONLY, NOT BUILT)
- Why: user: "I do not want it to fetch the settings, I wanted to flip the settings" + "stop it from checking the server".
- What: LiveTune.kt is now plain in-app values (pitchTiltDeg 45, pitchMinZoom 0, pitchAnimMs 400, buildings3d false) — no polling, no network. Removed LiveTune.start/stop from MainActivity.onStart/onStop and the LiveTune.onChanged hook. The 2D/3D tap still flips tilt immediately (applyPitch) and logs "pitch tap ...". Deleted the box file tracker-bridge/static/iosmaps-tune.json (now 404).
- Revert: `git revert $(git log --format=%h --grep='^\[LT2\]')` (restores the server polling from [LT1]; recreate the JSON file too).

## 2026-11-30 05:05 UTC — [LT1] 2D/3D button = camera tilt only + live tuning (SOURCE ONLY, NOT BUILT)
- Why: user screenshots — Google Maps shows FLAT building footprints in both 2D and 3D; 3D is just a tilted camera. Our button toggled Google's raised 3D blocks instead.
- What: MainActivity.wireMapChrome — buildings layer = LiveTune.buildings3d (default false = flat); 2D/3D tap → applyPitch(): 3D tilts to LiveTune.pitchTiltDeg (optionally zooms in to pitchMinZoom), 2D tilts to 0; tap logs "pitch tap ..." to DiagLog again. LiveTune.onChanged re-applies values live.
- New LiveTune.kt: polls <DIAG_HOST>/trackers/static/iosmaps-tune.json every 1.5 s while MainActivity is started (onStart/onStop); keys pitchTiltDeg, pitchMinZoom, pitchAnimMs, buildings3d. Box file: /root/agent-work/projects/tracker-bridge/static/iosmaps-tune.json (outside this repo).
- Status: not compiled, not installed (user: "don't build it yet").
- Revert: `git revert $(git log --format=%h --grep='^\[LT1\]')`.

## 2026-11-30 01:23 — Codex-review fixes (one entry = one git commit)
Baseline before all of these: tag `backup/pre-codex-fixes-2026-11-30` (commit "Baseline backup before Codex-review fixes"),
APK `backups/iosmaps-rea-debug-pre-codex-fixes-02ab5459.apk`, source tarball `backups/source-pre-codex-fixes-02ab5459.tgz`.
Use git log to identify the exact C1 commit, then git revert <C1-commit>; to undo multiple approved fixes, revert their exact commits in reverse order. Do not reset the shared tree.

- **2026-11-30 01:23 [C1] Map blur turned off.** The snapshot blur behind the glass panels made scrolling worse (user 2026-11-30), so it is switched off.
  The panels go back to the plain translucent white body with the shadow (the look before the blur build); no `GoogleMap.snapshot()` and no per-frame projection run any more.
  How: new switch `ChromeGlass.mapBlur = false` (IosChrome.kt). `Modifier.glass` draws `background(White @ fill)` when it is false; `MainActivity.snapshotGlassBackdrop` / `trackGlass` return at once. GlassBackdrop.kt and the blur code are kept, so it can come back.
  Files: IosChrome.kt, MainActivity.kt. Turn back on: set `mapBlur = true`. Revert: identify the exact C1 commit with git log, then git revert <C1-commit>.
- 2026-11-30 01:23 [C1] Source checkpoint: disable snapshot capture, reprojection and blurred panel drawing; preserve translucent fill/shadows; syntax-only acceptance, no APK build or installation.
<!-- codex-fixes-end -->


- Paste the diff, or name the files or commit range, and I'll reply with SUBJECT, BODY and CHANGELOG lines for it.

- Adds the iOS Directions sheet with travel modes, Your Location / destination / Add Stop, Routes API route options with GO, and tappable route lines on the map.

- Map style no longer hides crosswalks, sidewalks or urban ground (only labels are styled off now), and Look Around pre-downloads for your current location when no place is selected.

## 2026-11-30 — Look Around (Apple panorama, grows out of the binoculars button), Directions Add Stop / reorder / remove / connector dots, multi-stop navigation, nav failure log upload.

## 2026-11-30 — 2D/3D no longer restyles landscape.man_made (it erased crosswalks); uses setBuildingsEnabled only.

## 2026-11-30 — build 0e6d4fa0
- iOS Directions sheet: travel modes, Your Location / destination / Add Stop, route options from Routes API with GO, route lines on the map (tap a line to pick it).

## 2026-11-30 — build 681f4370
- Removed Search Here / Recenter pills.
- Control icons crossfade on change.
- 2D/3D: 3D turns buildings on and tilts 45°, 2D turns them off and flattens.

## 2026-11-30 — build f9a9f721
- Stronger shadows on glass surfaces and circle buttons.
- "+ ☆ …" bar fades in after the place sheet finishes expanding.
- arm64-v8a only (APK 84 MB -> 50 MB).
- Nav: retry by coordinates when the place-ID route fails (diagnostic).

## 2026-11-30 — build 1687a0d1
- Maps SDK replaced by Google Navigation SDK 8.1.0 (bundles the map) + core library desugaring.
- Place card Directions opens in-app turn-by-turn (NavActivity, Google NavigationView) instead of Google Maps.
- Recents/Find Nearby group corners 12 -> 20 dp.

## 2026-11-30 — build 1865c169
- Home sheet Recents lists saved searches/places (was empty state until the bar was tapped).
- Tap a place on the map opens its place card (POI tap -> PlaceSearch.openPlaceId, engine-neutral entry point).

## 2026-11-30 — build 453d302e
- 2D/3D button back (always shown); it switches 3D buildings on/off.
- Recents remember every search and every picked place (was keyboard-submit only).

## 2026-11-30 — builds 062a3336 / a4743052
- Place header thin like the bar (36 dp share/X, 5 dp inset).
- Expanded sheet: 0→9 dp space above the field as the sheet rises, so the grabber no longer touches the field; the floating bar stays 46 dp.

## 2026-11-30 — build 50f17525
- Search bar thinner: 56→46 dp (field/avatar/X 36 dp, 5 dp inset).

## 2026-11-30 — build 91220a3e
- Search bar: the grabber line overlays the top edge instead of adding 6 dp of height (top inset 14→8 dp, grabberTop 5→2 dp).

## 2026-11-29 18:26 — Shared card/body gesture owner (source only)
- MainScreen.kt and new HomeCardNestedScroll.kt use one Compose Foundation 1.10.0 anchored owner, nested-scroll connection and shared fling behavior; Search/Back animateTo use that owner. Upward movement expands the card before body scroll; downward body remainder reaches the panel. Small/Medium/Large bounded anchors start at Medium, preserve the target during updates, and retain the existing explicit 300 ms tween.
- Replace per-delta launched snaps and the custom 800 dp/s threshold; fling execution uses the anchoredDrag mutation boundary and actual consumed delta/velocity. MainActivity and MainScreen suffix from floatingControlsStack unchanged; no backend feature.
- Parent receipts: execee9d33 parsed 3 expected/retrieved Kotlin files, 0 syntax failures, exit0; exec0f4792 preservation/whitespace checks passed. Official BOM/source API contract checked for existing Foundation 1.10.0.
- No compilation, typecheck, APK, real gestures, rendered animation or exact fidelity proof. Whole-screen goal remains incomplete. No commit/finalize: shared untracked scaffold and peer work are not an isolated complete commit.

## 2026-11-29 18:13 — Small card and Map Modes motion (source only)
- MainScreen.kt: measure small-card height from its header plus navigation-bar padding, hide body content at small, preserve header/profile scale and scroll state, bound heights, and read the live animation value at drag release. Existing medium/large geometry and floating-control tracking retained; stop thresholds remain provisional.
- Map Modes: fade and vertical-slide enter/exit presentation using AnimatedVisibility and an explicit 300 ms FastOutSlowIn tween; selection, dismiss and Back callbacks retained.
- Parent checks: Kotlin PSI parsed MainScreen.kt and MainActivity.kt (2 expected/2 retrieved, 0 syntax failures; exec154e4f); preservation and whitespace checks passed (execf1bd9d). MainActivity and UI owners from H02SearchHeader onward unchanged.
- No compilation, typecheck, APK or runtime appearance proof. Main-screen fidelity remains incomplete. No commit/finalize: scaffold is untracked alongside peer work.

## 2026-11-29 22:09 UTC — debug build (Claude)
- iosmaps-rea-debug.apk sha256 66205b1f3098012a…, signer SHA-256 eeb79952…2cf31cf7 (default debug key, same as previous build).
- Contents: HomeExtras (mic, X close, Look Around, weather/AQI badge, Recents + Find Nearby, DevFlags layout toggle = long-press profile, grabber, floating bar + joined control pill in screenshot layout), PlaceSearch (Google Places API (New) autocomplete/search/details + result pins), MapChrome (compass + 2D/3D bottom-left stack, Recenter, Search here, scale bar, map padding for Google logo).
- Status: compiled (BUILD SUCCESSFUL); not installed or run on a device yet.

## 2026-11-29 23:30 UTC — build ab31f8a0 (signer eeb79952)
- Fix scale-bar crash: the nice-number pick failed for fractions of a mile (NoSuchElementException).
- Remove Places card from home; Map Modes panel clears the nav bar; Google logo no longer under binoculars.

## 2026-11-29 23:46 UTC — build a0359593 (signer eeb79952)
- iOS 26 floating layout from the user's recording: capsule search bar ("Maps"), controls above it, glass look, place card, floating Map Modes panel with Traffic/Labels. Spec: docs/IOS26_SCREEN_SPEC.md.

## 2026-11-29 23:56 UTC — build a8c0d8d2 (signer eeb79952)
- Place card slides up over the bar; search fixed (searchText field mask needed "places." → was HTTP 400); keyboard no longer pans the window (adjustResize); Map Modes tiles restyled; shadows on all floating items.

## 2026-11-30 00:08 UTC — build d7183e0e (signer eeb79952)
- Flag (long-press binoculars): place card in the search sheet (default, previous build) or separate floating card.
- Separate place card follows the finger (3 heights); search field tap always reopens; Map Modes expands mid-drag + grabber + data credit.
- Lag: keyboard closes before the sheet drops; map padding updated only after the sheet settles.

- 2026-11-30 01:32 [C2] Retain ready Look Around viewer across reopening; pause and hide native surface and exclude hidden input; preserve camera, six-face cache and existing animation. Syntax-only checks passed; no APK built or installed. Revert the exact C2 commit with git revert.

- 2026-11-30 02:01 [C8a/B08] Measure PlaceCard header and body in one Layout pass; remove fixed header subtraction and forced body minima, preserve detent across measured bounds and retain hidden body unplaced. IosChrome.kt/MainScreen.kt; two-file Kotlin syntax and diff checks passed; Android compilation and runtime acceptance pending.

- 2026-11-30 02:04 [C8b/B08] Defer compass heading rotation to graphicsLayer and derive the unchanged visibility threshold. Preserve appearance and actions. MapChrome.kt; Kotlin syntax/diff checks passed; Android and runtime acceptance pending.

- 2026-11-30 02:07 [C8c/B08] Isolate HomeCard moving geometry in HomeCardFrame and defer chrome offset/opacity state reads to placement/graphicsLayer lambdas. Preserve existing content, dimensions and gestures. MainScreen.kt; Kotlin syntax and diff checks passed; Android compilation/typecheck/runtime/performance acceptance pending.

- 2026-11-30 02:12 [C9a/B07] Make Map Modes follow Foundation measured drag anchors with continuous clipped details reveal, existing 250ms tween, grabber toggle and settled pull-down dismissal. IosChrome.kt; Kotlin syntax/diff checks passed; Android build and real gestures pending.

- 2026-11-30 02:17 [C9b/B07] Gate place action pills until direct/nested drag, body fling, entry and generation-safe settle finish in both card modes; disable outgoing pill clicks. Two-file Kotlin syntax/diff checks passed; Android/runtime acceptance pending.

- 2026-11-30 02:27 [C10a/B11] Persistent native recovery UI, typed permission/terms/settings/route actions and generation-safe callbacks; explicit valid waypoint fallback only. Kotlin syntax and diff checks passed; retained ownership and Android/runtime acceptance remain pending.

- 2026-11-30 02:40 [C10b] Retain navigation state in AndroidViewModel; lifecycle-aware native host rebinding, transferred navigator lease and final-owner cleanup. Kotlin syntax/diff checks passed; Android and real recreation acceptance pending.

- 2026-11-30 02:49 [C10c1/B11] Directions typed request states and same-mode Retry preserve mode/stops, reject loading/closed/unsupported retries and retain disabled recovery UI through exit. Missing fix no longer asserts permission denial. Directions.kt; Kotlin syntax and diff checks passed; location-readiness/permission integration and Android/runtime acceptance pending.

- 2026-11-30 02:52 [C10c2/B11] Existing location cache exposes loading/permission/no-fix/ready; Directions resumes only waiting origins and offers permission/Settings recovery. Identity-safe Activity binding precedes map readiness; Settings return refreshes even without stop. Three-file Kotlin syntax/diff checks passed; Android compilation and real permission/location/UI acceptance remain pending.

- 2026-11-30 02:56 [C11/B09] Place details failure Retry and ordered fixed photo slots with loading/ready/failed states, per-slot Retry and metadata Reload photos. Generation/attempt guards reject stale replies; per-generation serial workers avoid blocking new places behind old photos. IosChrome.kt; Kotlin syntax/diff checks passed; Android compilation and real UI/network acceptance pending.

- 2026-11-30 02:57 [C12/B06 partial] Add avatar/X-only 200ms crossfade with outgoing interaction/semantics disabled; tween route-row selection fill and map-mode ring colours. Preserve geometry/actions; no whole-body transition. Four-file Kotlin syntax/diff checks passed; Android and rendered/touch acceptance pending.

- 2026-11-30 03:00 [C13a/B13] Replace physical-screen60% Directions bottom padding with settled panel window bounds converted to MapView coordinates; cache padding, retain initial route fit while measurement is unavailable, restore home padding after exit. MainActivity.kt/MainScreen.kt; Kotlin syntax2/2 and diff checks passed. Top/side chrome measurement and Android/runtime acceptance remain pending.

- 2026-11-30 03:03 [C13b/B13] Derive home-map logo clearance from measured binocular-control bounds in MapView coordinates, preserving the existing8dp gap and ignoring vertical-only movement. Remove duplicated72dp inset. Kotlin syntax2/2 and diff/caller checks passed; top clearance and Android/runtime acceptance pending.

- 2026-11-30 03:09 [C14a/B14] Traffic/Labels rows expose labelled switch state; travel modes expose selectable-group tab/selected/enabled semantics. Existing visuals/callbacks preserved. Syntax2/2 and diff review passed; Android/TalkBack acceptance pending.

- 2026-11-30 03:11 [C14b/B14] Label compass action/current pitch mode and expose Look Around tap/long-press through Foundation combinedClickable; preserve visuals, callbacks and no-ripple/no-haptic behavior. Kotlin syntax2/2 and diff checks passed; Android and accessibility runtime acceptance pending.

- 2026-11-30 03:13 [C14c/B14] Map-mode and location controls expose descriptive button labels in both layouts while decorative crossfading icons remain silent. Optional C13c top-clearance draft preserved separately and excluded from working source. Syntax1/1 anddiffchecks passed; Android/UI pending.

- 2026-11-30 03:15 [C14d/B14] Map Modes tiles expose one labelled single-selection group and current selected state with radio-button roles; existing ring tween and actions preserved. Kotlin syntax1/1 and diff checks passed; Android/TalkBack pending.

- 2026-11-30 03:18 [C14e/B14] Fully transparent floating controls retain measurement but skip placement, clear semantics and disable click/long-press; compass/pitch exits also disable interaction. Existing fade/offset preserved. Kotlin syntax3/3 and diff checks passed; Android/TalkBack/keyboard pending.

- 2026-11-30 03:20 [C14f/B14] Navigation loading/error overlay hides covered SDK descendants from accessibility, restores original importance for guidance, and announces status-text changes politely. SDK lifecycle unchanged. Kotlin syntax1/1 anddiffchecks passed; Android/TalkBack pending.

- 2026-11-30 03:25 [C17a/B17] Add local JSON favourites preserving full place records; both card stars toggle and show selection; home Favourites list reopens by ID. Prioritize core features per user; further error handling/diagnostics deferred. Kotlin syntax4/4/diff check passed; Android/restart/UI pending.

- 2026-11-30 03:28 [C17b/B17] Add creates or selects a local named collection; Your Guides lists collections and opens/removes member places by ID. Picker host stays outside pill animation; existing storage/font tokens reused. Kotlin syntax4/4 and diff checks passed; Android/restart/UI pending.

- 2026-11-30 03:31 [C17c/B17] Replace place More toast with Share, Copy link/address, Remove favourite and Remove from collection when applicable. Header and More share one chooser implementation; native clipboard feedback retained by API level. Kotlin syntax4/4/diff check passed; Android/clipboard/chooser/UI pending.

- 2026-11-30 03:35 [C17d/B17] Recents supports per-row More/Remove and confirmed Clear history in both surfaces. JSON entries preserve visited place IDs and migrate legacy queries without inventing IDs; Find Nearby behavior retained. Kotlin syntax3/3/diff check passed; Android/migration/restart/UI pending.

- 2026-11-30 03:41 [C20a] Add native on-map duration labels for selected/alternative routes, anchored to visible route points clear of panel/other labels when space exists. Cached icons, shared formatting and tap-to-select reuse existing route owner. Kotlin syntax2/2/diffcheck passed; Android/render/tap/performance pending. Existing dirty APK untouched.

- 2026-11-30 03:52 [B10] Pass each Drive alternative route token and explicit travel mode through GO into retained navigation. SDK-confirmed token routes start directly; tokenless/mismatched and Walk/Cycle routes show SDK overview with explicit Start. Transit/Ride never default to Drive. Directions.kt/NavigationSession.kt/NavActivity.kt; Kotlin syntax3/3 and exact diff/caller review passed. Android compilation/typecheck/UI pending; SDK overview is bounded to its documented45-minute window. Existing dirty APK untouched.

- 2026-11-30 03:54 [B10b] Refresh alternatives and route tokens through the existing Activity Result pattern after navigation returns. Preserve reordered Your Location destinations using the original route coordinate snapshot and ordered stop arrays; exclude only the planned origin. Kotlin syntax3/3, diff and caller review passed; Android/typecheck/recreation/repeat-trip UI pending.

- 2026-11-30 03:58 [B15] Share existing US/LR/MM/GB distance policy across Directions API/rows, place card and scale choice. One locale-aware formatter replaces duplicated route/place conversion, including zero without forced50ft minimum. Scale1/2/5 sizing function byte-identical. Kotlin syntax4/4 and 19 production-formatter JVM cases passed; Android build and rendered locale acceptance pending.

- 2026-11-30 04:01 [B07 scroll] Use native SaveableStateHolder for independent home/results/suggestions/place body scroll positions and per-place separate-card state. Header, gesture ownership, measured children and existing pill animations retained; no whole-body animation. Kotlin syntax2/2/diff/caller review passed; Android switching/recreation/UI pending.

- 2026-11-30 04:04 [Compile fix] Add missing MainScreen derivedStateOf and TextOverflow imports identified by actual compiler errors. Current full app Kotlin task :app:compileDebugKotlin passed (offline, one worker,1GiB heap); only deprecation warnings. No APK assembly/install/UI verification; existing APK preserved.

- 2026-11-30 04:06 [APK delivery] Assembled source c99e5c260500260842a9e1b9dbdf04b6673b0ae3 successfully; canonical iosmaps-rea-debug.apk SHA256 b42bb8571dd37b3fe0209b1834e0ab0e7a8d4b6ea04a0a8051d171267a8aa700,54965204bytes. Verified com.iosmaps.rea/ARM64/min26/target36 and existing eeb79952 signer; new DEX symbols confirmed. Previous e552489e APK preserved in .git/codex-takeover-20261130/pre-current-build-e552489e.apk. No install/UI acceptance. Binary excluded from commit under user1MiB generated-data limit.


- 2026-11-30 04:18 [Requested center button] Add centered floating Turn off 3D buildings button; callback sets live GoogleMap.isBuildingsEnabled=false and mirrors the SDK getter into existing buildings state. MainActivity.kt/MainScreen.kt/MapChrome.kt; installed Navigation SDK 8.1 setter/getter and official API documentation checked; Kotlin PSI syntax 3/3 and exact diff/caller review passed. Source only: no Android compilation, APK build/install or UI validation; prior 2D failure and white gap/jitter/Look Around/navigation reports remain unresolved. Existing delivered APK unchanged.


- 2026-11-30 04:24 [Requested button transfer] Transfer buildings-off action to original floating2D3D PitchButton in three ordered source-validation stages: first remove original toggle/camera/logging behavior while retaining middle button; then copy middle buildings=false and existing-state-getter body exactly to original callback; only after that passes remove middle button and callback wiring. MainActivity.kt/MainScreen.kt/MapChrome.kt; staged source assertions and Kotlin PSI syntax checks passed (2/2, 1/1, 3/3), final exact diff and whitespace checks passed. No Android compilation, APK build/install or UI proof; existing dirty APK untouched. No SDK/dependency/style/camera addition.

- 2026-11-30 04:26 Allow the original buildings button to switch buildings off and back on via the existing SDK getter/setter; one behavior line and two adjacent comments changed. Source assertions, Kotlin syntax 2/2 and whitespace checks passed; no Android compile/build/install or UI acceptance.

- 2026-11-30 04:32 — Source-only sheet inset accounting: consume existing bottom-safe PaddingValues before imePadding; remove whole-screen animated IME reads/rememberUpdatedState and root position debug observer; wait for keyboard close with existing snapshotFlow over imeInsets.getBottom(density), preserving timeout/order. Exact diff, Kotlin syntax 1/1 and Android API overload checks passed per parent evidence; no Android compilation or UI/phone testing, observed gap/clipping/jitter resolution unproven.

- 2026-11-30 04:33 Account for outer floating/nav sheet spacing before body keyboard insets using consumeWindowInsets(PaddingValues(bottom = floatInset + navLift)) after existing bottom padding; retain inner-safe-offset consumption from 8173148. One behavior line plus owner comment; exact diff/whitespace and Kotlin syntax 1/1 passed per parent evidence7be572. Source only: no Android compilation or UI/phone testing; observed gap/clipping/jitter resolution unproven.


- 2026-11-30 17:34 [Result-pin motion, source only] MainActivity.kt/ResultPinMotion.kt add app-owned tip-anchored white-ring red pin grow+sway entrance1111ms and fade200ms, stable-ID reuse, reversible exit, generation-safe cancellation, bounded25-frame bitmap cache and close-before-MapView-destroy. Captured mkjs6.0.116 scale/sway samples matched; Kotlin2.2 PSI syntax3/3 and whitespace checks passed per parent evidence ec5541/8771d4. Geometry adapts existing MapSurface.PinBalloon, not verified native-iOS26 fidelity. Built-in Google POI icons untouched; reviewed styling API exposes no individual fade timing. No Android compilation/typecheck, APK or real UI/performance acceptance; no commit/finalize of uncompiled working state or peer-owned baseline.

- 2026-11-30 17:40 [Result-pin motion, compiled release] Supersedes 17:34 source-only build status: Android debug compile passed (BUILD SUCCESSFUL,1m28s); ZIP/dex and canonical/public/download byte checks passed per parent cee8a7/3b25d1. Package com.iosmaps.rea v1/0.1;54965204 bytes; SHA256 8efecd13a7e2a3a75f86e29a7e56499a90ddc42ad78e8439022e5f646431afc9. Download: <DIAG_HOST>/trackers/static/iosmaps-rea-pin-motion-20261130.apk. App-owned pin entrance/removal source unchanged this turn. No real UI/device/performance/native-fidelity acceptance. Canonical APK exceeds1MB and is excluded from commits. Scoped finalize deferred: launcher hardcodes root-filesystem state/log writes without current authorization; no manual commit or push.


- 2026-11-30 18:13 [Selected-place dismissal, source only] MainActivity.kt/PlaceSearch.kt add onPlaceDeselected(ID) and dismissedPinIds filtering through existing ResultPinMotion.show: in-sheet X/Back fade the dismissed selected pin while retaining other result pins/rows; reselection restores the pin and new results/full clear reset suppression. Parent ec8063 Kotlin2.2 PSI syntax2/2 and exact-delta review passed; 28616b whitespace check passed. No Android compile/install/new APK or real UI acceptance; delivered 8efecd13 APK excludes this correction. Built-in Google label-fade diagnosis remains incomplete; no SDK patch.

- 2026-12-01 18:14 [Startup camera, compiled release; uncommitted] Existing setNavigationUiEnabled(false) now precedes NavigationView.onCreate in the isolated codex/startup-camera-build source based on d208ef06aa359127e1f71b38c2bb5bfba0a86452. Parent evidence: assembleRelease BUILD SUCCESSFUL (3m49s); signature, ZIP CRC, package and packaged onCreate order passed. Canonical top-level iosmaps-rea-release.apk is 47012843bytes, SHA256 97faeb83b5f6a1353b375bd50b00c2d9e61f256b0b22fff58cd55a7a20f429b0; existing signer eeb79952331b990758e4345fe3413406059468286132d30701ac32ad2cf31cf7 retained. HTTPS200 download matches: <DIAG_HOST>/trackers/static/iosmaps-rea-startup-camera-97faeb83.apk. Evidence: startup-camera-fix-20261201 in the mounted session workspace. No device install/cold-start/GO/recreation UI test; runtime outcome unproven. Build worktree retained unmerged, source uncommitted. No finalizer because root-backed writes lack current authorization; no manual commit/push or generated APK staging (>1MB).

- 2026-12-01 18:31 [Startup camera, source only; uncommitted] Remove automatic Navigator acquisition from mapLoaded delay and Directions preview, plus orphan prewarm helper/flag and delay tuning, in MainActivity.kt/NavigationSession.kt/LiveTune.kt. Retain prior UI setter reorder and explicit GO/permission/recovery/recreation acquisition; first GO now pays acquisition cost. Parent evidence: baseline/candidate three-file Kotlin PSI2.4.0 parse with zero errors; diff check passes; 37 Kotlin files scanned, no orphan warm-up references, one explicit getNavigator(activity) caller. User reports prior 97faeb83 APK still jumps; it excludes this source change. No Android build, new APK or real UI test; runtime acceptance pending. No commit/finalizer/push.

- 2026-12-01 18:36 [Startup camera, no-prewarm compiled release; uncommitted] Supersedes18:31 source-only delivery status: authorized local assembleRelease exec43084 exited0, BUILD SUCCESSFUL2m36s,53tasks (9executed,44up-to-date). Signature/package/ZIPCRC/profile checks passed; compiled NavigationSession has no prewarm symbol and one Activity getNavigator call. Canonical iosmaps-rea-release.apk47012843bytes, SHA256 c90739057eab34d081c5c556dfbc6d87d7750dc9f51ce2778df40a67a03c280f; signer eeb79952331b990758e4345fe3413406059468286132d30701ac32ad2cf31cf7 retained. Canonical/public/HTTPS200 download-back hashes match: <DIAG_HOST>/trackers/static/iosmaps-rea-startup-no-prewarm-c9073905.apk. Receipt startup-camera-fix-20261201/no-prewarm-delivery.json in mounted session workspace. No source edit this turn; first GO pays initialization cost. Phone cold-start/preview/GO/recreation UI unverified; no fixed-runtime claim. Source uncommitted; no finalizer/root-memory authorization, manual commit, push or >1MB generated APK staging.

- 2026-12-01 18:50 [Startup camera, background warm-up release; uncommitted] Supersedes no-prewarm recommendation: restore1200ms mapLoaded async Application Navigator warm-up, retain no preview acquisition, and set pending UI=false plus idle-only public showRouteOverview before NavigationView.onCreate to clear pending follow. Late unowned callback uses existing release; follow-start DiagLog auto-upload respects logging setting. MainActivity.kt/NavigationSession.kt/LiveTune.kt; parent three-file Kotlin PSI2.4.0 syntax, exact diff/callers and whitespace checks passed. assembleRelease exec1785 exit0 SUCCESSFUL2m38s; signature/package/ZIP/profile and compiled order checked. Canonical/public/download-back APK47012843bytes SHA2564c8b6d3c966c5809429dcb4e174cafea60b13e69904d48fb549fbfbdf8e2df33 match, HTTPS200: <DIAG_HOST>/trackers/static/iosmaps-rea-background-warmup-4c8b6d3c.apk. Real cold-start/gesture/first-GO/recreation UI acceptance remains incomplete; zero visible effects and latency unverified. Source uncommitted; no finalizer/root-memory writes, manual commit, push or >1MB APK staging.

- 2026-12-03 20:00 Build and deliver Google SDK richer place card from cfe8911: 47182687-byte canonical iosmaps-codex-google-flyover-order-release.apk, SHA256 24aac46c5f8e6adf370498ffbfc4421871b6b02e259c4d68faf71ec56fd6d8be; release lint/signature/resource/HTTPS checks pass, phone UI untested. APK excluded from Git because >1MB generated data.
- 2026-12-03 00:37 Recover retained native crash reports through durable Outbox. Build and release lint passed; prevents observed imelog413 route and premature sent marking; device recovery/native cause pending. Build c842c5bd; SHA256 c842c5bd25f9dca6f5d49bc937658419590b1f20e4e82348433bfa99d6f06a99; APK <DIAG_HOST>/trackers/static/iosmaps-rea-crash-theme-c842c5bd.apk. Runtime native recovery and actual UI/device behavior remain unverified.

- 2026-12-03 00:37 Add persisted profile Night Day Auto appearance menu. Release compile/lint and packaged symbol checks passed; SDK mode and reactive shared chrome; real UI explicitly skipped by user. Build c842c5bd; SHA256 c842c5bd25f9dca6f5d49bc937658419590b1f20e4e82348433bfa99d6f06a99; APK <DIAG_HOST>/trackers/static/iosmaps-rea-crash-theme-c842c5bd.apk. Runtime native recovery and actual UI/device behavior remain unverified.

- 2026-12-03 00:55 Adaptive surface decoder explicitly requests COLOR_FormatYUV420Flexible before configure to address getPlanes JNI abort; restore original atlas640 test fixtures, 2/2 host checks pass; release dcda4045 published at <DIAG_HOST>/trackers/static/iosmaps-rea-decoder-yuv-dcda4045.apk, native phone verification pending.

- 2026-12-06 00:46 [Profile release delivery; performance acceptance pending] Authorized assembleRelease completed in3m58s,53tasks without changing146source inputs. Non-debuggable top-level release APK48660623bytes, SHA256 c769140bd9680de5690d6f50af8e55ba03079987f904a84b6b96c03c75ce0498, includes baseline.prof15689bytes and baseline.profm934bytes; original signer, ZIP CRC,16KB alignment and HTTP200 matching download-back checked per parent receipts iosmaps-profile-lag-20261206/release-verification.json and release-publication.json. URL <DIAG_HOST>/trackers/static/iosmaps-rea-profile-release-c769140b.apk. Prior fed0b7ce was debuggable/no packaged profiles. Trace diagnosis shows long main-thread layout/recomposition work; exact action/function attribution and release improvement unproven. Original /data/local/traces cleanup awaits reconnection and hash-gated rm -f with absence verification. No source edit, commit/finalize/push or >1MB generated APK staging; preserve shared dirty content.

- 2026-12-06 16:50 — Header blur-only correction: disable separate white rest cover and heavy tint, reveal blur on scroll and taper its intensity within unchanged bounds. Size/layout/text/text-colour behavior unchanged. Kotlin PSI and exact-scope/whitespace checks passed; no Android build/UI test.

- 2026-12-06 17:03 — Compiled blur-only header correction as signed nondebuggable release; existing size/layout/text unchanged,145 source inputs unchanged. APK 48677007bytes, SHA256 68621b331c7f2a00567e6d4de9c80247a12b8dbc4cd63903f7a4f3c086c74294; <DIAG_HOST>/trackers/static/iosmaps-rea-header-blur-68621b331c7f.apk. Build/signature/HTTPS download checks passed per header-review-20261206/build-release/receipt.json and parent output46d89b; device appearance untested. No source edit this turn, staging/finalize/commit/push or >1MB generated APK commit.

- 2026-12-06 17:09 — Place-header Share/Close filled background and lower-core blur/mask taper; size/icons/text/actions and other circle-button callers unchanged. PSI/whitespace checks passed per parent output753011; no new APK/UI test. Exact source-only delta retained in mounted session header-review-20261206/button-fill/correction.patch; existing68621b331c7f APK predates correction.

- 2026-12-06 17:18 — Compile-first delivery of header filled circles and lower-core blur/mask start correction; size/text unchanged, no source changes this turn. assembleRelease exit0 BUILD SUCCESSFUL4m24s,53tasks (9executed,44up-to-date);145 source/build inputs unchanged. Signed nondebuggable com.iosmaps.rea release with baseline.prof/profm. Canonical top-level APK48677007bytes, SHA256 e710eb8ea4c243df3d612337714a17b16b5c1e2cf4a2e9028c16a74c0290c4e3; HTTPS200 full download hash/bytecount matched <DIAG_HOST>/trackers/static/iosmaps-rea-header-controls-e710eb8ea4c2.apk . Evidence: header-review-20261206/button-fill/build/receipt.json and parent output516099. Runtime appearance/phone UI untested; separate-card blur and photo-opening animation remain unimplemented next requests. No staging, commit/finalize/push; generated APK >1MB excluded.


- 2026-12-06 17:52 — Source-only continuous upward-strength blur shared by both place-card modes through new PlaceHeaderBackdrop.kt and MainScreen.kt/IosChrome.kt/LiveTune.kt hookups. Haze intensity continuously varies1 at top to0 at header+tail bottom; mask only final8dp feather, radius24dp/tail32dp/tint0/scroll reveal24dp retained. API31/32 Quality linear varying-radius path enabled; API33+ progressive shader. Separate card adds lazy-source registration/header underlap with outer clipping and header zIndex; named gesture/settle/measurement, shared header and in-sheet foreground blocks unchanged. Filled controls/icons/text unaffected; no tint-gradient substitution. Parent856523 validation17:52: four owners PSI passed, whitespace0, two shared calls; initial selector assertion corrected by owner-anchored e506c5 proof, no parser/app failure. Exact patch/baselines/validation: mounted session header-review-20261206/second-card/{correction.patch,validation.json,*kt.before}. No Android build or actual UI test; published e710eb8ea4c2 APK predates correction. Two-mode scroll/drag appearance and photo-opening animation pending. No staging, commit/finalize or push; preserve unrelated dirty changes.


- 2026-12-06 17:58 — Compiled and delivered shared continuously increasing upward header blur for both card modes; supersedes17:52 source-only status. Release build exit0, BUILD SUCCESSFUL3m39s,53tasks (11executed,42up-to-date);146 source/build inputs unchanged. Nondebuggable com.iosmaps.rea; baseline.prof/profm present; signer eeb79952331b990758e4345fe3413406059468286132d30701ac32ad2cf31cf7. Canonical top-level iosmaps-android-5zer-splat-shading-release.apk48677007bytes, SHA256 fea01ce2733ff24704655b389e1cc817177903c5abc9dd44074d22c7d2c91f8f. Canonical copy and HTTPS200 full download hash/count match <DIAG_HOST>/trackers/static/iosmaps-rea-progressive-cards-fea01ce2733f.apk . Evidence: header-review-20261206/second-card/build/{receipt.json,build.log,source-inputs.json}; receipt read by bookkeeping agent, build facts parent04eb77. Parent13614e confirms PlaceHeaderBackdrop symbol present in actual classes6.dex (10099680bytes; SHA2560e08adfa3b569cc9845973a4113e55f5ecb42d9ba856631e9dbd26e6c336f3c3); ZIP integrity passed. No source changes this turn; preserve no size/text changes boundary and unrelated shared dirty work. No phone UI or appearance/performance acceptance claim. Photo-open animation remains queued. No staging, commit/finalize, root-memory/index writes or GitHub push; generated APK >1MB excluded from commits.

- 2026-12-06 18:13 — Photo opening: both existing photo dialogs now share inset panel growth/fade matching the saved iOS capture pattern;400ms/92%/16dp are tuning choices, not extracted Apple constants. Resting layout/text, photo routes, zoom/pager and both progressive headers preserved. Release build/lint/signature/ZIP/source stability passed;146 inputs unchanged. APK 4f3c79e7821e2fa6b968389c2cfdf876bead40efe633996efe43f99ea3e8acc5; <DIAG_HOST>/trackers/static/iosmaps-rea-header-photos-4f3c79e7821e.apk. Actual device animation and blur appearance untested. Source:PhotoViewer.kt; generated APK >1MB excluded from Git.

- 2026-12-06 19:18 UTC — Source only: HomeCard header receives an interactive-only non-consuming pointerInput target so the underlapping LazyColumn is excluded from that header hit chain while the existing parent drag and buttons remain available. MainScreen.kt; parent Kotlin PSI parse and whitespace checks passed (a01894), eight added source lines. No APK compile or device/UI test for this correction; next check header drag after body scroll and Share/Close taps. Preserve 16dp strength; COUI jitter remains unresolved.

- 2026-12-06 19:27 — Source-only sheet-sizing regression fix: restore official Compose parent-constraint measurement for home/search/place content; preserve styling/animation values and existing keyed state. PSI/source/whitespace checks passed; APK compilation and updated phone acceptance not performed. Evidence: ui-sizing-fix-20261206/source.patch and verification.json; source version5c82f958c014.

- 2026-12-06 19:36 UTC — Compiled and delivered native sheet-sizing release with retainedBody present in compiled class/DEX and obsolete destinationBody/HomeBodyViewport absent. Existing peer build43453 reused;148inputs reconciled (147exact, sole two-KDoc-only source delta), no source edits or duplicate build. Canonical iosmaps-android-5zer-splat-shading-release.apk: 51130789bytes, SHA256 8b31726a2aa6cf3367ae1af578991ec17c40c6902c3bc8b0da61c8c545bf41f1; <DIAG_HOST>/trackers/static/iosmaps-rea-sheet-sizing-8b31726a2aa6.apk (HTTPS200 full byte/hash match). Package com.iosmaps.rea, nondebuggable release, unchanged signer. Updated phone drag/IME/resize UI acceptance remains untested.
