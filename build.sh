#!/usr/bin/env bash
# Builds TV Home without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner. The only libraries,
# Media3 ExoPlayer and its run-time needs, come from tools/fetch-libs.sh into libs/.
# BUILD_DIR lets several builds run side by side (default: build).
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/36.1.0"
JAR="$SDK/platforms/android-35/android.jar"
KEYSTORE="tvhome.keystore"
OUT="${BUILD_DIR:-build}"

rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"
[ -f libs/media3-exoplayer-1.11.2.jar ] || tools/fetch-libs.sh
LIBS=$(ls libs/*.jar | tr '\n' ':')

RES=()
if [ -d res ]; then
    "$BT/aapt2" compile --dir res -o "$OUT/res.zip"
    RES=("$OUT/res.zip")
fi
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$JAR" --manifest AndroidManifest.xml \
    --java "$OUT/gen" --min-sdk-version 26 --target-sdk-version 34 \
    --version-code 30 --version-name 2.2.1 "${RES[@]}"

javac --release 11 -Xlint:-options -classpath "$JAR:$LIBS" -d "$OUT/classes" \
    $(find src "$OUT/gen" -name '*.java')
# The libraries are dexed once and kept (libs/dex); each build dexes only TV Home.
if [ ! -f libs/dex/classes.dex ] || [ -n "$(find libs -maxdepth 1 -name '*.jar' -newer libs/dex/classes.dex)" ]; then
    rm -rf libs/dex && mkdir -p libs/dex
    "$BT/d8" --release --min-api 26 --lib "$JAR" --output libs/dex libs/*.jar
fi
mkdir -p "$OUT/appdex"
CP_ARGS=()
for lib in libs/*.jar; do
    CP_ARGS+=(--classpath "$lib")
done
"$BT/d8" --release --min-api 26 --lib "$JAR" "${CP_ARGS[@]}" --output "$OUT/appdex" \
    $(find "$OUT/classes" -name '*.class')
# Android 8+ loads classes.dex, classes2.dex... itself: TV Home first, then the libraries' dex files.
cp "$OUT/appdex/classes.dex" "$OUT/dex/classes.dex"
n=2
for lib in libs/dex/classes*.dex; do
    cp "$lib" "$OUT/dex/classes$n.dex"
    n=$((n + 1))
done
(cd "$OUT/dex" && zip -q ../unsigned.apk classes*.dex)

if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storepass tvhome -keypass tvhome -alias tvhome \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=TV Home" >/dev/null
fi
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:tvhome --out "$OUT/tvhome.apk" "$OUT/aligned.apk"
ls -l "$OUT/tvhome.apk"
