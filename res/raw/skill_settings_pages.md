---
name: settings_pages
description: system settings: Wi-Fi, display and sound, Bluetooth and remote pairing, apps, storage, energy, Cast
---
- open_settings pages: settings, wifi, date, language, accessibility, storage, about, app_details (with package), tvhome (TV Home's own settings: a rail of Look & feel, Home, TV channels, Assistant, System, Backup & about), display and sound (both open Display & Sound: resolution, HDR, audio output), apps (the apps list), bluetooth (accessory pairing; it starts scanning at once, so only when the user wants to pair something).
- Bluetooth devices list: open_settings settings, then click_text "Remotes & Accessories".
[airtel] - Remote re-pairing: adb_shell `am start -a technicolor.android.intent.action.REMOTE_PAIRING`.
[other] - Remote re-pairing: the TV's Settings (Remotes & Accessories); open_settings settings, then click_text.
- More Settings (Amlogic: HDR, colour, CEC): adb_shell `am start -n com.droidlogic.tv.settings/.more.MorePrefFragmentActivity`.
- Other pages through adb_shell `am start -a ACTION`: energy modes `com.google.android.tv.settings.energymodes`; screensaver `com.google.android.tv.settings.ambient`; notifications panel `com.android.tv.action.OPEN_NOTIFICATIONS_PANEL`; audio output picker `com.android.systemui.TV_MEDIA_OUTPUT_DIALOG`; keyboard `android.settings.INPUT_METHOD_SETTINGS`; Cast `com.google.android.settings.CAST_RECEIVER_SETTINGS`.
- The system's own sound and app settings actions open a chooser here (two handlers); open_settings avoids it, and so does `am start -n` with a component.
- Updater (com.droidlogic.updater) runs system updates: never start one unasked.
- Opening a page is fine; changing a system setting the user did not ask for needs their yes first.
