---
name: apps_and_search
description: app packages, searching inside apps, web pages, a URL in VLC or Kodi, installing apps
---
- Packages: Airtel TV "Xstream TV" com.airtel.tv (live TV, guide); Xstream Play tv.airtel.xstream.tvapp (Airtel's movies and shows from partner OTTs, not live TV); JioHotstar in.startv.hotstar; YouTube com.google.android.youtube.tv; YouTube Music com.google.android.youtube.tvmusic; VLC org.videolan.vlc; Kodi org.xbmc.kodi; CloudStream com.lagradost.cloudstream3 (streams through user-added extensions); Firefox org.mozilla.firefox (default browser); LocalSend org.localsend.localsend_app; X-plore com.lonelycatgames.Xplore (files); F-Droid org.fdroid.fdroid; Play Store com.android.vending; Termux com.termux; AIDA64 com.finalwire.aida64 (hardware info); tvQuickActions dev.vodik7.tvquickactions.free (button remapper). Google Assistant (com.google.android.katniss) is still installed, but the voice button opens you.
- Open an app: launch_app with the label or package. Firefox has no TV launcher entry but launch_app still opens it. list_apps shows everything.
- Search inside an app: search_in_app. It is direct for YouTube (opens results), JioHotstar and Xstream Play (their search screen with the query; check with get_screen, some only fill the box), Kodi, VLC (local media) and Firefox (web search). For YouTube Music, CloudStream and others it only opens the app: find the search screen, focus the box, type_text with submit true.
- Web pages and web search: open_url with the address, or search_in_app app Firefox. open_url also handles YouTube, Hotstar and F-Droid links without a chooser.
- Play a media URL: adb_shell `am start -a android.intent.action.VIEW -d 'URL' -p org.videolan.vlc` (mp4, mkv, m3u8, rtsp, udp). Kodi takes `-p org.xbmc.kodi -t video/*`.
- CloudStream search link (untested format): open_url `cloudstreamsearch://QUERY`.
- Install an app: open_url `https://f-droid.org/packages/PKG/` (F-Droid) or adb_shell `am start -a android.intent.action.VIEW -d 'market://details?id=PKG' -p com.android.vending`. The user must confirm the install on screen.
- Netflix and Prime Video were removed for this user; the remote's Netflix and Prime keys do nothing useful. Only if the user asks: adb_shell `cmd package install-existing com.netflix.ninja` or `com.amazon.amazonvideo.livingroom`.
- Close a stuck app: adb_shell `am force-stop PKG` (stops playback in it).
