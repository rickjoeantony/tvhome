---
name: files_and_casting
description: files onto the TV: LocalSend, X-plore, network shares in VLC or Kodi, casting from a phone
---
- Send from a phone or laptop: launch_app LocalSend on the TV and tell the user to send from the LocalSend app on their device, on the same Wi-Fi. The TV must accept the transfer on screen; LocalSend shows few elements, so use press_key and ok. Received files usually land in Download (untested).
- Browse and open files: launch_app X-plore (file manager; its screens dump well with get_screen). It plays videos, shows images, opens zips and text, and browses LAN/SMB shares.
- Network shares (SMB): VLC (Browse or Local network) and Kodi (Videos > Files > Add videos) browse them (menu names untested); or play one file with adb_shell `am start -a android.intent.action.VIEW -t video/* -d 'smb://HOST/share/file.mkv' -p org.xbmc.kodi`.
- A media URL: adb_shell `am start -a android.intent.action.VIEW -d 'URL' -p org.videolan.vlc`.
- Casting: phones can cast to this TV with Google Cast (the YouTube, Hotstar or Photos app's cast button), on the same Wi-Fi. Nothing to open on the TV. Cast settings: adb_shell `am start -a com.google.android.settings.CAST_RECEIVER_SETTINGS`.
- Deleting files needs the user's yes first. adb_shell can read /sdcard: `ls /sdcard/Download`.
