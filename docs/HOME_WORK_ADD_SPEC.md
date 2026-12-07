# Home / Work / Add — iOS spec (from captures) + build plan
Sources: /mnt/HC_Volume_105518598/uploads/simrc-2003..2048 (.jpg + .txt trees), native frames
/root/agent-work/projects/tracker-bridge/static/maps-ui-20261206/native-home-open (frames 105-107), NOTES.html (Codex 01a248c9).

## VERIFIED (read this session, 2026-12-06)
1. Places row unset: Home, Work, Add tiles (pale circle, blue glyph, "Add" blue subtitle).
2. Tap unset Home/Work -> sheet "Set up Home"/"Set up Work": grey #F1F0F5, top at 73 pt, title ~21pt bold centred at 38pt below top,
   blue round "Done" check (43 pt, #0C8DF5, right margin 16) same row; white search pill "Apple Maps" + mic, 16 pt sides,
   top 78 pt below sheet top, ~44 tall; grey "Siri Suggestions" header (x 20 pt); keyboard comes up after the sheet. Map dimmed behind.
   Rise: frame105 233.637 s (row) -> frame106 +0.213 s at 63 % -> frame107 +0.85 s full (0.64 s recording gap, curve unknown).
3. Tap Add -> "Add Pin" sheet, same layout; Siri Suggestions has "Nearby Transit / Options for all nearby departures" + blue pin.
4. Typing -> result rows in a white rounded group: POI badge, bold name, "1.5 mi · address", hours, blue pin icon at right.
5. Pick a result -> "Details" sheet: X (left), title Details, blue Done check; sections Label (glyph + "Home"), Address (3 grey lines),
   Type (place category row e.g. Bakery, My home ✓, My work, My school), "Create a Contact Card" switch + footnote.
   Done -> saved, back to the map (2015). Contact toggle on -> New Contact form (cancelled in capture).
6. Done with nothing picked (Work 2032, Add 2034) just closes.
7. After save: tile order = unset Work, Home, Add. Saved Home tile = cyan gradient circle, white house glyph, title "Home",
   GREY subtitle = drive time "12 min". Tap -> Directions My Location -> Home (2022).
8. Long-press saved Home -> menu "Edit Details" (info.circle) / "Unpin" (red, pin.slash). Edit Details -> Details sheet with
   "Refine Location on the Map" + "remove map pin"/trash rows.
9. Refine Home Location: X / title / Done (grey until map moved); grey bar "Pan & zoom map to refine location"; full map with fixed
   centre cyan Home balloon + tail + dot; bottom segmented Explore/Transit/Satellite/Driving. Tap on map = nothing; drag = Done enables.
10. MAP: saved Home shows on the main map as a point feature labelled Home (VKPointFeature 30x30): small cyan dot at city zoom (2030),
    cyan balloon with white house close up (2028/2044).

## Build plan (slices, riskiest first)
A. Set up Home/Work/Add sheet (search + results + Done=close) — PlaceSetupSheet.kt.  B. Details sheet (Label/Address/Type, Done saves).
C. Saved tile look (cyan, drive-time subtitle) + order + tap = Directions + long-press Edit Details/Unpin.
D. Map Home/Work marker (dot zoomed out, balloon close up).  E. Refine Location map editor.  (Contact card: skip, no contacts in app.)

## CURRENT STATE / NEXT STEP (2026-12-06, updated)
- DONE (source only, NOT compiled/run): A setup sheet; B Details step (HomeWorkPlaces.capturing/pending/capture(), PlaceSearch.select
  early-return, Type rows category/My home/My work); C saved tile cyan/brown + grey ETA (PlaceEta) + unset-first order + tap=Directions +
  long-press Edit Details/Unpin (CollectionDialog look); D map badges (MainActivity.wireHomeWorkMarkers, LiveTune.homeWorkMarkerDp);
  E RefinePage (own Maps SDK MapView in the dialog, fixed centre balloon, Done enabled after a drag).
- NOT ported (labelled in code): My school, Create a Contact Card, Add's Nearby Transit suggestion, iOS context-menu look,
  zoomed-in balloon on the main map, Transit layer in Refine. Saved-Work tile colour is from the Details glyph (not captured).
- VERIFIED 2026-12-06: :app:compileDebugKotlin rc=0 (MapView from com.google.android.gms.maps resolves via Navigation SDK 8.1.0). RISK left: MapView inside a Dialog never run.
- BUILT 2026-12-06 21:09: release APK sha256 967f7f7d…, signer eeb79952, served trackers/static/iosmaps-rea-homework-967f7f7d.apk. NEXT: phone check of the 3 flows.

## 2026-12-06 later — phone feedback
- VERIFIED (phone screenshot): Done check showed as a dot -> ic_checkmark path lies mostly outside its 85x85 viewport; new ic_done_check.xml.
- VERIFIED (Record_2026-12-06-17-13-51, all 338 frames): search tap at 1.03 s; sheet rise holds each position 2-3 recorded frames (choppy,
  cause NOT found — needs a trace); Suggested Places cards appear at 1.43 s (load started only on first show) -> now prefetched from
  PlacesRow (when location known) + onSearchFocused. Earlier "sheet drops back at keyboard" claim was WRONG (measurement caught content);
  full-res frames 97-104 show the sheet only rising.
- compileDebugKotlin rc=0 after both fixes. Not built.

## 2026-12-06 21:56 — Search sheet rise: no iOS frame-by-frame exists
- VERIFIED: sim-maps-full run 47539381726 video (iPhone_17_Pro-light.mp4, 1657 s): search tap from resting at ~345.45 s; only ONE in-between frame (346.14, sheet part way up, Places content already gone, X shown), full height at 346.74. Gap ~0.6 s -> duration/easing not measurable. Codex NOTES.md line 294 reports the same 0.64 s gap for Home setup.
- VERIFIED user recording 2026-12-06 17:53 (homework2 build): sheet already full; search tap swaps Places -> search content in one frame (1.047->1.057 s); Suggested Places (Nowadays, SEY Coffee) present on the very first search frame (prefetch working); X fades in over ~4 frames.
- DECISION: sheet move timing NOT changed (user rule: no timing change without frame-by-frame). Way to get real iOS frames: a sim run with Slow Animations on (10x) — not started, needs user OK.

## 2026-12-06 22:05 — searchContentFade added (compile OK, not built/phone-tested)
- User: sheet move fine, but no fade between Work/Home and suggestions. MainScreen: LazyColumn branch wrapped in Crossfade keyed on suggestions-shown; LiveTune.searchContentFadeMs=200 (0 = old instant swap). Outgoing page uses its own LazyListState.
- NEXT: build when user says "Buil".
- 22:14 built + served iosmaps-rea-searchfade-753993c2.apk (signer eeb79952, download hash matches). Not phone-tested.
