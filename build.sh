#!/usr/bin/env bash
# Builds TV Home without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# BUILD_DIR lets several builds run side by side (default: build).
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/36.1.0"
JAR="$SDK/platforms/android-35/android.jar"
KEYSTORE="tvhome.keystore"
OUT="${BUILD_DIR:-build}"

rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

RES=()
if [ -d res ]; then
    "$BT/aapt2" compile --dir res -o "$OUT/res.zip"
    RES=("$OUT/res.zip")
fi
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$JAR" --manifest AndroidManifest.xml \
    --java "$OUT/gen" --min-sdk-version 26 --target-sdk-version 34 \
    --version-code 23 --version-name 2.21 "${RES[@]}"

javac --release 11 -Xlint:-options -classpath "$JAR" -d "$OUT/classes" \
    $(find src "$OUT/gen" -name '*.java')
"$BT/d8" --release --min-api 26 --lib "$JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
(cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex)

if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storepass tvhome -keypass tvhome -alias tvhome \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=TV Home" >/dev/null
fi
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:tvhome --out "$OUT/tvhome.apk" "$OUT/aligned.apk"
ls -l "$OUT/tvhome.apk"
