# Fix later — known gaps (iosmaps-native-ui)

User 2026-12-07: "The other things should be on a later list for things to fix."
Items here are NOT being worked on now. Each says where it comes from; move an item out when it is fixed.

## Navigation (native turn-by-turn)
1. **Walk / Cycle guidance** — native live trip is drive-only; GO in Walk/Cycle shows a message instead of starting.
   (NavSession requests mode "drive"; NavRoute.fetch already supports walk/cycle/transit.)
2. **Multiple destination stops** — native trip takes one destination; GO with several stops shows a message.
3. **Forced night/day in navigation** — the app's appearance setting (Night/Day/Auto) does not reach IosNavView;
   it follows the phone's system setting. The old ambient-light-sensor night mode was Google-SDK only.
4. **Notification tap opens the native demo screen** — NavService's notification targets MapActivity
   (renderer-core NavService.java:194), not this app's MainActivity. (slice 5c)
5. **Process-death resume loses place identity** — "Resume Route to X" restores name + coordinates only, not the
   original place ID / photos / details.
6. **Google-only nav extras gone** — Google's traffic layer / 3D buildings toggles and Google incident reporting in
   the nav screen are not carried over (native IosNavView has its own map/report UI).

## Map (browse)
7. **Map modes / styles / traffic / labels / colour scheme** (slice 4) — still guarded; Satellite, traffic and the
   labels switch do nothing on the native map yet.
8. **Frosted-glass backdrop snapshot** (slice 4) — the Compose glass behind sheets no longer samples the map.
9. **Tapping places (POIs) on the map** (slice 2 leftover) — opens nothing yet.
   User 2026-12-07: REA work should already have the iOS label-pick/place-ID mechanism; reuse it, but "not yet".
   Today taps are only logged ("map tap unresolved poi"); the native renderer has no label hit-test or place IDs.
10. ~~Blue "my location" dot while browsing~~ — done f801cec (compile-only, phone UNVERIFIED).
11. **Selected-pin title bubble** — showInfoWindow is stored and logged only; the iOS selected-pin title look has not
    been read from REA yet.
12. ~~Pins may trail the map while panning~~ — fixed 71cc2de (pins/dot/previews drawn in the map GL frame); USER-CONFIRMED on phone 2026-12-08 "Works". Blue dot flat ground disc done 1f3d7d3, USER-CONFIRMED 2026-12-08. Still open: pins at bridge/Flyover surface height.

## Cleanup
13. **Remove Google Maps / Navigation SDK dependencies** (slice 6) once nothing references them.
14. **Persistent release signing keystore** secret for CI builds.
15. **Replace the SF font** (committed with a note to change later).
