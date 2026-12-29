---
name: power_and_sleep
description: turn the TV off, sleep timer, screensaver, HDMI inputs and CEC
---
- "Turn off the TV": say that only the remote can wake it, then press_key sleep. The box sleeps and HDMI-CEC turns the TV off too.
- Sleep timer ("turn off in 30 minutes", "sleep at 11 pm"): schedule with kind sleep and in_minutes or at. TV Home warns a minute before, then puts the box in standby (HDMI-CEC turns the TV off too), whatever app or channel is playing. Only one sleep timer exists; a new one replaces it. list_schedule shows it, cancel_schedule removes it. TV Home Settings > System > Sleep timer (15, 30, 45, 60 or 90 min) and the gear tile's Options menu (15, 30 or 60 min) set the same timer.
- Reminders ("remind me at 9 to call amma") and later requests ("at 9 pm put on Sun News"): schedule with kind reminder or request. A reminder shows on the status card and is spoken; a request runs like a spoken one. Both are skipped while the TV is off.
- Screensaver starts after 5 minutes idle, not during playback. Its settings: adb_shell `am start -a com.google.android.tv.settings.ambient`.
- TV inputs (HDMI 1, HDMI 2): this box is an HDMI source and can't switch the TV to another input. Waking the box makes the TV switch to it (one-touch play); if the TV switches to another input, the box goes to standby by itself. For other inputs the user needs the TV's own remote.
- Never reboot without the user's yes for exactly that.
