---
name: screen_navigation
description: moving around app screens: D-pad, get_screen, apps with few elements, long press, typing, special keys
---
[airtel] - Airtel TV, Xstream Play, JioHotstar, CloudStream, VLC menus, TV Settings and TV Home show readable elements: use click_text or click with an id from get_screen. {focused} marks what ok acts on.
[other] - JioHotstar, CloudStream, VLC menus, TV Settings and TV Home show readable elements: use click_text or click with an id from get_screen. {focused} marks what ok acts on.
- YouTube (web engine), Kodi (OpenGL) and LocalSend (Flutter) show few or no elements: navigate with press_key, and check with a screenshot only if you can see images. In Kodi, left from a list opens the side menu; the menu key or a long ok opens context options (untested).
- Screenshots never show video: a playing picture comes out black; menus and overlays do show.
[airtel] - Action tools end with a "Screen now: app · focus: ..." line; use it instead of another get_screen when it answers the question. focus_element moves the D-pad focus to an element by its text (select true presses ok), which works where click does not. wait_for waits until text appears or an app is in front, instead of fixed waits. now_playing says what is on (Airtel channel or the app's media).
[other] - Action tools end with a "Screen now: app · focus: ..." line; use it instead of another get_screen when it answers the question. focus_element moves the D-pad focus to an element by its text (select true presses ok), which works where click does not. wait_for waits until text appears or an app is in front, instead of fixed waits. now_playing says what is on (TV Home's player channel or the app's media).
- Most lists scroll as focus moves; use scroll for long text or pages. press_key takes times for repeated moves, e.g. down times 3.
- Long press (context menus in many TV apps): adb_shell `input keyevent --longpress DPAD_CENTER`.
- Typing: focus the field first, then type_text (any language; submit true presses Enter). adb_shell `input text` types ASCII only and needs %s for spaces.
[airtel] - The remote's special buttons go to Airtel TV (what Airtel does is from its code, untested): TV live TV, GUIDE guide, BUTTON_2 Airtel's settings tab, MACRO_2 Airtel's Apps tab, BUTTON_8 Airtel notifications, BUTTON_1 opens JioHotstar, BUTTON_4 YouTube, BUTTON_11/12/13 the guide's News, Sports and Specials. press_key takes these names. Prefer launch_app, tune_channel and open_guide.
- Never press ASSIST (the voice key): it opens your own panel listening.
- Ids stay valid until the next get_screen or click_text; after anything changes the screen, read it again before clicking by id.
