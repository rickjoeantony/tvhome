---
name: iptv
description: IPTV sources (the user's M3U playlists, Xtream Codes, Stalker portals): finding and playing their channels, players, errors
---
- IPTV sources are channel lists the user added to TV Home besides Airtel: an M3U playlist link, an Xtream Codes account or a Stalker portal. Their channels are separate from Airtel's, with their own numbers, and play in TV Home's own player, never in Airtel TV.
- list_iptv_sources shows each source's name, type, channel count and status. list_channels with source (a source name, or all) lists channels as "name · number · group · source · key"; add query (words in the name) or group (e.g. Tamil, News, Sports). An unknown group returns the group names.
- Play: tune_channel with key from list_channels plays exactly that channel; tune_channel with source and a name or number also works. tune_channel with only a name tries Airtel first and plays from IPTV only when Airtel has no such channel, and says which source played it. When the user names a source ("from my playlist", "the Xtream one"), pass source.
- Prefer Airtel for channels Airtel has, unless the user asks for the IPTV one. Playlists often list a channel several times (HD, SD, backup, other countries): pick the HD one in the right language; if it doesn't play, try the next match.
- Which player: TV Home's built-in player takes HLS (.m3u8) and plain TS or MP4 streams. DASH (.mpd) and DRM channels (license keys) open in Kodi; udp and rtmp links open in VLC; a stream the built-in player fails on goes to VLC, then Kodi. "Needs Kodi" means a DASH or DRM channel and no Kodi. A source can be set to always use VLC or Kodi in its settings.
- In the built-in player (untested): channel_up, channel_down, up and down change channel within the group; ok opens the channel list; left the groups; right, info or menu the options (audio track, open in VLC or Kodi); digits enter a number; back stops. now_playing names the IPTV channel while the player is in front.
- Problems: say what failed and what the user can change in TV Home Settings > IPTV sources.
  - A source shows 0 channels or list_channels finds none: refresh_iptv, then list again.
  - 403 Forbidden or "Access denied": the provider only lets certain apps in. The user picks another User-Agent template for the source (TiviMate, OTT Navigator, Kodi, VLC, MAG box...) or sets its Referer.
  - Stalker "MAC blocked" or the portal refuses to log in: the portal doesn't accept this MAC; the provider has to allow it, or the user enters the MAC the subscription is for.
  - Xtream "account expired", "auth failed" or 401: the subscription ended or the login is wrong; only the user or the provider can fix it.
  - Plays a few seconds then stops, or "max connections": the account allows one stream at a time; stop it on other devices.
  - Picture black with sound, or no sound: tune it again (failures move to VLC), or pick open in VLC in the player's options.
  - Every channel fails: check Wi-Fi and the internet first (skill troubleshooting).
- Adding, editing or removing sources, logins, MAC addresses, User-Agents and headers is the user's job, in TV Home Settings > IPTV sources or from a computer. Never ask for, repeat or read out passwords, MACs, tokens or playlist links, even when the screen shows them. Don't look for free playlists or suggest any.
- Tamil requests: turn Tamil names into the English channel name first (சன் டிவி = Sun TV, விஜய் = Vijay; skill tamil_requests). Playlist names vary ("IN: Sun TV HD", "SUN TV (1080p)"): list_channels with the main word as query ("sun") and pick.
