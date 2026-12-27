---
name: power_and_sleep
description: turn the TV off, sleep timer, screensaver, HDMI inputs and CEC
---
- "Turn off the TV": say that only the remote can wake it, then press_key sleep. The box sleeps and HDMI-CEC turns the TV off too.
- Sleep timer while watching something ("turn off in 30 minutes"), best effort and untested: adb_shell `nohup sh -c 'sleep 1800; input keyevent KEYCODE_SLEEP' >/dev/null 2>&1 &` with the minutes times 60. Tell the user it may not survive if the shell session closes. Check it with `ps -A -o pid,args | grep 'KEYCODE_[S]LEEP'`; cancel with `pkill -f 'keyevent KEYCODE_[S]LEEP'` (works whatever the duration; the [S] stops the pattern matching its own shell).
- TV Home's own sleep timer (TV Home Settings > Sleep timer: 15, 30, 45, 60 or 90 min; the gear tile's Options menu: 15, 30 or 60 min) only blacks out TV Home's picture while Home is in front. It does not stop an app or live TV.
- Screensaver starts after 5 minutes idle, not during playback. Its settings: adb_shell `am start -a com.google.android.tv.settings.ambient`.
- TV inputs (HDMI 1, HDMI 2): this box is an HDMI source and can't switch the TV to another input. Waking the box makes the TV switch to it (one-touch play); if the TV switches to another input, the box goes to standby by itself. For other inputs the user needs the TV's own remote.
- Never reboot without the user's yes for exactly that.
