#!/usr/bin/env bash
# Installs TV Home and makes its AI assistant replace Google Assistant on the box:
# grants permissions, enables the assistant's accessibility service, and moves the ASSISTANT role.
# Usage: tools/assistant-setup.sh [apk]      Undo: tools/assistant-setup.sh --restore-google
set -euo pipefail
cd "$(dirname "$0")/.."

TV="${ANDROID_SERIAL:-192.168.1.2:5555}"
export ANDROID_SERIAL="$TV"
PKG=dev.tvhome
GOOGLE_VIS=com.google.android.katniss
GOOGLE_RECOGNIZER=com.google.android.tts/com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService
ROLE=android.app.role.ASSISTANT

adb connect "$TV" >/dev/null 2>&1 || true
adb get-state >/dev/null

sh() { adb shell "$@"; }

if [ "${1:-}" = "--restore-google" ]; then
    sh cmd role add-role-holder --user 0 "$ROLE" "$GOOGLE_VIS" 0
    sh settings put secure voice_recognition_service "$GOOGLE_RECOGNIZER"
    echo "assistant role: $(sh cmd role get-role-holders --user 0 "$ROLE")"
    exit 0
fi

APK="${1:-build/tvhome.apk}"
adb install -r "$APK"

for p in RECORD_AUDIO WRITE_SECURE_SETTINGS READ_TV_LISTINGS READ_MEDIA_IMAGES; do
    sh pm grant "$PKG" "android.permission.$p" 2>/dev/null || echo "could not grant $p"
done
sh appops set "$PKG" GET_USAGE_STATS allow
sh appops set "$PKG" WRITE_SETTINGS allow

# Keep whatever accessibility services are already on (HomeKeyService, TalkBack...) and add ours.
current=$(sh settings get secure enabled_accessibility_services | tr -d '\r')
[ "$current" = "null" ] && current=""
services="$current"
for s in "$PKG/.HomeKeyService" "$PKG/.AgentService"; do
    case ":$services:" in
        *":$s:"*) ;;
        *) services="${services:+$services:}$s" ;;
    esac
done
sh settings put secure enabled_accessibility_services "$services"
sh settings put secure accessibility_enabled 1

# The role change makes the voice interaction manager bind AssistService and point the system
# recogniser at AssistRecognitionService, which forwards to Google's.
sh cmd role add-role-holder --user 0 "$ROLE" "$PKG" 0

echo "assistant role:      $(sh cmd role get-role-holders --user 0 "$ROLE")"
echo "voice interaction:   $(sh settings get secure voice_interaction_service)"
echo "voice recognition:   $(sh settings get secure voice_recognition_service)"
echo "accessibility:       $(sh settings get secure enabled_accessibility_services)"
echo "adbd tcp port:       $(sh getprop service.adb.tcp.port) (the assistant's shell tool uses 127.0.0.1:5555)"
