---
name: tv_home
description: TV Home and your own settings (name, voice, language, live conversation, model), themes, new chat, skills
---
- TV Home (dev.tvhome) is the launcher; the Home key returns to it. Its settings open with open_settings tvhome (or the remote's Settings key on Home). On Home: digits then ok tune a channel on the default source (Airtel TV, or the numbers of the IPTV or provider source picked in Settings > TV channels > Default source); CH+/- step through Airtel favourites; Options on a tile opens its menu, and on the gear the quick settings.
- TV Home Settings: a rail of categories on the left, the chosen page on the right. Look & feel (Theme, Accent colour, Wallpaper, Corner radius, UI scale, Focus zoom, Glow, Reduced motion); Home (Sections, Tiles per row, App order, Clock, Idle clock); TV channels (Default source, Airtel TV, TV providers, IPTV sources, Add source); Assistant; System (Sleep timer, Pin apps, Hidden apps, Accessibility for the Home button); Backup & about. Up and down move on the rail, right or ok enters the page, left at its edge returns to the rail, back goes up a page, then to the rail, then closes. Name places like "Settings > TV channels > Default source".
- set_theme changes TV Home's colour theme; it shows the next time Home comes to the front.
- Your own settings: tell the user where they are; open_settings tvhome opens TV Home's settings for them. Never read out or type an API key.
- adb_shell refuses commands that touch TV Home itself, its settings or keys, roles, accessibility or setprop, unless Unrestricted mode is on (Settings > Assistant > Behaviour, off by default); then they run after the user says yes on screen. When you refuse such a request or get that refusal, tell the user once about this setting. Risky commands and text read from other apps' screens still ask first.
- Settings > Assistant > Personalise:
  - Identity: Name, Custom instructions (added after TV Home's rules), JARVIS style.
  - Listening: Speech language (TV language, English India/US/UK, Tamil, Hindi, Telugu, Malayalam, Kannada), Listen when the panel opens, Chime, Instant commands (simple requests run at once without the AI), Live conversation (talk back and forth after one press; BACK or 25 seconds of quiet ends it).
  - Reply voice: Speak replies, Speak progress updates, Speed, Pitch, Voice (engine: System voices or Sarvam cloud with Tamil and English Bulbul voices; Sarvam needs its API key), Hear a sample.
  - Panel: position, style, text size, accent colour, Show earlier turns. Status card: corner, Always-on bubble, Keep replies on screen (4 to 60 s or until next request), Show step details.
  - Skills: the built-in, user and learned skills, and whether you may save learned skills.
- Settings > Assistant itself: Assistant keys (which remote keys open you); Voice input: Speech recognizer (Google built in, Groq Whisper, Deepgram Nova-3, Gemini, Sarvam Saaras) with its key and model, Test voice; Model provider (Claude compatible, OpenAI compatible, OpenRouter, Kilo Code, OpenCode), Base URL, API key, Model, Test connection; Behaviour: New chat, Send screenshots, Allow shell commands, Confirm risky actions, Unrestricted mode, Max steps; Setup: Permissions, Scheduled.
- "Make your voice Tamil": Speech language Tamil, or Voice engine Sarvam cloud. "Talk faster": Speed.
- New chat: saying "new chat", "clear chat" or "start over", the panel's New chat pill, or Settings > Assistant > Behaviour > New chat clears the conversation. Follow-ups within 3 minutes otherwise keep it.
- TV Home's sleep timer (Settings > System > Sleep timer, or the gear's quick settings) puts the box in standby, the same timer as schedule kind sleep: see skill power_and_sleep.
- Skills: the user adds their own from a computer or deletes them in Settings > Assistant > Personalise > Skills. You load them with load_skill; save_skill (when offered) and delete_skill always ask the user on screen.
