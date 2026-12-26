# TV Home

A custom Android TV home screen for Airtel Xstream boxes, built with plain framework Views and no third-party libraries.

## Contents

- Live TV row backed by Airtel's own app and tuner
- Channel browser, search, favourites and hidden channels
- Recently used apps and All apps rows
- Themes, wallpapers, accent colours, focus styles, glow, column count, clock style, app sorting and UI scale
- D-pad navigation and an optional accessibility service that opens TV Home from the remote's Home key

## Requirements

- Android TV box with Android 8.0 or newer (built and tested on Android 14, 1920x1080, 320 dpi)
- Android SDK build tools 36.1.0 and platform android-35 to rebuild from source
- Airtel Xstream app (`com.airtel.tv`) kept installed and enabled for Live TV and channel data

## Install

```sh
adb install -r TV-Home-2.0.apk
adb shell am start -n dev.tvhome/.HomeActivity
```

Keep the stock Airtel launcher installed and enabled. Do not disable it.

## Optional ADB setup

Grant channel and wallpaper access. Without these permissions the launcher still opens apps and channels, but channel names and custom wallpapers stay empty.

```sh
adb shell pm grant dev.tvhome android.permission.READ_TV_LISTINGS
adb shell pm grant dev.tvhome android.permission.READ_MEDIA_IMAGES
```

Enable the Home key helper. This service reads no screen content. It only opens TV Home when the remote's Home key is pressed.

```sh
adb shell settings put secure enabled_accessibility_services dev.tvhome/.HomeKeyService
adb shell settings put secure accessibility_enabled 1
```

If another accessibility service is already enabled, turn on TV Home from Settings > Accessibility instead of running the command above.

## Build from source

```sh
ANDROID_HOME="$HOME/Android/Sdk" ./build.sh
```

The script uses `aapt2`, `javac`, `d8`, `zipalign` and `apksigner`. It creates a local debug keystore on first run. The output is `build/tvhome.apk`.
