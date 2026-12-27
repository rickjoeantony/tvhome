---
name: youtube_and_music
description: YouTube and YouTube Music: search, play, links, checking it plays, moving around YouTube
---
- Search: search_in_app app YouTube with the user's words (Tamil words are fine). It opens the results directly; no need to read the screen first.
- Play the first result (untested): after the search, wait 2000, then press_key ok; focus usually starts on the first result. Check it plays with adb_shell `dumpsys media_session | grep -E 'package=|state=PlaybackState'` (state 3 playing, 2 paused; ignore the com.android.bluetooth entries in state 7). Screenshots of video come out black.
- Links: open_url handles youtube.com, youtu.be and `vnd.youtube:VIDEO_ID` links and opens the YouTube app, not Firefox. Only if it reports Firefox, use adb_shell `am start -a android.intent.action.VIEW -d 'URL' -p com.google.android.youtube.tv`.
- YouTube Music search: adb_shell `am start -a android.intent.action.VIEW -d 'https://music.youtube.com/search?q=WORDS' -p com.google.android.youtube.tvmusic` (words joined with +; it resolves, untested whether it runs the search). open_url may give that link to YouTube instead. search_in_app only opens the app; then move to its search with press_key and type_text with submit true.
- YouTube is a web-engine app and shows few or no elements in get_screen, so navigate with press_key. Usual layout (untested on this version): back from a row moves to the left menu with Search at its top; up or ok in the player shows the controls.
- Pause, resume, next, previous: media_control works in YouTube and YouTube Music.
- The remote's YouTube key sends BUTTON_4.
