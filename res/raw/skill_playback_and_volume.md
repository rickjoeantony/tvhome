---
name: playback_and_volume
description: pause, skip, what is playing, volume and mute, TV versus box volume, subtitles, audio language
---
- media_control play, pause, play_pause, stop, next, previous, rewind, fast_forward acts on the app with the media session (YouTube, YouTube Music, VLC, Kodi, Hotstar).
- What is playing: adb_shell `dumpsys media_session | grep -E 'package=|state=PlaybackState'` (state 3 playing, 2 paused; ignore the two com.android.bluetooth entries in state 7, they are always there). Screenshots never show video: the picture comes out black, menus and overlays do show.
[airtel] - Airtel live TV has no media session: it is on when the foreground is com.airtel.tv/tv.airtel.xstream.ui.player.LinearPlayerActivity. media_control may do nothing there; use the player keys (skill live_tv).
- set_volume works on the box's media volume (0 to 25 inside, shown as percent). The remote's volume keys change the same level. CEC volume control is off, so the TV's own volume is separate: if it is still too quiet at 100%, the user needs the TV's own remote.
- Mute: set_volume with mute true (false unmutes); press_key mute toggles.
[airtel] - Subtitles and audio tracks: press_key KEYCODE_CAPTIONS or KEYCODE_MEDIA_AUDIO_TRACK in players that support them, otherwise the player's options menu (get_screen, then click_text). In Airtel's player, MACRO_1 opens the side menu with audio language.
[other] - Subtitles and audio tracks: press_key KEYCODE_CAPTIONS or KEYCODE_MEDIA_AUDIO_TRACK in players that support them, otherwise the player's options menu (get_screen, then click_text).
