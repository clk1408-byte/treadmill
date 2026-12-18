#!/usr/bin/env bash
# Builds apk/Treadmill.apk with the plain Android SDK tools (no Gradle).
# Runs on GitHub Actions (the Ubuntu runner has the SDK); see .github/workflows/build-app.yml.
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
# Newest stable platform (skip previews like android-38.0-beta1)
JAR="$(ls -d "$SDK"/platforms/android-* | grep -E '/android-[0-9]+$' | sort -V | tail -1)/android.jar"
VERSION_CODE="${GITHUB_RUN_NUMBER:-1}"
echo "build-tools: $BT"; echo "platform: $JAR"; echo "version: $VERSION_CODE"

rm -rf build && mkdir -p build/classes build/dex build/gen ../apk

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$JAR" --manifest AndroidManifest.xml build/res.zip \
  --java build/gen --auto-add-overlay \
  --min-sdk-version 31 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "1.$VERSION_CODE"

javac -source 8 -target 8 -nowarn -Xlint:-options -encoding UTF-8 -classpath "$JAR" -d build/classes \
  $(find src build/gen -name '*.java')
"$BT/d8" --min-api 31 --lib "$JAR" --output build/dex $(find build/classes -name '*.class')

cp build/base.apk build/unaligned.apk
(cd build/dex && zip -q ../unaligned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unaligned.apk build/aligned.apk

# Personal sideloading key. Keeping the same key lets new versions install over old ones
# (keeping your runs and settings). Set a TREADMILL_KEYSTORE_B64 secret to use a private key instead.
KS=treadmill-sideload.p12; PASS=treadmill-sideload
if [ -n "${TREADMILL_KEYSTORE_B64:-}" ]; then echo "$TREADMILL_KEYSTORE_B64" | base64 -d > build/private.p12; KS=build/private.p12; PASS="${TREADMILL_KEYSTORE_PASS}"; fi
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$PASS" --out ../apk/Treadmill.apk build/aligned.apk
"$BT/apksigner" verify ../apk/Treadmill.apk
ls -l ../apk/Treadmill.apk
