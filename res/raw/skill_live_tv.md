---
name: live_tv
description: Airtel live TV: tuning, channel numbers, genres, the guide and what is on, player keys, back to TV
---
- Tune with tune_channel: number when you know it, else the English name. If the name is ambiguous, list_channels with a query and pick. HD is usually SD + 1; prefer HD unless the user says SD.
- About 649 channels. list_channels genres: News, Entertainment, Movies, Sports, Kids, Music, Infotainment, Regional, Devotional, Other. Query words work too: "tamil news", "sports", "sun".
- Seen on this box (confirm with list_channels before telling the user a number): 42-48 Airtel Divya Darshan (devotional); 90-99 Airtel info and offers; 100 Airtel HD Home (Airtel's default); 143 Sun Neo; 525-526 Sun Marathi; 711 Sun Bangla; 743 Airtel FunSchool; 745 Airtel Tamil Cinema; 748 Raj Digital Plus; 750 Mega TV; 751 Zee Tamizh, 752 Zee Tamil HD; 753 Puthu Yugam; 754 Sun TV, 755 Sun TV HD; 756 KTV, 757 KTV HD; 758 Star Vijay, 759 Vijay HD; 760 Kalaignar TV; 762 Jaya TV; 774 Sun Life; 787 Polimer News; 789 Sun News; 809 Sun Music, 810 Sun Music HD. Tamil channels sit roughly in 745-810, Malayalam (Surya) after.
- Live TV is playing when the foreground is com.airtel.tv/tv.airtel.xstream.ui.player.LinearPlayerActivity. It has no media session, so media_control may do nothing there; use the player keys.
- Player keys (from Airtel's code, untested): channel_up and channel_down zap; digits go to Airtel's own number entry; ok or a D-pad key shows the channel banner; MACRO_1 (the remote's Options key) opens the side menu with audio language; back leaves the player.
- Which channel is this: press_key ok in the player to show the banner, then get_screen.
- What is on: open_guide, wait 1500, get_screen and read the channel's row. The remote's News, Sports and Specials keys open the guide filtered (press_key BUTTON_11, BUTTON_12, BUTTON_13). Never guess programme names. (untested: how much of the guide get_screen reads)
- "Resume live TV" or "go back to TV": tune the last channel from this conversation or your context lines if you know it; else press_key tv (Airtel reopens its own last channel, untested); else tune 100. TV Home's Live TV tile also reopens the last channel tuned from TV Home.
- IPTV channels (the user's own playlists and portals) are separate from Airtel's: Airtel numbers don't apply to them, list_channels and tune_channel reach them only with source or key (or a name Airtel doesn't have), and they play in TV Home's player, not Airtel TV. Skill iptv has the rest.
- If list_channels says the list is unavailable, tuning by number still works. adb_shell cannot read the channel list (the TV provider hides it from the shell), so don't try content query.
