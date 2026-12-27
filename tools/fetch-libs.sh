#!/usr/bin/env bash
# Fetches the one set of libraries TV Home ships: AndroidX Media3 ExoPlayer (DASH, HLS, Widevine and
# ClearKey DRM, which Android's own MediaPlayer can't play) and what it needs at run time. Versions
# and SHA-256 sums are pinned; downloads are cached in ~/.cache/tvhome-libs. Each AAR's classes.jar
# is extracted to libs/ (its only resources are download notification strings, which TV Home never uses).
# build.sh runs this when libs/ is missing.
set -euo pipefail
cd "$(dirname "$0")/.."

G=https://dl.google.com/android/maven2
C=https://repo1.maven.org/maven2
M=1.11.2
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/tvhome-libs"
mkdir -p "$CACHE" libs

# url sha256
LIBS=(
    "$G/androidx/media3/media3-common/$M/media3-common-$M.aar 0a0a63a7b8a04373dcec765d9172c3b5013f3945ffe5dc98192bbadc4f9f6d8e"
    "$G/androidx/media3/media3-container/$M/media3-container-$M.aar 930fca2f018f06f1d08c12599f8c97f31eddbd728edee5de06eb53a882f8fc54"
    "$G/androidx/media3/media3-database/$M/media3-database-$M.aar 520e6f814e42a7d428db187ac073b453c0fcba0f4f5f4edd1cf33fafd2cfb740"
    "$G/androidx/media3/media3-datasource/$M/media3-datasource-$M.aar 490fd23c7562a6a1183d63bf854b291ae3a77dce5a151450aa1937148c80c60b"
    "$G/androidx/media3/media3-decoder/$M/media3-decoder-$M.aar c3bcd704959026e0d644b0260f9e682a2e26e7357c2cf82d990bcb323f800d49"
    "$G/androidx/media3/media3-exoplayer/$M/media3-exoplayer-$M.aar 80f9c174ffd0fbdda8aa0078cd48c756a1954ec11b289a1e6fac41f6d02c8f17"
    "$G/androidx/media3/media3-exoplayer-dash/$M/media3-exoplayer-dash-$M.aar eda5ca5879d1016b2f6cb7a79fd8bef864017a3e62e8ece8c25b3a595373920c"
    "$G/androidx/media3/media3-exoplayer-hls/$M/media3-exoplayer-hls-$M.aar bd7aeac8dc60b3ee926eddbe05e29f27dc53c81514cae3271b2edab693f34262"
    "$G/androidx/media3/media3-extractor/$M/media3-extractor-$M.aar 6b2d58d23a0c53425249d8b7c945600019d61a8b404c8fb8cd9ca860c5738508"
    "$G/androidx/annotation/annotation/1.6.0/annotation-1.6.0.jar fbc64f5c44a7added8b6eab517cf7d70555e25153bf5d44a6ed9b0e5312f7de9"
    "$G/androidx/annotation/annotation-experimental/1.3.1/annotation-experimental-1.3.1.aar e4d49dc3880b7b7437ea54ce71461e02897faa4e1ecc53e63ecadb1a14c20c9c"
    "$G/androidx/concurrent/concurrent-futures/1.2.0/concurrent-futures-1.2.0.jar 4810315a798690b5d3bb40c92bcd41c045fd2c36bbfc50b27cbac3d6a0eda190"
    "$G/androidx/exifinterface/exifinterface/1.3.6/exifinterface-1.3.6.aar 1804105e9e05fdd8f760413bad5de498c381aa329f4f9d94c851bc891ac654c6"
    "$C/com/google/guava/guava/33.3.1-android/guava-33.3.1-android.jar 2c3e41d1b380f2044d257947a3aa82dabf3ae4b978622745254aa18b6cf89ab0"
    "$C/com/google/guava/failureaccess/1.0.2/failureaccess-1.0.2.jar 8a8f81cf9b359e3f6dfa691a1e776985c061ef2f223c9b2c80753e1b458e8064"
)

for entry in "${LIBS[@]}"; do
    url="${entry% *}"
    sum="${entry#* }"
    file="${url##*/}"
    if [ ! -f "$CACHE/$file" ] || ! echo "$sum  $CACHE/$file" | sha256sum -c --status; then
        curl -sfL -o "$CACHE/$file.part" "$url"
        echo "$sum  $CACHE/$file.part" | sha256sum -c --status || { echo "checksum mismatch: $file" >&2; exit 1; }
        mv "$CACHE/$file.part" "$CACHE/$file"
    fi
    case "$file" in
        *.aar) unzip -p "$CACHE/$file" classes.jar > "libs/${file%.aar}.jar" ;;
        *) cp "$CACHE/$file" "libs/$file" ;;
    esac
done
echo "libs/: ${#LIBS[@]} jars"
