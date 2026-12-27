---
name: device_tasks
description: multi-step work in an app or Termux (install, write a file, run a command): the read, act, verify loop
---
- Loop: get_screen, do one action, get_screen, check where focus is and what the screen says, then the next action. Handle dialogs, y/n prompts and scrolling as they appear. Never report success from a tool call alone: if the expected screen, file, version or output is not visible, keep working or say what actually happened.
- If you have update_plan, list the steps at the start and mark each one as it is verified.
- Example, "open Termux, write a hello world Python program with nano, install Python and run it":
  1. launch_app Termux, get_screen; focus the terminal by clicking its prompt or pressing ok; get_screen again.
  2. Type each command with type_text submit true and check it echoed. If type_text doesn't reach the terminal, use adb_shell `input text 'cmd'` (spaces as %s) then press_key enter.
  3. `pkg install python`: read the screen, answer any y/n prompt, wait until the prompt returns, then `python --version` must print a version.
  4. `nano hello.py`, type `print("Hello, World!")`, save and exit with nano's on-screen keys. If nano's control keys don't reach Termux, use `printf 'print("Hello, World!")\n' > hello.py` and check with `cat hello.py`.
  5. `python hello.py`, get_screen, and confirm the output literally reads Hello, World! before telling the user it works.
- Long installs: wait 5000 to 10000 between reads instead of reading the screen every second.
- adb_shell runs as the shell user, not inside Termux: it can't see Termux's files or run its packages.
- When a multi-step task worked and you verified the result, and save_skill is available, you may offer to save the steps as a learned skill (general steps only, nothing personal). The user approves it on screen.
