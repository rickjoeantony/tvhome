# TV Home

TV Home is a custom Android TV home screen, made for the Airtel Xstream box and, since 2.3, usable on other Android TV and Google TV devices. It is written in plain Java with Android framework Views and no Gradle; its one library is Media3 ExoPlayer, which plays the built-in player's IPTV and DRM streams. It replaces Airtel's home with rows for live TV, recent channels and apps, adds a channel browser for Airtel TV, your own IPTV playlists and the TV provider subscriptions you already pay for, and puts a voice assistant on the remote's mic button that can tune channels, open apps and work the TV for you.

![TV Home home screen](media/home.png)

## Demo video

https://github.com/user-attachments/assets/8c4a3feb-66af-4c16-8ff6-f1f2e3f75cc0

The clip is also stored here: [media/peak-customization-edit.mp4](media/peak-customization-edit.mp4).

| Stock Airtel Xstream Home | TV Home |
| --- | --- |
| ![Stock Airtel Xstream Home](media/before-stock.png) | ![TV Home](media/home.png) |

## Screenshots

| | |
| --- | --- |
| ![Home](media/home.png) | ![Channel browser](media/channels.png) |
| Home | Channel browser |
| ![Channel search](media/search.png) | ![Built-in player](media/player.png) |
| Channel search | Built-in player |
| ![Player guide](media/guide.png) | ![Settings](media/settings.png) |
| Player guide and catch-up | Settings |
| ![Settings, TV channels](media/settings-channels.png) | |
| Settings > TV channels | |

## What's new in 2.3

- Runs on other Android TV and Google TV devices (JioSTB, Chromecast with Google TV, Mi Box and other boxes), not only the Airtel Xstream box. TV Home checks for Airtel's TV app (`com.airtel.tv`): without it, Airtel TV, its channels, range tabs, guide and preset favourites are left out, and Live TV, typed numbers, search and the assistant use your IPTV sources and TV providers. With no source yet, Home and the channel browser lead to adding one. Nothing changes on the Airtel box.
- TV Home appears in the device's apps list, so it can be opened without being the home app.
- The audio language picked in the player's Options stays when the stream reconnects.

## What's new in 2.2.1

- Search sorts the list: matching channels move to the top, best first, and the rest of the list follows dimmed. Clearing the search restores the usual order.
- TV provider channels (Tata Play, JioTV, SunNXT, ZEE5, JioHotstar) always play in TV Home's own player. They no longer hand off to Kodi, which can't play them without the provider's session. Kodi and VLC stay available from Options.
- DRM channels get 15 seconds to show their first picture before the player gives up, instead of 5.

## What's new in 2.2

From [issue #2](https://github.com/rickjoeantony/tvhome/issues/2), a better channel picker:

- Favourite lists: create, rename, delete and reorder lists, each with its own tab and order. Hold OK on a channel to pick its lists; on a list's tab, Menu picks a channel up to move it (OK saves, Back cancels). Existing favourites move into the first list, and lists are part of Export/Import (older backups still import).
- Channel-number range tabs after All (for example Tamil 745 to 810), set in a small table in `ChannelStore.java`.
- The channel grid wraps around, like a snake across rows and from the last channel to the first; Back returns to the tabs.
- Dial and search jump to the match within the full list instead of filtering it; CH+/CH- step through search matches.
- Auto-tune typed numbers (Settings > TV channels): tunes 3 seconds after the last digit, Back cancels.
- Hold Back for about a second to go to the previous channel, in TV Home's player, on Home and in Airtel's own live player. A short Back works as before.
- Home keeps its focus and scroll position when you come back from Airtel or another app; pressing Home on Home still goes to the top.

## What's new in 2.1

2.1 is the first public release since 2.0. Its version code is 28: the builds made between the two were internal, numbered 2.1 to 2.25 (version codes 3 to 27), and never published.

- Your own IPTV sources (M3U, Xtream Codes, Stalker) and TV providers (SunNXT, JioTV, Tata Play, ZEE5, JioHotstar) next to Airtel TV.
- A built-in player with Widevine and ClearKey through the TV's own DRM, catch-up, a programme guide, VOD controls, video quality and audio tracks.
- XMLTV guides for M3U playlists, so their channels get now and next, the guide and catch-up picks.
- A Default source setting: Home's Live TV tile, typed channel numbers and the channel browser open on the source you pick.
- A reworked channel browser: a header that describes the focused channel with what's on now, a source chip, search that follows the source or covers all sources, and empty states that say what to do.
- Settings in two panes: a category rail and the page beside it, with one TV channels page for every source.
- The voice assistant: speech input, spoken replies, skills, a scheduler for sleep timers and reminders, and an Unrestricted mode for people who want it to change anything.

## Features

- **Home rows**: Live TV, assistant suggestions, Continue (recent channels and apps), My apps and All apps. Rows can be hidden and reordered; themes, accent colours, wallpapers, corner radius, UI scale, focus zoom, glow, clock styles and an idle clock are in Settings > Look & feel and Settings > Home.
- **Live TV and the Default source**: Settings > TV channels > Default source picks Airtel TV, a signed-in TV provider or an IPTV source. The Live TV tile resumes the last channel played from it (or opens the channel browser on it), and digits typed on Home tune that source's channel numbers. CH+ and CH- step through Airtel favourites.
- **Channel browser and search**: every channel of the shown source by genre or group, with logos, favourites (hold OK), recent channels and number entry. The header shows the focused channel's number, group, catch-up days and what's on now. Search covers the source shown, or all sources with one key; results from several sources are tagged.
- **IPTV sources**: M3U playlists, Xtream Codes accounts and Stalker portals, each with its own User-Agent template, Referer, Origin and headers, and XMLTV guides for M3U playlists (x-tvg-url or a guide URL per source). Catch-up from M3U catch-up templates and Xtream and Stalker archives.
- **TV providers**: SunNXT, JioTV, Tata Play, ZEE5 and JioHotstar, signed in with your own subscriptions (mobile number or email, OTP or password). Their live channels list and play like any other source; JioTV and Tata Play add catch-up.
- **Built-in player**: ExoPlayer with Android MediaPlayer as fallback; Widevine and ClearKey through the TV's own CDM; a channel banner with now and next; zapping, channel and group lists; a guide with day tabs and catch-up; VOD and catch-up pause, skip and a timeline; video quality (Auto, 1080p, 720p, 480p), audio and subtitle tracks, picture fit. It remembers the player that works for each channel.
- **VLC and Kodi fallback**: links the built-in player can't take (UDP, RTMP, Smooth Streaming, PlayReady) open in VLC or Kodi with the source's headers. TV provider channels always stay in the built-in player.
- **Voice assistant**: the remote's mic button opens a panel that listens (Google's recognizer or Groq, Deepgram, Gemini or Sarvam), sends the request to the AI provider you choose (Claude compatible, OpenAI compatible, OpenRouter, Kilo Code, OpenCode) and drives the TV through tools: tune channels, open apps and searches, read and press what's on screen, set volume, schedule a sleep timer or reminder. Simple requests run at once without the AI. It speaks replies with the TV's voices or Sarvam's.
- **Home key**: an accessibility service brings TV Home back when the remote's Home key opens Airtel's home. It reads nothing on screen.

## Requirements

- An Android TV or Google TV device with Android 8.0 or newer. TV Home is built and tested on the Airtel Xstream box (Android 14, 1920x1080 at 320 dpi) and on an emulator; other devices are untested.
- On the Airtel Xstream box: Airtel's Xstream TV app (`com.airtel.tv`) installed and enabled. Airtel's live TV, its tuner and the channel list live in that app; never disable or uninstall it, or TV Home treats the box as another device and hides Airtel TV. TV Home stays in front without disabling anything.
- On other devices: an IPTV playlist or a TV provider subscription for live TV.
- A computer with `adb` to install it and grant its permissions.
- To build: JDK 11 or newer, the Android SDK with build-tools 36.1.0 and platform android-35, `curl`, `unzip` and `sha256sum`.

## Download

- [TV Home 2.3 APK](https://github.com/rickjoeantony/tvhome/releases/download/v2.3/TV-Home-2.3.apk)
- [TV Home 2.3 source ZIP](https://github.com/rickjoeantony/tvhome/releases/download/v2.3/TV-Home-2.3-source.zip)

## Install

Turn on network debugging in the box's Developer options, then connect from the computer and accept "Allow debugging?" on the TV:

```sh
export ANDROID_SERIAL=BOX_IP:5555
adb connect "$ANDROID_SERIAL"
adb install -r TV-Home-2.3.apk
```

Grant what it uses. Without these TV Home still opens apps and channels, but channel names, custom wallpapers, the Continue row's apps and the assistant's voice and settings stay off:

```sh
for p in READ_TV_LISTINGS READ_MEDIA_IMAGES RECORD_AUDIO WRITE_SECURE_SETTINGS; do
    adb shell pm grant dev.tvhome android.permission.$p
done
adb shell appops set dev.tvhome GET_USAGE_STATS allow
adb shell appops set dev.tvhome WRITE_SETTINGS allow
```

Make it the home app, turn on its two accessibility services (the Home key helper, and the assistant's screen control), and give it the assistant role so the mic button opens it. The services setting replaces the whole list, so add any service you already use to it, or turn them on in Settings > Accessibility instead:

```sh
adb shell cmd role add-role-holder --user 0 android.app.role.HOME dev.tvhome 0
adb shell settings put secure enabled_accessibility_services dev.tvhome/.HomeKeyService:dev.tvhome/.AgentService
adb shell settings put secure accessibility_enabled 1
adb shell cmd role add-role-holder --user 0 android.app.role.ASSISTANT dev.tvhome 0
adb shell am start -n dev.tvhome/.HomeActivity
```

With `ANDROID_SERIAL` set, `tools/assistant-setup.sh TV-Home-2.3.apk` does the install, grants, accessibility services and assistant role in one go, keeping services that are already on; `tools/assistant-setup.sh --restore-google` gives the mic button back to Google Assistant. Airtel's home keeps a higher priority for the Home intent, so the Home key helper is what brings TV Home back; keep the Airtel app enabled. On other devices the same helper brings TV Home back over the device's own launcher; without it, open TV Home from the apps list.

## Setting it up from a computer

Typing links, logins and API keys with a remote is slow, so two scripts send them over adb. They talk to receivers that only adb can reach. Keep real credentials out of your shell history (read them from a file or a prompt).

The assistant's AI provider:

```sh
tools/assistant-config.sh openrouter YOUR_KEY openrouter/auto
tools/assistant-config.sh kilo                      # Kilo Code's free models need no key
tools/assistant-config.sh openai http://OLLAMA_HOST:11434/v1 KEY llama3.2   # any OpenAI-compatible server
tools/assistant-config.sh speech groq YOUR_GROQ_KEY  # cloud speech input
```

IPTV sources and TV providers (example values only):

```sh
tools/iptv-config.sh add-m3u 'My playlist' http://example.com/playlist.m3u --epg http://example.com/guide.xml
tools/iptv-config.sh add-xtream 'My Xtream' http://example.com:8080 USER PASS
tools/iptv-config.sh add-stalker 'My portal' http://example.com/stalker_portal/c/ 00:1A:79:XX:XX:XX
tools/iptv-config.sh ls                              # accounts and links come back masked
tools/iptv-config.sh providers
tools/iptv-config.sh provider-otp jiotv 9XXXXXXXXX   # texts a code to your number
tools/iptv-config.sh provider-verify jiotv CODE
```

Run either script without arguments for every option. On the TV the same settings are under Settings > TV channels and Settings > Assistant.

## Using it

- Home: the D-pad moves, OK opens, holding OK (or Options) opens a tile's menu. Digits then OK tune a channel. Holding Back plays the last channel watched. The remote's Settings key opens TV Home Settings.
- Settings: UP and DOWN pick a category on the left, RIGHT or OK enters its page, LEFT at the page's edge goes back to the categories, BACK goes up a page and then closes.
- Channel browser: OK watches, holding OK picks the channel's favourite lists (on a list's tab it removes the channel), Menu on a list's card moves it and Menu on a list's tab manages lists, digits jump to a number, Back goes to the tabs and then closes, Menu elsewhere picks another source.
- Player: OK opens the channel list on live TV and pauses VOD and catch-up; LEFT shows groups (or skips back on VOD); Menu opens the options; Info shows the banner; BACK closes the innermost thing, then the player; holding BACK switches to the previous channel.
- Assistant: press the mic button and speak, or type in the panel. Settings > Assistant > Behaviour > Unrestricted mode (off by default) lets it run commands that change TV Home itself after you say yes on screen, and stops it refusing device requests; risky commands still ask first.

## Building

```sh
tools/fetch-libs.sh      # Media3 ExoPlayer 1.11.2 and its run-time jars, pinned by SHA-256, into libs/
./build.sh               # aapt2, javac, d8, zipalign, apksigner -> build/tvhome.apk
BUILD_DIR=build-test ./build.sh   # a separate output directory
```

`build.sh` runs `fetch-libs.sh` itself when `libs/` is missing. It reads the SDK from `ANDROID_HOME` (default `~/Android/Sdk`) and signs with `tvhome.keystore`, which it creates if missing. An APK signed with a different key can't update an installed TV Home: uninstall first, which loses its settings.

## What it does not do

- No DRM circumvention. Protected streams play only through the TV's own Widevine or ClearKey CDM with the licence your provider issues. TV Home never extracts or ships keys, emulates a CDM or decrypts anything.
- No recording or downloading of protected streams. Widevine on this box is L1, so protected video stays in the secure path (screenshots show it black), and TV Home has no recording or download feature.
- No playlists or accounts. It ships no IPTV sources and suggests none; TV providers play only the subscriptions you sign in with.
- It doesn't replace Airtel's app. Airtel's live TV still plays in Airtel's own player.

## Project layout

- `src/dev/tvhome/`: the Java source, one flat package (Home, channel browser, Settings, player, IPTV and provider clients, assistant).
- `res/`: drawables, strings, the accessibility and assistant service configs, and `res/raw/` with the assistant's skills and the TV manual.
- `AndroidManifest.xml`, `build.sh`: manifest and build script. The signing key `tvhome.keystore` stays local (git ignores it); `build.sh` creates one on first run.
- `tools/`: `fetch-libs.sh`, `assistant-setup.sh`, `assistant-config.sh`, `iptv-config.sh` and `sync-manual.sh`.
- `DESIGN.md`: layout grid, focus, motion, typography, colour and the channel browser and Settings specs.
- `media/`: demo video and screenshots.
