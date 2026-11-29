# Isoline

Isoline is my own Android ROM based on **LineageOS 24.0 (Android 17)**. I build it to learn
Android platform development: theming, the shade, the launcher, system services, SELinux
and the build system.

Devices: **OnePlus 8** (`instantnoodle`) and **Samsung Galaxy S9** (`starlte`).

<p>
  <img src="screenshots/home.png" width="200" alt="Home screen">
  <img src="screenshots/panel.png" width="200" alt="Left edge app panel">
  <img src="screenshots/overview.png" width="200" alt="Recent apps">
  <img src="screenshots/qs.png" width="200" alt="Quick settings">
</p>
<p>
  <img src="screenshots/home-dark.png" width="200" alt="Home screen, dark theme">
  <img src="screenshots/panel-dark.png" width="200" alt="Left edge app panel, dark theme">
  <img src="screenshots/qs-dark.png" width="200" alt="Quick settings, dark theme">
  <img src="screenshots/monitor.png" width="200" alt="Device monitor">
</p>

## Features

- **Theme.** A fixed palette instead of Monet: white and pink in light mode, black and lime
  in dark mode. Custom wallpapers and a contour-line boot animation.
- **Cockpit launcher** (Jetpack Compose). It runs inside Launcher3 Quickstep, so gestures
  and recents stay the system ones. A swipe from the left edge slides out an Ubuntu Touch
  style panel with recently used apps and an "All apps" button.
- **Recent apps** in the style of the Ubuntu Touch spread: cards turned in 3D, overlapping
  each other.
- **Quick settings.** Custom tiles, a brightness slider and a "Device pulse" card with live
  CPU, battery and memory data.
- **Device monitor.** An app that samples temperature and load in the background (SQLite,
  7 days), draws charts and warns about overheating. CPU load comes from `isoline_cpuload`,
  a small lazy C++ AIDL service with its own SELinux domain.
- **Car mode.** A car screen with the navigation app embedded through a TaskView in
  SystemUI, a media card, its own recents carousel and a quick settings tile (see below).
- **Less clutter.** No setup wizard and no OTA updater; Isoline branding instead of
  LineageOS in the UI. Organic Maps and Aurora Store come preinstalled.

## Car mode

The headline feature: the phone turns into a car head unit without Android Automotive or a
projection app.

<p>
  <img src="screenshots/car-nav.png" width="640" alt="Car screen in landscape: navigation and media card">
  <img src="screenshots/car-nav-portrait.png" width="152" alt="Car screen in portrait">
</p>
<p>
  <img src="screenshots/car-nav-dark.png" width="640" alt="Car screen in landscape, dark theme">
  <img src="screenshots/car-nav-portrait-dark.png" width="152" alt="Car screen in portrait, dark theme">
</p>
<p>
  <img src="screenshots/car-apps.png" width="640" alt="Car mode all apps screen">
  <img src="screenshots/car-settings.png" width="152" alt="Car mode settings">
</p>

- **Real Android car mode.** The "Car mode" tile in quick settings switches Android's own
  car mode (`UiModeManager`) on and off; a long press opens the settings (the navigator and
  the screen orientation). The car screen is started as the car dock, so Home leads back to
  it while car mode is on.
- **Navigation inside the screen.** The navigation app you pick in the car mode settings
  (any app with an Android Auto navigation service, such as Organic Maps) runs in its own
  task, embedded into the map area through a TaskView that a service in the SystemUI fork
  hosts. The map takes two thirds of the screen; a tap expands it to the full screen.
  Launching the navigator from anywhere else brings it back into the map area.
- **Media card.** The side panel shows the active media session: cover, title, progress and
  controls. With nothing played yet it offers to open the default music app.
- **Built for driving.** A three-button navigation bar with its own icons, no status bar,
  no notification bubbles, no split screen or picture-in-picture. Landscape, portrait or
  automatic orientation, in the Isoline palette.
- **Recents and apps.** The recents button opens a car-sized carousel (tap to switch, swipe
  up to close an app); its last tile opens a full-screen list of all apps.

## Repository

```
vendor/isoline/
├── products/        # lineage_isoline_instantnoodle, lineage_isoline_starlte
├── config/          # common product configuration and the theme
├── apps/            # Cockpit, IsolineMonitor, CarMode, IsolineProvision
├── overlay/         # RROs: palette, wallpapers, branding, car mode, no OTA
├── cpuload/         # C++ CPU load service
├── monitor/         # device monitor AIDL
├── carmode/         # car mode AIDL
├── sepolicy/        # SELinux policy
├── permissions/     # privapp and default permissions
├── bootanimation/   # boot animation and its generator
├── branding/        # branding overlay generator
├── prebuilt/        # preinstalled apps
└── manifests/       # local manifest with the forks
```

Platform changes live in forks of LineageOS projects, branch `isoline`:

| Path | Fork |
| --- | --- |
| `frameworks/base` | [android_frameworks_base](https://github.com/KukhtoSlava/android_frameworks_base) |
| `packages/apps/Launcher3` | [android_packages_apps_Launcher3](https://github.com/KukhtoSlava/android_packages_apps_Launcher3) |
| `packages/apps/Settings` | [android_packages_apps_Settings](https://github.com/KukhtoSlava/android_packages_apps_Settings) |
| `packages/apps/ThemePicker` | [android_packages_apps_ThemePicker](https://github.com/KukhtoSlava/android_packages_apps_ThemePicker) |
| `packages/apps/DeskClock` | [android_packages_apps_DeskClock](https://github.com/KukhtoSlava/android_packages_apps_DeskClock) |
| `packages/apps/AudioFX` | [android_packages_apps_AudioFX](https://github.com/KukhtoSlava/android_packages_apps_AudioFX) |
| `packages/apps/LineageParts` | [android_packages_apps_LineageParts](https://github.com/KukhtoSlava/android_packages_apps_LineageParts) |

## Building

You need a LineageOS 24.0 (`lineage-24.0`) tree with the device sources: the official
LineageOS trees for the OnePlus 8, the unofficial ones from
[ExyHyperBrick](https://github.com/ExyHyperBrick) for the Galaxy S9. Isoline is added with a
local manifest:

```bash
curl -o .repo/local_manifests/isoline.xml \
  https://raw.githubusercontent.com/KukhtoSlava/android_vendor_isoline/main/manifests/isoline.xml
repo sync -c --no-tags
source build/envsetup.sh
lunch lineage_isoline_instantnoodle-cp2a-userdebug   # or lineage_isoline_starlte-cp2a-userdebug
m bacon
```

Output: `out/target/product/<device>/lineage-24.0-<date>-UNOFFICIAL-isoline_<device>.zip`.

The preinstalled APKs (Organic Maps, Aurora Store) are not in git. Put them into
`prebuilt/apps/` by hand; without them the build simply leaves these apps out.

## Status

A learning project with debug builds (`userdebug`, test keys). Use at your own risk.

## License

Copyright 2026 Slava Kukhto. Licensed under the [Apache License 2.0](LICENSE), the same
licence as AOSP and LineageOS.

Exceptions: `apps/Cockpit` is based on UmainLauncher and keeps its terms (see
`apps/Cockpit/NOTICE.md`). The forks keep the licences of their upstream projects.

## Credits

- [LineageOS](https://lineageos.org/), which everything is built on.
- Cockpit started as a fork of [UmainLauncher](https://github.com/jacksonfdam/UmainLauncher)
  (see `apps/Cockpit/NOTICE.md`).
- The app panel and the recent apps design are inspired by Ubuntu Touch
  ([Lomiri](https://gitlab.com/ubports/development/core/lomiri)).
