# Airtel Xstream TV box: control over adb

Tags used below:
- **[V]** run on the box read-only on 2026-12-26 and the output matched.
- **[R]** `cmd package resolve-activity` resolves it, but it was not launched (the TV was in use).
- **[U]** unverified: taken from app source or Android docs, never run on this box.

Anything that presses keys, starts activities, or changes settings acts on whatever is on the TV
right now. Check the foreground app first (section 4) and ask the user before interrupting playback.

## 1. Connection

```sh
export ANDROID_SERIAL=192.168.1.2:5555
adb connect 192.168.1.2:5555          # [V] "already connected" when up
adb get-state                          # [V] device
adb shell getprop service.adb.tcp.port # [V] 5555
```

- The box is on Wi-Fi `Airtel_ragu_7088` (5 GHz, 192.168.1.2/24, gateway and DNS 192.168.1.1,
  Private DNS `dns.adguard-dns.com`) [V]. The laptop must be on the same Wi-Fi.
- `~/tv-debloat/net_test.sh`: the laptop normally sits on the phone hotspot `Redmi Note 11T 5G`.
  The script disconnects `wlp3s0`, brings up `Airtel_ragu_7088`, pings 192.168.1.2 and runs
  `adb connect`; if the box does not answer it switches back to the hotspot. Run it whenever
  `adb connect` times out. It needs `nmcli` and changes the laptop's Wi-Fi, so tell the user.
- TCP port: `service.adb.tcp.port=5555` is a runtime property; `persist.adb.tcp.port` is empty and no
  init script sets it [V]. The box last cold-booted at 12:59 on 2026-12-26 and 5555 was up afterwards,
  so it has survived a reboot once, but nothing guarantees it. If `adb connect` is refused after a
  reboot while ping works: enable Developer options > USB debugging, connect a USB cable
  (`persist.sys.usb.config=adb`, client mode) and run `adb tcpip 5555` [U].
- Auth: `ro.adb.secure=1` [V]. A new key (a new laptop, or TV Home's own LocalAdb key) makes the TV
  show "Allow debugging?"; the user must pick "Always allow" with the remote. `adb devices` shows
  `unauthorized` until then. Fix a stale link with `adb disconnect 192.168.1.2:5555 && adb connect 192.168.1.2:5555`.
- Wi-Fi MAC is randomized (XX:XX:XX:XX:XX:XX) [V]; if the IP ever changes, look it up on the router.

## 2. Device facts [V]

| Item | Value |
| --- | --- |
| Model | Vantiva `XstreamIPTV1-VT`, device `UIW4078ATL`, brand Airtel-Xstream |
| Build | Android 14 (API 34), `UKG3.241009.001.14.46.046-251113`, patch 2025-09-01, user/release-keys, not debuggable |
| SoC | Amlogic (`ro.board.platform=s7`), 32-bit userspace only (`armeabi-v7a`) |
| RAM / storage | 1.9 GB (about 470 MB available while playing), /data 24 GB with 19 GB free |
| Display | 1920x1080 at 59.94 Hz, 320 dpi (960x540 dp) |
| HDMI-CEC | playback device (type 4), CEC enabled, one-touch play on, TV standby on box sleep |
| Locale / time zone | en-US (product en-IN), Asia/Calcutta |
| Default launcher in practice | TV Home (`dev.tvhome`) via an accessibility service; Airtel's home wins the HOME intent |

## 3. Remote and input

### 3.1 Input devices (`adb shell dumpsys input`) [V]

| Device | Node | Key layout file |
| --- | --- | --- |
| `Airtel Keyboard` (the paired BT LE remote, XX:XX:XX:XX:XX:XX, 057a:00b7) | event10 | `/vendor/usr/keylayout/Vendor_057a_Product_00b7.kl` |
| `ir_keypad1` (1111:2222, Airtel IR codes) | event3 | `/vendor/usr/keylayout/Vendor_1111_Product_2222.kl` |
| `ir_keypad1` (0002:0002, Google reference IR remote) | event1 | `/vendor/usr/keylayout/Vendor_0002_Product_0002.kl` |
| `ir_keypad`, `ir_keypad1` (0001:0001), `input_btrcu`, `input_ethrcu`, `gpio_keypad` (front button) | event4, event2, event6, event7, event0 | `/vendor/usr/keylayout/Vendor_0001_Product_0001.kl` |
| `cec_input` (TV remote over HDMI-CEC) | event5 | `/system/usr/keylayout/Generic.kl` |
| `virtual-remote` (Google TV phone remote, `com.google.android.tv.remote.service`) | event8 | `/product/usr/keylayout/virtual-remote.kl` |
| `virtual-search` | event9 | `Generic.kl` |

Read any layout with `adb shell cat <path>` [V].

### 3.2 BT remote "Airtel Keyboard": scan code to key [V]

| Button | Scan | Key (keycode) | What happens |
| --- | --- | --- | --- |
| Power | 116 | POWER (26) | short: sleep (TV follows via CEC); long: power menu |
| Live TV | 377 | TV (170) | Airtel GlobalKeyReceiver: live TV on Airtel's last channel |
| Settings | 384 | BUTTON_2 (189) | Airtel's Settings tab (not Android settings) |
| Guide | 362 | GUIDE (172) | Airtel programme guide |
| D-pad | 103/108/105/106 | DPAD_UP/DOWN/LEFT/RIGHT (19/20/21/22) | focus |
| OK | 353 | DPAD_CENTER (23) | select |
| Back | 158 | BACK (4) | back |
| Voice (mic) | 217 | ASSIST (219) | ASSISTANT role holder's voice session |
| Options | 139 | MACRO_1 (313) | Airtel menu; side drawer in Airtel's player |
| Home | 172 | HOME (3) | Airtel home, then HomeKeyService brings TV Home to front |
| All apps | 173 | MACRO_2 (314) | Airtel's Apps tab |
| Vol +/-, Mute | 115/114/113 | VOLUME_UP/DOWN (24/25), VOLUME_MUTE (164) | box media volume |
| CH +/- | 402/403 | CHANNEL_UP/DOWN (166/167) | Airtel zaps; TV Home cycles favourites |
| Netflix | 400 | BUTTON_3 (190) | Airtel launches Netflix (uninstalled for user 0) |
| YouTube | 375 | BUTTON_4 (191) | Airtel launches YouTube |
| Prime Video | 431 | BUTTON_9 (196) | Airtel launches Prime (uninstalled for user 0) |
| Hotstar ("DISNEY") | usage 0x0c0068 | BUTTON_1 (188) | Airtel launches JioHotstar |
| Four dots | 592 | BUTTON_8 (195) | Airtel notifications (BMAIL) |
| Catch-up | usage 0x0c00b2 | BUTTON_10 (197) | Airtel toast "Coming Soon" |
| News | 399 | BUTTON_11 (198) | guide filtered to NEWS |
| Sports | usage 0x0c006e | BUTTON_12 (199) | guide filtered to SPORTS |
| Specials | 401 | BUTTON_13 (200) | guide filtered to AIRTEL_SPECIAL |
| 1 to 9, 0 | 2 to 11 | KEYCODE_1..9, 0 (8..16, 7) | digits |

The "What happens" column for BUTTON_*, TV, GUIDE and MACRO_* comes from
`adb shell dumpsys window policy` [V: the global key map below] plus Airtel's decompiled
`tv.airtel.xstream.widget.GlobalKeyReceiver` and `Qo/A.java` in `~/tv-debloat/apk/airtel-src` [U at runtime].

### 3.3 IR layouts [V]

- `Vendor_1111_Product_2222.kl` (Airtel IR): same hotkeys as BT (183 BUTTON_1 Hotstar, 184 BUTTON_2
  Settings, 185 BUTTON_10, 186 BUTTON_11, 187 BUTTON_12, 188 BUTTON_13, 398 BUTTON_3, 399 BUTTON_4,
  400 BUTTON_9, 401 BUTTON_8), plus 102 HOME, 139 MACRO_1, 167 MACRO_2, 176 SETTINGS, 142 SLEEP,
  143 WAKEUP, 164 MEDIA_PLAY_PAUSE, 119 MEDIA_PAUSE, 207 MEDIA_PLAY, 128 MEDIA_STOP, 168 REWIND,
  208 FAST_FORWARD, 407/412 NEXT/PREVIOUS, 358 INFO, 362 GUIDE, 377 TV, 370 CAPTIONS, 392 AUDIO_TRACK,
  395 DVR, 14 DEL, 28 ENTER, 88 STB_POWER, 87 PAIRING, **217 BUTTON_14** (pairing receiver), 189/190/191 BUTTON_5/6/7 (pairing, clear pairing, low battery).
- `Vendor_0001_Product_0001.kl` (Amlogic generic): **217 SEARCH** (84), 127 SEARCH, 102 HOME, 62 GUIDE,
  139/125 MENU, 60 NOTIFICATION, 119 PLAY_PAUSE, 128 STOP, 120/121 FF/REW, 122/123 PREV/NEXT,
  135 CAPTIONS, 136 AUDIO_TRACK, 133 F2 WAKE, 187 BUTTON_4 WAKE, 88 STB_POWER, 87 PAIRING.
- `Vendor_0002_Product_0002.kl`: 217 PAIRING, 466 TV_INPUT, 398-401 PROG_RED/GREEN/YELLOW/BLUE,
  141 SETTINGS, 138 GUIDE, 156 BOOKMARK, 188 BUTTON_3 (YouTube), 187 BUTTON_4 (Netflix).
- Which IR decoder an Airtel remote in IR mode lands on was not tested, so the IR voice key may arrive
  as SEARCH (0001 layout) or BUTTON_14 (1111 layout).

### 3.4 Global keys and key policy (`adb shell dumpsys window policy`) [V]

- To `com.airtel.tv/tv.airtel.xstream.widget.GlobalKeyReceiver`: TV, GUIDE, TV_INPUT, BUTTON_1..4,
  BUTTON_8..13, MACRO_1, MACRO_2.
- To `com.technicolor.globalkey/.Receiver`: STB_POWER, PAIRING.
- To `com.technicolor.tv.remotepairing/.NotificationReceiver`: BUTTON_5, 6, 7, 14.
- Long-press Home: all apps. Double-tap Home: PiP menu. Short Power: sleep. Long Power: global actions.
  Settings key short press: nothing system-wide (TV Home handles KEYCODE_SETTINGS itself).
- Key combos registered: VOLUME_DOWN+POWER, VOLUME_DOWN+VOLUME_UP, VOLUME_UP+POWER, BACK+DPAD_DOWN,
  DPAD_CENTER+BACK (on Android TV the last two are the accessibility shortcut and bug report).

### 3.5 Sending input [U: not run, the TV was in use]

```sh
adb shell input keyevent KEYCODE_DPAD_DOWN        # names with or without KEYCODE_, or numbers
adb shell input keyevent 20 20 20 23              # several keys in one call
adb shell input keyevent --longpress DPAD_CENTER  # long press (opens options in many TV apps)
adb shell input keycombination BACK DPAD_DOWN     # chord
adb shell input text 'hello%sworld'               # %s is a space; ASCII only
adb shell cmd media_session dispatch play-pause   # play, pause, play-pause, stop, next, previous, rewind, fast-forward, mute
```

- Useful names: HOME BACK DPAD_UP DPAD_DOWN DPAD_LEFT DPAD_RIGHT DPAD_CENTER ENTER DEL MENU
  SETTINGS INFO GUIDE TV CHANNEL_UP CHANNEL_DOWN VOLUME_UP VOLUME_DOWN VOLUME_MUTE
  MEDIA_PLAY_PAUSE MEDIA_PLAY MEDIA_PAUSE MEDIA_STOP MEDIA_NEXT MEDIA_PREVIOUS MEDIA_REWIND
  MEDIA_FAST_FORWARD CAPTIONS MEDIA_AUDIO_TRACK SLEEP WAKEUP POWER ASSIST SEARCH NOTIFICATION
  ALL_APPS BUTTON_1..16 MACRO_1 MACRO_2 PROG_RED..PROG_BLUE.
- Text: `input text` needs a focused text field and the IME (Gboard for TV,
  `com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME` [V]). Escape shell
  characters (`'`, `"`, `&`, `(`, `)`, `;`, `<`, `>`, `|`). Non-ASCII (Tamil, Hindi) does not work
  through `input text`; use an accessibility `ACTION_SET_TEXT` (TV Home's `type_text` tool).
- D-pad patterns: TV apps keep focus on one element; move with DPAD keys, select with DPAD_CENTER.
  Top navigation bars are usually reached with repeated DPAD_UP (or BACK once from a row, which jumps
  to the menu in YouTube and Hotstar); side menus with DPAD_LEFT. Search screens use an on-screen
  keyboard: focus the text field, then `input text`, then ENTER or the keyboard's search key.
  After each step read the screen again (section 4) instead of pressing blind.

## 4. Reading the screen

```sh
adb shell dumpsys activity activities | grep -E 'topResumedActivity|ResumedActivity'   # [V] foreground activity
adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'                          # [V] focused window
adb shell dumpsys activity recents | grep 'Recent #'                                    # [V] recent tasks
adb shell cmd media_session list-sessions                                               # [V] apps with media sessions
adb shell dumpsys media_session | grep -E 'package=|state=PlaybackState'                # [V] PLAYING(3) / PAUSED(2)
adb shell uiautomator dump /sdcard/window_dump.xml && adb exec-out cat /sdcard/window_dump.xml > ui.xml   # [V] took 6.4 s during video
adb exec-out screencap -p > shot.png                                                    # [V] 1920x1080 PNG
adb shell screenrecord --time-limit 10 /sdcard/rec.mp4                                  # [U] binary present [V]
```

- **Video is black in screencap** [V]: CloudStream was PLAYING an unprotected stream and the PNG was
  solid dark grey. Amlogic puts video on a hardware plane that SurfaceFlinger does not capture. Use
  screenshots for menus only; use media_session state to know whether something plays.
- uiautomator waits for the UI to go idle; on animated screens it can fail with "could not get idle
  state". Retry, or fall back to `dumpsys window` plus a screenshot.
- Parse the dump for `text`, `content-desc`, `resource-id`, `focused="true"`, `bounds`.
- UI toolkits (from native libraries in each APK) [V libs, U for behaviour]: YouTube TV is
  Chromium-based Cobalt (`libchrobalt.so`), few or no accessibility nodes; Kodi draws with GL
  (`libkodi.so`), no nodes, use keys; LocalSend is Flutter; Firefox is Gecko (`libxul.so`); Airtel TV,
  Xstream Play, JioHotstar, CloudStream, VLC menus, TV Settings are native Android views and dump well.

## 5. Apps

### 5.1 Launchable apps [V: query-activities LEANBACK_LAUNCHER and LAUNCHER, labels from the APKs]

| Label | Package (version) | Launcher activity | Notes |
| --- | --- | --- | --- |
| Xstream TV (Airtel live TV + Airtel home) | `com.airtel.tv` (1.0.0810) | `tv.airtel.xstream.ui.home.MainActivity` | also HOME priority 2; see section 6 |
| Xstream Play | `tv.airtel.xstream.tvapp` (1.43.0) | `tv.airtel.xstream.splash.SplashActivity` | Airtel OTT aggregator |
| JioHotstar | `in.startv.hotstar` (26.12.07.0) | `com.hotstar.MainActivity` | |
| YouTube | `com.google.android.youtube.tv` (8.07.302) | `com.google.android.apps.youtube.tv.activity.ShellActivity` | |
| YouTube Music | `com.google.android.youtube.tvmusic` (1.12.07) | `com.google.android.apps.youtube.tvmusic.activity.MainActivity` | |
| VLC | `org.videolan.vlc` (3.7.1) | `.StartActivity` | also a TV input `.PreviewVideoInputService` |
| Kodi | `org.xbmc.kodi` (21.3) | `.Splash` | |
| CloudStream | `com.lagradost.cloudstream3` (4.9.1) | `.ui.account.AccountSelectActivity2` | main UI is `.MainActivity` |
| Firefox | `org.mozilla.firefox` (162.0.2) | `.App` (LAUNCHER only, no LEANBACK_LAUNCHER) | BROWSER role holder |
| LocalSend | `org.localsend.localsend_app` (1.19.1) | `.MainActivity` | receive files from phone/laptop |
| F-Droid | `org.fdroid.fdroid` (2.0.3) | `org.fdroid.MainActivity` (leanback), `org.fdroid.IconActivity` (launcher) | |
| Termux | `com.termux` (googleplay.2026.10.09) | `.app.TermuxActivity` | |
| X-plore | `com.lonelycatgames.Xplore` (4.56.00) | `.Browser` | file manager, LAN/SMB |
| AIDA64 | `com.finalwire.aida64` (2.26) | `.TVMainActivity` (leanback), `.HHMainActivity` | system info |
| tvQuickActions | `dev.vodik7.tvquickactions.free` (3.8.0-free) | `dev.vodik7.tvquickactions.MainActivity` | button remapper; its a11y service is off |
| Google Play Store | `com.android.vending` | `com.google.android.finsky.tvmainactivity.TvMainActivity` | |
| Settings | `com.android.tv.settings` | `.MainSettings` | |
| More Settings (Amlogic) | `com.droidlogic.tv.settings` | `.more.MorePrefFragmentActivity` | |
| Updater (A/B OTA) | `com.droidlogic.updater` | `.ui.MainActivity` | do not run updates unasked |
| RemoteControlService | `com.technicolor.android.remotecontrolservice` | `.DeviceListActivity` (launcher only) | IR setup for TV/soundbar |
| OBA App | `com.technicolor.oba` | `.MainActivity` (launcher only) | vendor tool, purpose unknown |
| AmStreamingInputSource | `com.droidlogic.streaming.inputsource` | `.setup.TvInputSetupActivity` (launcher only) | Amlogic test input |
| TV Home | `dev.tvhome` (2.0) | none; `.HomeActivity` is HOME only | section 17 |

Not launchable but present: Google Cast receiver `com.google.android.apps.mediashell`, Google
assistant/search `com.google.android.katniss` (label "Google"), Google TTS `com.google.android.tts`,
TalkBack, Gboard, `com.google.android.tvrecommendations` (notifications panel).

Uninstalled for user 0 but still on disk (`pm list packages -u` minus `pm list packages`) [V]:
`com.netflix.ninja`, `com.netflix.tokenmanager`, `com.amazon.amazonvideo.livingroom` (Prime Video),
`com.glance.tv.screensaver`. Restore with `adb shell cmd package install-existing <pkg>` [U].

### 5.2 Opening apps

```sh
adb shell am start -n org.videolan.vlc/.StartActivity                      # explicit [U]
adb shell monkey -p org.videolan.vlc -c android.intent.category.LEANBACK_LAUNCHER 1   # by package [U]
adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER org.videolan.vlc   # find it [V]
adb shell am force-stop <pkg>                                               # close an app [U]
```

### 5.3 Deep links and search [R unless noted]

**Plain https links open a chooser** (`android/com.android.internal.app.ResolverActivity`) when
both Firefox and an app claim them: YouTube watch/results URLs, music.youtube.com, play.google.com,
f-droid.org, market://, media URLs (.mp4, .m3u8) and file:// media. Always add `-p <package>` or
`-n`. hotstar.com and netflix.com links resolve straight to Firefox unless `-p` is given.

| App | Intent | Resolves to |
| --- | --- | --- |
| YouTube | `-a android.intent.action.VIEW -d 'https://www.youtube.com/results?search_query=lofi' -p com.google.android.youtube.tv` | ShellActivity |
| YouTube | `-a android.intent.action.VIEW -d 'https://www.youtube.com/watch?v=ID' -p com.google.android.youtube.tv` or `-d 'vnd.youtube:ID'` (no -p needed) | ShellActivity |
| YouTube Music | `-a android.intent.action.VIEW -d 'https://music.youtube.com/search?q=ilaiyaraaja' -p com.google.android.youtube.tvmusic` | MainActivity |
| JioHotstar | `-a android.intent.action.SEARCH -n in.startv.hotstar/com.hotstar.MainActivity --es query 'x'` | MainActivity (filter has no DEFAULT category, so use -n) |
| JioHotstar | `-a android.intent.action.VIEW -d 'hotstar://...'`, `https://www.hotstar.com/... -p in.startv.hotstar`, action `in.startv.hotstar.action.WATCH` | MainActivity |
| Xstream Play | `-a android.intent.action.SEARCH -n tv.airtel.xstream.tvapp/tv.airtel.xstream.ui.search.AssistantSearchActivity --es query 'x'` | AssistantSearchActivity (no DEFAULT category) |
| Xstream Play | `-a android.intent.action.VIEW -d 'xstream://xstreamplay.com/...'` or `wynkpremiere://...` | SplashActivity |
| VLC | `-a android.intent.action.VIEW -d 'http://host/video.mp4' -p org.videolan.vlc`; rtsp, rtmp, udp, mms, vlc:// resolve without -p | StartActivity |
| VLC | `-a android.intent.action.SEARCH -p org.videolan.vlc --es query 'x'`; it is also the system default for `MEDIA_PLAY_FROM_SEARCH` | StartActivity |
| Kodi | `-a android.intent.action.VIEW -t video/mp4 -d 'smb://...' -p org.xbmc.kodi` (file, content, http(s), ftp, rtsp, smb, sftp, dav) | `.Splash` |
| Kodi | `-a android.intent.action.SEARCH -n org.xbmc.kodi/.XBMCSearchableActivity --es query 'x'` | XBMCSearchableActivity |
| CloudStream | `-a android.intent.action.VIEW -d 'cloudstreamsearch://QUERY'` (format of the rest of the URI unverified); also `cloudstreamapp:`, `cloudstreamrepo:`, `cloudstreamplayer:`, `csshare:`, `cloudstreamcontinuewatching:`, `https://cs.repo/...` | AccountSelectActivity2 |
| CloudStream | `magnet:` links and `content://` video | `.ui.player.DownloadedPlayerActivity` |
| Firefox | `-a android.intent.action.VIEW -d 'https://example.com'` | `org.mozilla.fenix.IntentReceiverActivity` |
| Firefox | `-a android.intent.action.WEB_SEARCH --es query 'x'` (system default for WEB_SEARCH) | IntentReceiverActivity |
| Firefox | `-a android.intent.action.VIEW -d 'fenix://settings'` (also `fenix://home`, `urls_bookmarks`, `urls_history`, `settings_privacy`, ...) | `org.mozilla.fenix.HomeActivity` |
| F-Droid | `-a android.intent.action.VIEW -d 'https://f-droid.org/packages/PKG/' -p org.fdroid.fdroid`; `-d 'market://details?id=PKG' -p org.fdroid.fdroid` | MainActivity |
| Play Store | `-a android.intent.action.VIEW -d 'market://details?id=PKG' -p com.android.vending` | `TvMarketDeepLinkHandlerActivity` |
| LocalSend | `-a android.intent.action.SEND -t text/plain -p org.localsend.localsend_app --es android.intent.extra.TEXT 'x'` | MainActivity |
| X-plore | VIEW with file/content URIs: video to `.video.VideoPlayer`, images `.ImgViewer.ImageViewer`, audio `.Music.MusicPlayerUi`, zip `.ui.ZipBrowser`, text `.ui.TextViewer` | |
| Google | `-a android.search.action.GLOBAL_SEARCH` | katniss `SearchActivityTrampoline` |

Prefix each row with `adb shell am start`. YouTube and YouTube Music declare
`MEDIA_PLAY_FROM_SEARCH` only together with a data URI, so `-a android.media.action.MEDIA_PLAY_FROM_SEARCH -p com.google.android.youtube.tv`
resolves to nothing [V]. `android.intent.action.ASSIST` opens a chooser (katniss vs Firefox) [V].

## 6. Airtel live TV (`com.airtel.tv`)

- Live TV, the IPTV tuner input (`com.airtel.tv/tv.airtel.xstream.tvinputs.IPTVTunerTVInputService`
  [V `dumpsys tv_input`]), player and Verimatrix DRM all live in this one app. It cannot be disabled
  without losing live TV. Xstream Play (`tv.airtel.xstream.tvapp`) is a different app (OTT only).
- Only exported activity: `tv.airtel.xstream.ui.home.MainActivity` [V manifest]. It reads the
  extras `DeepLinkURL` or `TAB_REDIRECTION_URL` as `String.valueOf(...)`, so `--es` works [V source].
  The live player is `tv.airtel.xstream.ui.player.LinearPlayerActivity` (not exported).
- TV Home tunes with exactly this (tested earlier by TV Home's author, `AirtelTv.java`):

```sh
F=0x34000000   # NEW_TASK | CLEAR_TOP | SINGLE_TOP
adb shell "am start -n com.airtel.tv/tv.airtel.xstream.ui.home.MainActivity -f $F --es DeepLinkURL 'xstream://airtelxstream.com?type=TV_CHANNEL&channelNo=755'"
adb shell "am start -n com.airtel.tv/tv.airtel.xstream.ui.home.MainActivity -f $F --es DeepLinkURL 'iptv://xstreamiptv.com?type=EPG_GUIDE%26language=%26genres=All Channels%26lcn=null%26isHotKey=false'"
```

- Link types found in Airtel's deep-link handler (`Rn/C1375t.java`, `Rn/H.java`) [U at runtime]:
  - `xstream://airtelxstream.com?type=TV_CHANNEL&channelNo=N` (or `&channelID=`): tune.
  - `xstream://airtelxstream.com?type=TUNE_CHANNEL%26channelNo=N`: what the Live TV key sends.
  - `iptv://xstreamiptv.com?type=EPG_GUIDE%26language=%26genres=G%26lcn=null%26isHotKey=B`: guide;
    the News, Sports and Specials keys use `genres=NEWS`, `SPORTS`, `AIRTEL_SPECIAL` with `isHotKey=true`.
  - `xstream://airtelxstream.com?type=TAB%26tabId=ID%26tabName=NAME` (sent as `TAB_REDIRECTION_URL`):
    tab ids `dthNewHome`, `dthNewTvChannels`, `dthNewMovies`, `dthNewSports`, `dthNewApps`,
    `dthNewPlansOffers`, `searchPage`, `settings`.
  - `xstream://airtelxstream.com?type=BMAIL_NOTIFICATION`: Airtel notifications.
  - Others in the switch: LANGUAGE, PLAYBACK, MENU, ANDROID_SETTINGS, IN_APP_SETTING_REDIRECTION,
    plan and payment types (avoid those).
- Airtel ignores TV_CHANNEL without a number and keeps its own last channel private. Default
  channel is 100. The VIEW form `-a android.intent.action.VIEW -d 'xstream://airtelxstream.com?type=TV_CHANNEL&channelNo=100'`
  also resolves to MainActivity [R] but TV Home uses the extra.
- In the player (from `LinearPlayerActivity.onKeyDown`) [U]: CHANNEL_UP/DOWN zap with a banner;
  D-pad and OK show the zap banner; Options (MACRO_1) opens the side drawer (audio, options);
  long BACK leaves the player; digits type a channel number (Airtel's own entry).
- **Channel list**: `adb shell content query --uri content://android.media.tv/channel --projection display_number:display_name`
  prints `No result found.` [V]. The TV provider only returns other apps' channels to callers with
  `READ_TV_LISTINGS` or `ACCESS_ALL_EPG_DATA`; the shell user has neither. TV Home has
  `READ_TV_LISTINGS` [V] and reads `TvContract.buildChannelsUriForInput(<Airtel input>)`
  (`ChannelStore.java`); the in-app assistant's `list_channels` tool uses that.
- Channel facts seen in TV Home's channel browser (screenshots in `~/tv-debloat`, 2026-12-26):
  649 channels. Genre tabs: News, Entertainment, Movies, Sports, Kids, Music, Infotainment,
  Regional, Devotional, then any others A to Z, then Other. Examples: 42 to 48 Airtel Divya Darshan;
  90 to 99 Airtel info and promo channels; 100 Airtel HD Home (default); 101 to 103 Airtel
  Entertainment Home, Zindagi Special, Bollywood Hungama; 143 Sun Neo; 525/526 Sun Marathi (HD);
  711 Sun Bangla; 736 Sangeet Bangla; 739 DD Bangla; 740 DD Tripura; 743 Airtel FunSchool;
  745 Airtel Tamil Cinema; 748 Raj Digital Plus; 750 Mega TV; 751/752 Zee Tamizh / Zee Tamil HD;
  753 Puthu Yugam; 754/755 Sun TV (HD); 756/757 KTV (HD); 758/759 Star Vijay / Vijay HD;
  760 Kalaignar TV; 762 Jaya TV; 774 Sun Life; 787 Polimer News; 789 Sun News; 809/810 Sun Music (HD);
  Surya (Malayalam) channels after that. HD twins are usually SD + 1. TV Home favourites include
  755 and 759.

## 7. System settings

`adb shell am start -a <action>` [R]:

| Action | Opens |
| --- | --- |
| `android.settings.SETTINGS` | `com.android.tv.settings/.MainSettings` |
| `android.settings.WIFI_SETTINGS`, `android.settings.panel.action.WIFI`, `...INTERNET_CONNECTIVITY`, `WIFI_ADD_NETWORKS` | `.connectivity.NetworkActivity` |
| `android.settings.NETWORK_SETTINGS_TV_OEM_LINK` | `.oemlink.NetworkSettingsActivity` |
| `android.settings.DATE_SETTINGS` | `.system.DateTimeActivity` |
| `android.settings.LOCALE_SETTINGS` | `.system.LanguageActivity` |
| `android.settings.INPUT_METHOD_SETTINGS` | `.inputmethod.KeyboardActivity` |
| `android.settings.ACCESSIBILITY_SETTINGS` | `.oemlink.AccessibilitySettingsActivity` |
| `android.settings.MANAGE_APPLICATIONS_SETTINGS` | `.device.apps.AppsActivity` |
| `android.settings.MANAGE_ALL_APPLICATIONS_SETTINGS` | `.device.apps.AllAppsActivity` |
| `android.settings.APPLICATION_DETAILS_SETTINGS -d package:PKG` | `.device.apps.AppManagementActivity` |
| `android.settings.APPLICATION_DEVELOPMENT_SETTINGS` | `.system.development.DevelopmentActivity` |
| `android.settings.DEVICE_INFO_SETTINGS` | `.about.AboutActivity` |
| `android.settings.INTERNAL_STORAGE_SETTINGS` | `.device.StorageResetActivity` |
| `android.settings.SECURITY_SETTINGS` | `.system.SecurityActivity` |
| `android.settings.LOCATION_SOURCE_SETTINGS` | `.system.LocationActivity` |
| `android.settings.CAPTIONING_SETTINGS` | `.system.CaptionSetupActivity` |
| `android.settings.TTS_SETTINGS` | `.system.TextToSpeechActivity` |
| `android.settings.USAGE_ACCESS_SETTINGS` | `.device.apps.specialaccess.AppUsageAccessActivity` |
| `android.settings.action.MANAGE_OVERLAY_PERMISSION` | `.device.apps.specialaccess.SystemAlertActivity` |
| `android.settings.MANAGE_UNKNOWN_APP_SOURCES` | `.device.apps.specialaccess.ExternalSourcesActivity` |
| `android.settings.PICTURE_IN_PICTURE_SETTINGS` | `.device.apps.specialaccess.PictureInPictureActivity` |
| `android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS` | `.privacy.NotificationAccessActivity` |
| `android.settings.MANAGE_MICROPHONE_PRIVACY` | `.privacy.SensorToggleActivity` |
| `android.settings.SYNC_SETTINGS`, `USER_SETTINGS` | `com.google.android.tv.settings.AccountActivity` |
| `android.settings.DEVICE_NAME` | `.name.DeviceNameSettingsActivity` |
| `android.settings.MANAGE_DEFAULT_APPS_SETTINGS` | permission controller `DefaultAppListActivity` |
| `android.settings.HOME_SETTINGS` | permission controller `HomeSettingsActivity` |
| `com.google.android.tv.settings.energymodes` | `.device.eco.EnergyModesActivity` |
| `com.google.android.tv.settings.ambient` | `com.google.android.tv.settings.AmbientActivity` (screensaver) |
| `com.google.android.tv.settings.vendor` | `.vendor.VendorActivity` |
| `technicolor.intent.action.DEFAULT_VOLUME` | `.device.DefaultVolumeActivity` |
| `technicolor.intent.action.MISCELLANEOUS` | `.about.MiscellaneousActivity` |
| `com.google.android.intent.action.CONNECT_INPUT` | `.accessories.AddAccessoryActivity` (pair BT accessory, starts scanning) |
| `android.bluetooth.devicepicker.action.LAUNCH` | `.accessories.BluetoothDevicePickerActivity` |
| `com.google.android.pano.action.SLEEP` | `.device.display.daydream.DaydreamVoiceAction` |
| `technicolor.android.intent.action.REMOTE_PAIRING` | `com.technicolor.tv.remotepairing/.RemotePairingActivity` |
| `com.technicolor.tv.REMOTE_CONTROL_INFO` | `com.technicolor.android.remotecontrolservice/.RemoteControlActivity` |
| `com.google.android.settings.CAST_RECEIVER_SETTINGS` | `com.google.android.apps.mediashell/.settings.CastSettingsActivity` |
| `com.android.systemui.TV_MEDIA_OUTPUT_DIALOG` | `com.android.systemui/.media.dialog.tv.TvMediaOutputDialogActivity` |
| `com.android.tv.action.OPEN_NOTIFICATIONS_PANEL` | `com.google.android.tvrecommendations/.NotificationsSidePanelActivity` |
| `android.settings.FACTORY_RESET_TV_OEM_LINK`, `android.intent.action.FACTORY_RESET` | `.oemlink.FactoryResetActivity` (never open unasked) |

- **Chooser, use `-n`**: `android.settings.SOUND_SETTINGS` and `android.settings.panel.action.VOLUME`
  (TV `.device.displaysound.DisplaySoundActivity` vs Amlogic `com.droidlogic.tv.settings/.SoundActivity`),
  `android.settings.APPLICATION_SETTINGS` (AppsActivity vs AllAppsActivity).
- **No activity found** [V]: `BLUETOOTH_SETTINGS`, `DISPLAY_SETTINGS`, `WIRELESS_SETTINGS`,
  `NOTIFICATION_SETTINGS`, `APP_NOTIFICATION_SETTINGS`, `VOICE_INPUT_SETTINGS`, `CAST_SETTINGS`,
  `DREAM_SETTINGS`, `VPN_SETTINGS`, `AIRPLANE_MODE_SETTINGS`, `HARD_KEYBOARD_SETTINGS`,
  `ZEN_MODE_SETTINGS`, `APP_LOCALE_SETTINGS`, `MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`,
  `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `BATTERY_SAVER_SETTINGS`, `NIGHT_DISPLAY_SETTINGS`,
  `android.intent.action.VOICE_COMMAND`. Use these instead:
  - Display and sound: `am start -n com.android.tv.settings/.device.displaysound.DisplaySoundActivity`
  - Bluetooth / remotes and accessories: `MainSettings` then "Remotes & Accessories", or `CONNECT_INPUT` above to pair.
  - Amlogic display extras (HDR, colour, CEC): `am start -n com.droidlogic.tv.settings/.more.MorePrefFragmentActivity`
- `PRIVACY_SETTINGS`, `WEBVIEW_SETTINGS`, `IGNORE_BATTERY_OPTIMIZATION_SETTINGS` resolve to stubs.

## 8. Volume and audio

```sh
adb shell cmd media_session volume --stream 3 --get        # [V] "volume is 24 in range [0..25]"
adb shell cmd media_session volume --stream 3 --set 12 --show   # [U]
adb shell cmd media_session volume --stream 3 --adj lower       # [U] raise | same | lower
adb shell input keyevent VOLUME_MUTE                            # [U]
adb shell dumpsys audio | grep -A8 '^- STREAM_MUSIC'            # [V] muted state, per-device index
```

- STREAM_MUSIC goes out over HDMI (`Devices: hdmi(400)`), max index 25 [V]. CEC volume control is off
  (`hdmi_control_volume_control_enabled=0`) [V], so remote volume keys change the box's own level, not
  the TV's, unless the user programmed the remote to IR-control the TV (RemoteControlService) [U].
- `cmd audio` only offers surround-format commands here [V].
- Output device picker: `com.android.systemui.TV_MEDIA_OUTPUT_DIALOG` [R].

## 9. Display

- `adb shell wm size` and `wm density` [V]: 1920x1080, 320. Never change them; the UI breaks.
- `adb shell dumpsys display | grep -o 'mActiveSfDisplayMode=[^}]*'` [V]: 1920x1080 at 59.94.
- `/sys/class/display/mode` is not readable by the shell [V].
- Change resolution, HDR, match content: Display & Sound (section 7) or More Settings.

## 10. Network and Wi-Fi

```sh
adb shell cmd wifi status          # [V] SSID, RSSI, link speed, IP
adb shell cmd wifi list-networks   # [V] saved: Airtel_ragu_7088 (wpa2-psk / wpa3-sae)
adb shell ip -4 addr show wlan0    # [V]
adb shell settings get global private_dns_specifier   # [V] dns.adguard-dns.com
```

Never `cmd wifi set-wifi-enabled disabled`, `svc wifi disable` or forget the network: adb runs
over this Wi-Fi, so the box becomes unreachable until someone fixes it with the remote.

## 11. Bluetooth

- `adb shell dumpsys bluetooth_manager | grep -E 'enabled|state:|Bonded' -A2` [V]: on, one bonded
  device, the remote `XX:XX:XX:XX:XX:XX [LE] Airtel` connected as HID.
- Never `cmd bluetooth_manager disable`: the remote disconnects and only IR keeps working.
- Pair accessories: `CONNECT_INPUT` action (section 7). Remote re-pairing: `technicolor.android.intent.action.REMOTE_PAIRING`.

## 12. Power, sleep, screensaver, HDMI-CEC

```sh
adb shell dumpsys power | grep -E 'mWakefulness=|mScreenOffTimeoutSetting|mSleepTimeoutSetting'   # [V] Awake, 300000, 300000
adb shell input keyevent SLEEP     # [U] box sleeps; CEC sends standby to the TV
adb shell input keyevent WAKEUP    # [U] wakes; one-touch play switches the TV to the box
adb shell input keyevent POWER     # [U] toggles
adb shell am start -a com.google.android.pano.action.SLEEP   # [R] Settings' daydream voice action
```

- Screensaver: `com.google.android.backdrop/.Backdrop` after `screen_off_timeout` 5 min idle;
  `sleep_timeout` 5 min [V]. Playback wake locks hold both off.
- CEC [V `dumpsys hdmi_control`]: one-touch play on, `tv_send_standby_on_sleep=1` (TV turns off with
  the box), `power_state_change_on_active_source_lost=standby_now` (the box sleeps when the TV
  switches to another input), auto device off on. The box cannot switch the TV to another HDMI input.
- Sleep timer: TV Home's Settings > Sleep timer (and Options on the gear tile: 15/30/60 min) only
  blanks TV Home with a black overlay, and only while Home is in front. A real timer from the shell:
  `adb shell "nohup sh -c 'sleep 1800; input keyevent KEYCODE_SLEEP' >/dev/null 2>&1 &"` [U: whether
  the process survives the adb session was not tested].

## 13. Accessibility services

- Installed [V `cmd package query-services -a android.accessibilityservice.AccessibilityService`]:
  `com.google.android.marvin.talkback/.TalkBackService`, `.../com.android.switchaccess.SwitchAccessService`,
  `dev.tvhome/.HomeKeyService`, `dev.vodik7.tvquickactions.free/dev.vodik7.tvquickactions.KeyAccessibilityService`;
  the assistant build adds `dev.tvhome/.AgentService`.
- Enabled now [V]: `enabled_accessibility_services=dev.tvhome/.HomeKeyService`, `accessibility_enabled=1`.
- Enable TV Home's two services (keep the list colon-separated; it replaces the whole value) [U]:

```sh
adb shell settings put secure enabled_accessibility_services dev.tvhome/.HomeKeyService:dev.tvhome/.AgentService
adb shell settings put secure accessibility_enabled 1
adb shell dumpsys accessibility | grep -E 'Enabled services|Bound services'   # [V] check
```

- `ACCESS_RESTRICTED_SETTINGS` is already `allow` for dev.tvhome [V `appops get dev.tvhome`], so the
  Settings toggle is not greyed out either.

## 14. Assistant role and voice

- Now [V]: ASSISTANT role `com.google.android.katniss`; `voice_interaction_service` and `assistant` =
  `com.google.android.katniss/.search.serviceapi.KatnissVoiceInteractionService`;
  `voice_recognition_service` = `com.google.android.tts/com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService`;
  SYSTEM_SPEECH_RECOGNIZER `com.google.android.tts`; HOME role `dev.tvhome`; BROWSER `org.mozilla.firefox`.
- Recognition services [V]: katniss `KatnissRecognitionService`, Google TTS `GoogleTTSRecognitionService`.
  TTS engine `com.google.android.tts` (`tts_default_synth`). Voice IME:
  `com.google.android.tts/...voiceime.VoiceInputMethodService`.
- The voice key (ASSIST 219) shows the role holder's VoiceInteractionService session
  (`adb shell dumpsys voiceinteraction | head -25` [V] shows the bound service).

```sh
adb shell cmd role get-role-holders --user 0 android.app.role.ASSISTANT              # [V]
adb shell cmd role add-role-holder --user 0 android.app.role.ASSISTANT dev.tvhome 0   # [U] switch to TV Home
adb shell cmd role add-role-holder --user 0 android.app.role.ASSISTANT com.google.android.katniss 0   # [U] back to Google
adb shell settings put secure voice_recognition_service com.google.android.tts/com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService   # [U] restore recognizer
```

- ASSISTANT is exclusive, so adding a holder replaces the old one; the role service then rewrites
  `voice_interaction_service`, `assistant` and `voice_recognition_service`. If TV Home is refused for
  not qualifying, check its `res/xml/assist_service.xml`; `cmd role set-bypassing-role-qualification true`
  exists as a last resort [V help text].
- `~/tv-debloat/launcher/tools/assistant-setup.sh [apk]` does the install, grants, accessibility and
  role switch; `--restore-google` puts katniss back.

## 15. Notifications

- `adb shell dumpsys notification --noredact | grep NotificationRecord` [V]: 9 now (android x2,
  com.airtel.tv, Dolby, Google Cast, CloudStream x2, technicolor atlsystemservice and remotepairing).
- Panel: `am start -a com.android.tv.action.OPEN_NOTIFICATIONS_PANEL` [R], or the NOTIFICATION key [U].
- Listener: `com.google.android.tvrecommendations/.NotificationsService`. `cmd notification post TAG TEXT` posts a test one [U].

## 16. Package management

```sh
adb shell pm list packages -3        # [V] 13 sideloaded/user apps
adb shell pm list packages -d        # [V] 34 disabled
adb shell pm list packages -u        # [V] includes the 4 uninstalled-for-user-0 packages
adb shell pm disable-user --user 0 PKG        # [U]
adb shell pm enable PKG                       # [U]
adb shell pm uninstall -k --user 0 PKG        # [U] keeps the APK; undo with cmd package install-existing PKG
adb shell pm grant dev.tvhome android.permission.RECORD_AUDIO   # [U]
adb shell appops set dev.tvhome GET_USAGE_STATS allow           # [U]
```

- Disabled now [V] (same as `~/tv-debloat/disabled-after-2026-12-26.txt`): Technicolor BootupTraceQR,
  tplayer, autoinstalls config; Airtel `com.airtel.fti`, `com.apps.updater`, `com.firmware.update`,
  `com.tataelxsi.icx`, `com.sdapp.emailsender`; Amlogic exoplayer2 demo and inputsourcetest; Google
  partnersetup, setupwraith, onetimeinitializer, feedback, Play Games, calendar sync; Android
  CTS shims, adservices, ondevicepersonalization, federatedcompute, health connect (2), nearby
  halfsheet, printspooler, cameraextensions, htmlviewer, calendar provider, companiondevicemanager,
  dynsystem, managedprovisioning, hotspot2 osulogin, `com.android.se`, tv.feedbackconsent.
  `~/tv-debloat/disabled-by-claude.txt` also listed `com.google.android.tvrecommendations` and
  `com.android.wallpaperbackup`; both are enabled again now.
- Never disable or uninstall: `com.airtel.tv` (live TV and HOME), `com.android.providers.tv` (channel
  list), `com.google.android.tts` (speech), `com.google.android.katniss` (while it holds ASSISTANT),
  `com.android.bluetooth`, `com.google.android.inputmethod.latin` (only keyboard), `com.android.tv.settings`,
  `com.android.systemui`, `com.technicolor.*` remote and key services, `com.droidlogic*`,
  `com.google.android.tvrecommendations` (notifications panel), `dev.tvhome`.
- Always confirm with the user before any disable, uninstall, `pm clear` or reset.

## 17. TV Home (`dev.tvhome`)

- Source `~/tv-debloat/launcher` (read `AGENT_SPEC.md`), build `BUILD_DIR=build-x ./build.sh`,
  install and set up with `tools/assistant-setup.sh build-x/tvhome.apk`. Installed now: 2.0
  (versionCode 2), before the assistant [V]. Runtime grants now: READ_TV_LISTINGS, READ_MEDIA_IMAGES [V].
- Components (manifest in the source tree): `.HomeActivity` (HOME), `.AssistantActivity` (ASSIST,
  VOICE_COMMAND; extra `voice` true opens listening), `.HomeKeyService` and `.AgentService`
  (accessibility), `.AssistService` (VoiceInteractionService), `.AssistSessionService`,
  `.AssistRecognitionService` (forwards to Google TTS recognizer).
- Why the accessibility service: Airtel's HOME filter has priority 2, so the HOME intent resolves to
  Airtel even though `cmd role` shows HOME = dev.tvhome [V both]. HomeKeyService reopens TV Home on
  every `homekey` close-system-dialogs broadcast and once at boot.
- On Home: digits then OK tune a channel; CH+/- step through favourite channels; Options on a tile
  opens its menu (on the gear: quick settings with sleep timer and theme); the SETTINGS key opens TV
  Home settings (pages: Appearance, Theme, Accent colour, Wallpaper, Home layout, Sections, Motion,
  Apps, Sleep timer, Backup, Reset settings, About, and Assistant in the new build). BACK does nothing.
- Open it: `adb shell am start -n dev.tvhome/.HomeActivity` [U]; settings via the agent's
  `open_settings tvhome` (extra `open_settings` true) [U]; assistant panel:
  `adb shell am start -n dev.tvhome/.AssistantActivity --ez voice true` [U].
- Assistant setup (what `tools/assistant-setup.sh` runs; `pm grant` only works for permissions the
  manifest requests) [U]:

```sh
for p in RECORD_AUDIO WRITE_SECURE_SETTINGS READ_TV_LISTINGS READ_MEDIA_IMAGES; do adb shell pm grant dev.tvhome android.permission.$p; done
adb shell appops set dev.tvhome GET_USAGE_STATS allow
adb shell appops set dev.tvhome WRITE_SETTINGS allow
adb shell settings put secure enabled_accessibility_services dev.tvhome/.HomeKeyService:dev.tvhome/.AgentService
adb shell settings put secure accessibility_enabled 1
adb shell cmd role add-role-holder --user 0 android.app.role.ASSISTANT dev.tvhome 0
```

- Its `adb_shell` tool talks to adbd at 127.0.0.1:5555 with its own key, so the TV shows "Allow
  debugging?" once; it runs as the shell user, with the same limits as `adb shell` here (for example
  no TV provider rows).

## 18. Troubleshooting

| Symptom | Check / fix |
| --- | --- |
| `adb connect` times out | laptop on the hotspot: run `~/tv-debloat/net_test.sh`; ping 192.168.1.2 |
| connection refused, ping works | TCP adb off after reboot: USB cable and `adb tcpip 5555` |
| `unauthorized` | accept "Allow debugging?" on the TV with the remote |
| Home key shows Airtel's home | `settings get secure enabled_accessibility_services` must contain `dev.tvhome/.HomeKeyService` |
| TV Home shows numbers without channel names | `pm grant dev.tvhome android.permission.READ_TV_LISTINGS`; Airtel may not have synced yet |
| `content query` on channels is empty | expected for the shell user (section 6) |
| A chooser pops up | an https or media link without `-p`; add the package |
| `am start -a android.intent.action.SEARCH -p ...` fails for Hotstar or Xstream Play | their SEARCH filters lack DEFAULT; use `-n` |
| Screenshot is black | video plane; read state from `dumpsys media_session` |
| `uiautomator dump` fails | animation never idles; retry or use `dumpsys window` |
| Voice key does nothing | `cmd role get-role-holders --user 0 android.app.role.ASSISTANT`; `dumpsys voiceinteraction` |
| Netflix or Prime key does nothing | both are uninstalled for user 0; `cmd package install-existing` |
| Box sleeps when the TV input changes | CEC `power_state_change_on_active_source_lost=standby_now` |
| Remote dead | BT remote LE link: `dumpsys bluetooth_manager`; re-pair with REMOTE_PAIRING action |
