#!/bin/bash
# Builds Isoline Drive (vendor/isoline-drive, GPL-3.0, its own repo) with Gradle and puts the
# APK where Android.bp expects it. The ROM build signs it with the platform key.
#
# ISOLINE_DRIVE_VARIANT picks another Gradle flavor (default: local).
#
# Needs JDK 17+ and the Android SDK (sdk.dir in vendor/isoline-drive/local.properties or ANDROID_HOME).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
src="$here/../../../isoline-drive"

[ $# -eq 0 ] || { echo "usage: [ISOLINE_DRIVE_VARIANT=<flavor>] $0" >&2; exit 1; }
variant="${ISOLINE_DRIVE_VARIANT:-local}"
case "$variant" in
    local) task=:app:verifyLocalApk ;;
    *[!a-z]*|"") echo "build-apk.sh: bad flavor '$variant'" >&2; exit 1 ;;
    *) task=":app:assemble${variant^}Release" ;;
esac

# A failed build must not leave the other variant in place for the ROM build to pick up.
out="$here/IsolineDrive.apk"
rm -f "$out" "$out.tmp"

(cd "$src" && ./gradlew --console=plain "$task")
cp "$src/app/build/outputs/apk/$variant/release/app-$variant-release.apk" "$out.tmp"
mv "$out.tmp" "$out"
echo "$out ($variant)"
