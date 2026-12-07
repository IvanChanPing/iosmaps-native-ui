# Font notice — TO REPLACE LATER

`app/src/main/res/font/sf_ui_original.ttf` is Apple's SF UI system font copied from an iOS 26 (24B156) system image.
Apple does not license it for redistribution. It is committed here **temporarily** at the owner's request (2026-12-07)
so the UI renders with the exact iOS text metrics during the port.

**To do:** replace it before this app is distributed beyond personal testing — either load the font from the device /
a private download at runtime, or switch `MapsTypography.kt` to an openly licensed look-alike.
