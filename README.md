# iosmaps-native-ui

The iOS-style Maps UI from **iOSMapsREA** (Compose: search, place cards, directions, profile, home sheets) running on the
**native iOS-tile map renderer** from [iosmaps-native-test](https://github.com/IvanChanPing/iosmaps-native-test)
instead of Google's Maps/Navigation SDK. Turn-by-turn uses the renderer's own native navigation.

## Layout
- `app/` — the UI app (package `com.iosmaps.rea`, installs as `com.iosmaps.nativeui`, alongside the original app).
- `renderer-core/` — byte-identical copy of upstream `renderer-core/` (native C++ + the Java/Kotlin renderer sources).
  Do not edit here; re-copy from upstream to update.
- `map/` — thin Android **library** module that builds `renderer-core/android-demo/app/src/main` + the native library
  without the demo's launcher. This is the only renderer glue we own.
- `tools/scrub_diag_host.py` — re-run after re-importing `app/` from upstream (keeps the box address out of the repo).
- `docs/PORT_JOURNAL.md` — the port's living run-log (state, decisions, next step).

## Building
GitHub Actions (`.github/workflows/build.yml`) builds both modules on every push. Public builds have diagnostics off.
Private diagnostic builds set the `IOSMAPS_DIAG_HOST` secret (see `app/build.gradle.kts`).

## Status
Port in progress — see `docs/PORT_JOURNAL.md`. The app still uses Google's map until the map layer is swapped in.
See `NOTICE-FONT.md` about the bundled font.
