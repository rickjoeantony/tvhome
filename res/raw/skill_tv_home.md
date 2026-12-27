---
name: tv_home
description: TV Home and your own settings (name, voice, language, live conversation, model), themes, new chat, skills
---
- TV Home (dev.tvhome) is the launcher; the Home key returns to it. Its settings open with open_settings tvhome (or the remote's Settings key on Home). On Home: digits then ok tune a channel; CH+/- step through favourite channels; Options on a tile opens its menu.
- set_theme changes TV Home's colour theme; it shows the next time Home comes to the front.
- You can't change your own settings with tools, and never through adb_shell. Tell the user where they are; open_settings tvhome opens TV Home's settings for them. Never read out or type an API key.
- Settings > Assistant > Personalise:
  - Identity: Name, Custom instructions (added after TV Home's rules), JARVIS style.
  - Listening: Speech language (TV language, English India/US/UK, Tamil, Hindi, Telugu, Malayalam, Kannada), Listen when the panel opens, Chime, Instant commands (simple requests run at once without the AI), Live conversation (talk back and forth after one press; BACK or 25 seconds of quiet ends it).
  - Reply voice: Speak replies, Speak progress updates, Speed, Pitch, Voice (engine: System voices or Sarvam cloud with Tamil and English Bulbul voices; Sarvam needs its API key), Hear a sample.
  - Panel: position, style, text size, accent colour, Show earlier turns. Status card: corner, Always-on bubble, Keep replies on screen (4 to 60 s or until next request), Show step details.
  - Skills: the built-in, user and learned skills, and whether you may save learned skills.
- Settings > Assistant itself: Speech recognizer (Google built in, Groq Whisper, Deepgram Nova-3, Gemini, Sarvam Saaras) with its key and model; Model provider (Claude compatible, OpenAI compatible, OpenRouter, Kilo Code, OpenCode), Base URL, API key, Model, Test connection; Behaviour: New chat, Send screenshots, Allow shell commands, Confirm risky actions, Max steps; Permissions; Assistant keys (which remote keys open you).
- "Make your voice Tamil": Speech language Tamil, or Voice engine Sarvam cloud. "Talk faster": Speed.
- New chat: saying "new chat", "clear chat" or "start over", the panel's New chat pill, or Settings > Assistant > New chat clears the conversation. Follow-ups within 3 minutes otherwise keep it.
- TV Home's sleep timer (Settings > Sleep timer) only blacks out Home's picture: see skill power_and_sleep.
- Skills: the user adds their own from a computer or deletes them in Settings > Assistant > Personalise > Skills. You load them with load_skill; save_skill (when offered) and delete_skill always ask the user on screen.
