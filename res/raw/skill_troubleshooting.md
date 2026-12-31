---
name: troubleshooting
description: something is wrong: no picture or sound, live TV not loading, no internet, remote, stuck app; read-only checks
---
- Look before acting: read state with these, and don't interrupt playback to investigate.
  - App in front: `dumpsys activity activities | grep topResumedActivity`; focused window: `dumpsys window | grep mCurrentFocus`
  - Playing or paused: `dumpsys media_session | grep -E 'package=|state=PlaybackState'` (3 playing, 2 paused)
  - Volume: `cmd media_session volume --stream 3 --get` (0 to 25); muted: `dumpsys audio | grep -A8 '^- STREAM_MUSIC'`
  - Wi-Fi: `cmd wifi status | head -5`; internet: `ping -c 2 8.8.8.8`
  - Bluetooth and the remote: `dumpsys bluetooth_manager | grep -A2 Bonded`
  - Awake or asleep: `dumpsys power | grep mWakefulness`
  - Installed apps: `pm list packages -3`; disabled: `pm list packages -d`; version: `dumpsys package PKG | grep versionName`
  - Which app opens a link: `cmd package resolve-activity --brief -a android.intent.action.VIEW -d 'URL'`
  - Storage: `df -h /data`; memory: `cat /proc/meminfo | head -3`
- No sound: check mute and volume above; the TV's own volume is separate (CEC volume control is off). TV Home mutes the box while you listen; if it stayed muted afterwards, set_volume mute false.
[airtel] - Live TV black or loading: check Wi-Fi, then tune again; Airtel streams over the internet (IPTV). A black screenshot alone means nothing: video always shows black.
[other] - Live TV black or loading: check Wi-Fi, then tune again; every source streams over the internet. A black screenshot alone means nothing: video always shows black.
- App frozen or stuck: press_key back, then home; if still stuck, adb_shell `am force-stop PKG` and open it again (this stops playback in it).
[airtel] - Remote dead but the box answers: Bluetooth list above; re-pair with adb_shell `am start -a technicolor.android.intent.action.REMOTE_PAIRING` only if the user wants. A voice key that stopped while other keys work usually needs the remote's batteries out and in.
[other] - Remote dead but the box answers: Bluetooth list above; the user re-pairs it in the TV's Settings (Remotes & Accessories). A voice key that stopped while other keys work usually needs the remote's batteries out and in.
- Your own tools: "screen control is off" means Settings > Accessibility > TV Home Assistant control; "local ADB is not ready" means TV Home Settings > Assistant > Setup > Permissions > Local ADB and Always allow on the TV's prompt; "shell tool off" means Settings > Assistant > Behaviour > Allow shell commands; a command refused as touching TV Home itself can be allowed with Settings > Assistant > Behaviour > Unrestricted mode (it then asks on screen).
- Chooser popped up: a link without a package; press_key back and use open_url or `-p PKG`.
- If two different fixes fail, say what you saw and suggest the user restart the app or the box themselves.
