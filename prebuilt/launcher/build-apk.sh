#!/bin/bash
# Builds IsolineLauncher (the Omalauncher fork in apps/IsolineLauncher, branch isoline)
# with Gradle and puts the APK where Android.mk expects it.
#
#   ./build-apk.sh            # foss release, signed with the Isoline apps key
#
# Needs JDK 17+, the Android SDK (sdk.dir in apps/IsolineLauncher/local.properties or
# ANDROID_HOME) with NDK and CMake, the native libraries built once by the fork's
# scripts/fetch-proot.sh, fetch-ghostty-vt.sh and fetch-sherpa.sh, and the signing key
# in apps/IsolineLauncher/keystore.properties (not in git).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
src="$here/../../apps/IsolineLauncher"

[ -f "$src/keystore.properties" ] || { echo "no $src/keystore.properties: the APK must be signed with the Isoline apps key" >&2; exit 1; }

(cd "$src" && ./gradlew --console=plain :app:assembleFossRelease)
cp "$src/app/build/outputs/apk/foss/release/app-foss-release.apk" "$here/IsolineLauncher.apk"
echo "$here/IsolineLauncher.apk"
