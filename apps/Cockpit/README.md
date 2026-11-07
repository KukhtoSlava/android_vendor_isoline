# Cockpit

The Isoline home screen: a Kotlin + Jetpack Compose launcher. It is not a separate
app. `Android.bp` builds it as the library `IsolineCockpitLib`, which is linked into
`Launcher3QuickStep`, so one APK (`com.android.launcher3`) holds the home screen,
Recents and the navigation gestures.

- Origin: `UPSTREAM`, licence: `NOTICE.md`, upstream README: `README.upstream.md`.
- What was changed and why: `docs/steps/04-cockpit-launcher.md`.
- Name and icon of the APK in Settings: `overlay/IsolineLauncherOverlay`.
