# Isoline

Isoline is my own Android ROM based on **LineageOS 24.0 (Android 17)**. I build it to learn
Android platform development: theming, the shade, the launcher, system services, SELinux
and the build system.

Devices: **OnePlus 8** (`instantnoodle`) and **Samsung Galaxy S9** (`starlte`).

<p>
  <img src="screenshots/launcher.png" width="200" alt="Home screen: Isoline Launcher">
  <img src="screenshots/overview.png" width="200" alt="Recent apps">
  <img src="screenshots/qs.png" width="200" alt="Quick settings">
  <img src="screenshots/monitor.png" width="200" alt="Device monitor">
</p>
<p>
  <img src="screenshots/drive.png" width="820" alt="Isoline Drive: map and music">
</p>

## Features

- **Theme.** A fixed palette instead of Monet: white and pink in light mode, black and lime
  in dark mode. Custom wallpapers and a contour-line boot animation.
- **Isoline Launcher**, a fork of [Omalauncher](https://github.com/SimonSchubert/omalauncher).
  The home screen with themes and OWL widgets, and an Arch Linux ARM system under proot,
  without root: the launcher is its Wayland compositor, so every Linux window is its own
  Android task. The bar at the bottom opens apps and sends prompts to coding agents
  (Claude Code, Codex and others) that run in Linux; hold the mic to speak. Gestures, the
  taskbar and Recents stay Launcher3 Quickstep's.
- **Isoline Bridge.** What Linux and the agents may ask of Android beyond the launcher's
  own permissions (media sessions, precise location, usage, settings, contacts, texts,
  calls) goes through a small privileged app in a uid of its own. Sensitive requests show
  a confirmation with the actual data first.
- **Voice input** on the device: the launcher's speech recognition uses GigaAM v4
  (Russian and English) with Silero VAD, shipped in the image.
- **Recent apps** in the style of the Ubuntu Touch spread: cards turned in 3D, overlapping
  each other.
- **Quick settings.** Custom tiles, a brightness slider and a "Device pulse" card with live
  CPU, battery and memory data.
- **Device monitor.** An app that samples temperature and load in the background (SQLite,
  7 days), draws charts and warns about overheating. CPU load comes from `isoline_cpuload`,
  a small lazy C++ AIDL service with its own SELinux domain.
- **Isoline Drive**, the driving mode: a launcher for the road with a map, music and quick
  controls. It is a fork of [DroidCar](https://github.com/ezn24/DroidCar).
- **Less clutter.** No setup wizard and no OTA updater; Isoline branding instead of
  LineageOS in the UI. Firefox (the default browser) and Organic Maps come preinstalled when
  their APKs are present.

## Repository

```
vendor/isoline/
├── products/        # lineage_isoline_instantnoodle, lineage_isoline_starlte
├── config/          # common product configuration and the theme
├── apps/            # IsolineBridge, IsolineMonitor, IsolineProvision;
│                    # IsolineLauncher is checked out here from its own repo
├── overlay/         # RROs: palette, wallpapers, branding, browser, car dock, no OTA
├── cpuload/         # C++ CPU load service
├── monitor/         # device monitor AIDL
├── shell/           # isoline_shelld, the shell service behind the bridge
├── rootdir/         # init scripts
├── sepolicy/        # SELinux policy
├── permissions/     # privapp and default permissions
├── bootanimation/   # boot animation and its generator
├── branding/        # branding overlay generator
├── prebuilt/        # preinstalled apps, the launcher and Drive APKs, the speech model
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

Some parts are not in git and have to be in place before `m bacon`:

- **The launcher.** Isoline Launcher is a separate repository,
  [isoline-launcher](https://github.com/KukhtoSlava/isoline-launcher), a fork of Omalauncher.
  Without its APK the build stops, because the image would have no home screen.

  ```bash
  git clone https://github.com/KukhtoSlava/isoline-launcher vendor/isoline/apps/IsolineLauncher
  cd vendor/isoline/apps/IsolineLauncher
  scripts/fetch-proot.sh && scripts/fetch-ghostty-vt.sh && scripts/fetch-sherpa.sh
  cd - && vendor/isoline/prebuilt/launcher/build-apk.sh
  ```

  It needs JDK 17+ and the Android SDK with the NDK and CMake (`sdk.dir` in
  `local.properties` or `ANDROID_HOME`). The APK is signed with your own key:
  `apps/IsolineLauncher/keystore.properties` names it (`storeFile`, `storePassword`,
  `keyAlias`, `keyPassword`; make one with `keytool -genkeypair`).
- **Isoline Drive.** It is built from its own repository in `vendor/isoline-drive` (not
  published yet) by `prebuilt/drive/build-apk.sh`. The build stops without its APK.
- **The speech model.** Run `prebuilt/speech/fetch.sh`; it downloads the model and checks
  its checksums. The build stops without it.
- **Third-party APKs.** Put them into `prebuilt/apps/` by hand; without them the build
  simply leaves these apps out.

  | File | Where from |
  | --- | --- |
  | `Firefox.apk` | the latest stable Firefox for Android, arm64-v8a, from [archive.mozilla.org](https://archive.mozilla.org/pub/fenix/releases/), unmodified |
  | `OrganicMaps.apk` | the latest [Organic Maps release](https://github.com/organicmaps/organicmaps/releases) on GitHub (`web` flavour) |

Isoline has no Google apps. Flash a GApps package after the ROM if you need them: Firefox
takes its updates from Google Play.

## Status

A learning project with debug builds (`userdebug`, test keys). Use at your own risk.

## License

Copyright 2026 Slava Kukhto. The files written for Isoline are licensed under the
[Apache License 2.0](LICENSE), except:

- Isoline Launcher, in its own repository, is a fork of Omalauncher and keeps its MIT
  licence; the components it ships are listed in its `THIRD_PARTY.md` and in its settings.
- Isoline Drive, in its own repository, is a fork of DroidCar and keeps its GNU GPL v3
  licence and notices.
- The forks keep the licences of their upstream projects.

What the image carries from others, besides LineageOS:

- Firefox, MPL 2.0, an unmodified official build by Mozilla. Firefox is a trademark of the
  Mozilla Foundation.
- Organic Maps, Apache 2.0; its licences are inside the app.
- The speech models GigaAM v4 and Silero VAD, MIT (`prebuilt/speech/NOTICE`, installed with
  them).
- Isoline Drive, GPL v3, built from its own repository.

Isoline is not affiliated with or endorsed by Google. Android is a trademark of Google LLC.

## Credits

- [LineageOS](https://lineageos.org/), which everything is built on.
- [Omalauncher](https://github.com/SimonSchubert/omalauncher) by Simon Schubert, which
  Isoline Launcher is built on.
- [DroidCar](https://github.com/ezn24/DroidCar) by ezn24, which Isoline Drive is built on.
- [GigaAM](https://github.com/salute-developers/GigaAM),
  [Silero VAD](https://github.com/snakers4/silero-vad) and
  [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) for speech recognition.
- [Omarchy](https://omarchy.org/) by David Heinemeier Hansson, whose themes the launcher
  uses; [Arch Linux ARM](https://archlinuxarm.org/), [PRoot](https://proot-me.github.io/)
  (Termux's fork), [Ghostty](https://ghostty.org/) and [Mesa](https://mesa3d.org/), which
  its Linux runs on.
- [Organic Maps](https://organicmaps.app/), the map on the Drive screenshot, and
  [Firefox](https://www.firefox.com/); Isoline installs them when their APKs are in
  `prebuilt/apps`.
- The recent apps design is inspired by Ubuntu Touch
  ([Lomiri](https://gitlab.com/ubports/development/core/lomiri)).
