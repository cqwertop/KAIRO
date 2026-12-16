# Changelog

## 0.10.0-beta.6 (2026-12-16) - beta

### Added
- **Android companion app and home-screen widget.** Send typed or dictated prompts to desktop KAIRO, view status,
  and control mute/stop. Pairing uses a one-time code over a private VPN with explicit host and client IP allowlists.
- The Android app requires desktop KAIRO and does not yet automate other Android apps or access phone-local files.

## 0.10.0-beta.5 (2026-12-15) - beta

### Added
- **SOLIDWORKS helper.** KAIRO controls SOLIDWORKS through its automation API (tested with SOLIDWORKS 2026):
  - "Make a 40 by 20 by 5 mm block" / "a 12 mm cylinder 40 long" - modelled with real, editable dimensions.
  - "Make it 8 mm thick" - reads the dimensions and changes the right one, then rebuilds.
  - "What features does this have?", "how heavy is it?" (mass, volume, surface area, material).
  - Suppress or unsuppress features; front, top, isometric and other views; zoom to fit; rebuild.
  - New part, assembly or drawing; open a part; save (naming a new one); close (asks before losing changes).
  - Export to STL, STEP, IGES, PDF, DXF, DWG, 3MF, Parasolid or PNG.
  - "Send it to the 3D printer" - exports an STL and opens it in Bambu Studio to slice and print.
  - For anything else (fillets, sketches, mates...) KAIRO walks you through it.

## 0.10.0-beta.4 (2026-12-15) - beta

### Added
- **Steam:** "launch <game>" starts any installed Steam game (all library folders), lists installed games, opens
  the store, library or friends.
- **Discord:** jump to a friend, channel or server ("go to general"), write a message (left unsent until you say
  yes), mute and deafen yourself.
- **Spotify:** "play lofi on Spotify" searches and starts the top result.
- **WhatsApp:** open a chat with a number and write a message (unsent until you say yes).
- **Windows Settings:** opens the right page - wifi, bluetooth, display, sound, do not disturb, wallpaper, dark mode,
  Windows Update and about 50 more.
- **VS Code:** open a project folder or file.
- For every other app (SOLIDWORKS, DaVinci Resolve, Office, OBS, Unity, GIMP, Audacity, CapCut, Bambu Studio...)
  KAIRO brings it to the front and uses its keyboard shortcuts, or explains how to do something.

### Fixed
- Key presses now reach apps like Discord, and bringing a window to the front no longer opens its menu.

## 0.10.0-beta.3 (2026-12-15) - beta

### Added
- **Browser control.** KAIRO has its own browser window (your installed Edge or Chrome, with its own profile) that it
  drives itself: search, read pages, click, type into forms, go back. Sign in to a site there once and it stays
  signed in. Anything that buys, pays, sends, posts or deletes needs your OK first, and it never types passwords or
  card details.
- **Emails.** "Email my teacher that I'll be late" writes the whole email and opens it as a Gmail draft (or Outlook,
  or your mail app - setting `email_service`). KAIRO never sends it; you check it and press Send.
- **Typing and keys in any app**, e.g. "type hello everyone in my Word document", "press control S".
- **Windows:** list them, bring one to the front, minimize, maximize or close it.
- **Clipboard:** "fix the grammar in what I copied", "copy that".
- **Files:** find files by name in your Desktop, Documents, Downloads, Pictures, Videos and Music (and OneDrive) and
  open them; programs and scripts need your OK.
- **Documents:** long answers (essays, plans, code) are saved in Documents\KAIRO and opened, instead of read aloud.

### Changed
- KAIRO can take more steps per request (up to 16), for multi-step jobs in the browser.
- The installer is bigger (about 100 MB more) because it includes the browser-control engine.

## 0.10.0-beta.2 (2026-12-13) - beta

### Fixed
- **KAIRO couldn't open apps or do anything with some OpenAI models** (e.g. `gpt-6.3-astra`). Those models only accept
  tools through OpenAI's newer `/v1/responses` API, and KAIRO took the refusal to mean "this model can't use tools",
  so it switched to chat only and answered "I can't do that" to everything. It now switches to the Responses API
  when OpenAI says so. It also only turns tools off when an error really means the model has none, logs the real
  reason, and tells you once ("the AI model I'm set to use can't use tools... choose a different model in Settings")
  instead of making excuses.

### Added
- **Opening web apps by name.** "Open Google Calendar", "open Gmail", "open Google Docs" etc. open the site in your
  browser when there's no installed app with that name. "Open Google" opens google.com rather than Chrome.
- **Better app-name matching:** "VS Code", "Minecraft Bedrock" / "Minecraft Java", "Roblox", "the Spotify app"...
  "Minecraft" opens the Minecraft Launcher.
- **Dashboard in your web browser** (`dashboard.py`, `dashboard.html`). Right-click KAIRO's panel and choose
  **Open dashboard**, or say "Kairo, open the dashboard". It shows KAIRO's live status, everything it heard, said
  and did (including each tool it used), and a box to type commands. You can add, tick off and delete tasks and
  homework, reminders and memories, read your notes, and see CPU, memory, disk and battery.
  It's only reachable from your own computer, and only with the key in the link KAIRO opens, so other websites
  and other devices on your network can't read it or send it commands.
  Settings: `"dashboard": {"enabled": true, "port": 8765}`.
- **KAIRO no longer answers videos.** While another app is playing sound (a video, music, a game), KAIRO only
  answers when you say "Kairo" first: no follow-ups without the name, and "always" mode waits for the name too.
  The panel shows "Sound playing - say 'Kairo' first" meanwhile. Works on Windows and Linux (PulseAudio /
  PipeWire); on macOS nothing changes. Turn it off with `"ignore_media_audio": false` (e.g. with headphones).
- Every tool KAIRO uses is now written to `kairo.log` (`Tool: open_application(name='spotify')`).

## 0.10.0-beta.1 (2026-11-26) - beta

### Added
- **Automatic updates from GitHub Releases** (`updater.py`, `update_ui.py`). KAIRO checks a minute after it starts
  and every 12 hours, and shows "Update ... : right-click > Check for updates" on its panel when there's a new
  version. **Check for updates...** in the panel's right-click menu checks right away. Installing downloads the
  right file for your install (the `.msixbundle` for the MSIX package, `KAIRO-Setup-*.exe` for the Windows
  installer), checks it against the SHA-256 checksum GitHub publishes, and opens it. Windows then checks the
  signature and installs it. Running from source, it links to the release page instead.
- **Beta channel:** if you're on a beta you're offered newer betas and the final release; if you're on a final
  release you only get final releases. Change it with `"updates": {"include_beta": true}` in `settings.json`, or
  turn checking off with `"check_automatically": false`.

### Changed
- Version numbers: betas are `X.Y.Z-beta.N` and sort before `X.Y.Z`. The MSIX package version is `X.Y.Z.N` for a
  beta and `X.Y.Z.1000` for the final release, so Windows can upgrade from a beta to the final release.

### Not changed
- Using a Claude Pro/Max plan is still only available when running KAIRO from source on your own PC. Anthropic
  doesn't allow third-party apps to offer claude.ai sign-in or plan usage limits without its approval, so the
  installed app uses API keys (or a free local model with Ollama, which the setup guide already supports).

## 0.9.1 (2026-11-24) - renamed to KAIRO

### Changed
- **The assistant is now called KAIRO** (it was JARVIS). The wake word is "Kairo"; common mis-hearings such as
  "Cairo" also work. Program, installer, MSIX package, files, data folder and docs all use the new name.

### Upgrading from JARVIS
- Your data folder (`%LOCALAPPDATA%\JARVIS` on Windows) is moved to `%LOCALAPPDATA%\KAIRO` the first time KAIRO runs.
- API keys saved under "JARVIS" in the system password store are moved to "KAIRO" the first time they're used.
- The Windows installer upgrades a JARVIS install in place: it removes the old JARVIS program folder and shortcuts,
  and keeps start at login on if it was on.
- If you changed `wake_words` or `assistant_name` in your own `settings.json`, update those to the new name.

## Session 2 (2026-11-23), branch `dev/session-1`

### Fixed
- A hidden panel (right-click → Hide this panel) could only come back by restarting KAIRO. Now **Ctrl+Alt+H**
  toggles it, and opening KAIRO again (Start menu, Windows search) shows the running copy's panel instead.
  `install_startup.py` adds a **KAIRO** Start menu entry for source installs.
- A flaky provider test: the fake server closed connections with unread data, which resets them on Windows.

### Added
- **Other companies' AI services:** OpenAI, Google Gemini, OpenRouter, Groq, Mistral, DeepSeek, xAI, or any
  OpenAI-compatible API (`providers.py`, `brains.OpenAICompatBrain`, backend `online`). Tools work through standard
  function calling. Models without tool support still talk. API errors are explained in plain words.
- **Setup guide** (`installer/kairo_setup.py`): system check, AI choice with a provider picker, official key
  links, free key check, model list, microphone test, voice samples, listening modes, real download progress with
  Retry/Skip/Cancel. Keys go to the OS keyring (`credentials.py`).
- **Packaged app** (`kairo_app.py`, `packaging/kairo.spec`) with `--selftest`, `--setup` and `--remove-user-data`.
- **Windows installer** (Inno Setup): per-user, no admin, Start menu and desktop shortcuts, optional start at login,
  upgrades keep data, and the uninstaller asks before deleting data.
- **macOS and Linux:** `platform_support.py` adapters, the `.dmg` build script, `.deb` and `.tar.gz` build scripts,
  and a GitHub Actions workflow. **Untested on real machines.**
- Per-user data folders (`paths.py`), `KAIRO_HOME` override, icons, version info.
- Beginner docs: `docs/INSTALLATION.md`, `docs/AI-SERVICES.md`, `docs/TROUBLESHOOTING.md`, `docs/BUILDING.md`.
- Tests for providers and the OpenAI-compatible brain (fake local server). 53 tests in total.

### Changed
- The "Claude plan" option is only offered when running from source (personal use), not in packaged installers.

## Session 1 (2026-11-23), branch `dev/session-1`

### Added
- **Conversation mode:** say "Kairo" once, then follow up without the name for 20 s (configurable).
  Also `wake_word`, `always` and `push_to_talk` modes.
- **Background-speech filtering:** speech that isn't addressed to KAIRO by name goes to the AI marked "maybe",
  and the AI stays silent if it was meant for someone else.
- **Interrupting KAIRO:** say "stop" or "Kairo, <new request>" while it talks. Speech output can be stopped in
  under 0.1 s.
- **On-screen status panel** (listening indicator) with MUTE / STOP / TALK buttons. Global hotkeys
  Ctrl+Alt+M / S / J.
- **Mute** fully closes the microphone.
- **Long-term memory** (`remember`, `recall`, `forget`, `list_all_memories`) with semantic search through the local
  `embeddinggemma`.
- **Tasks and school tracking** (`add_task`, `list_tasks`, `complete_task`, `delete_task`) with due dates and
  overdue flags.
- **Local AI backend (Ollama)** with tool calling, plus **automatic fallback** when Claude is offline or out of usage.
- **Settings file** `data/settings.json` covering voice, personality, listen mode, backends and hotkeys.
- **Health check** (`health_check.py`) with desktop notifications.
- **46 automated tests**, git repository, `requirements.txt`, and the README, ARCHITECTURE and ROADMAP docs.

### Fixed
- Background speech that mentioned "Kairo" ran as a command. From the old log: "Amazon Kairo" opened Amazon,
  and "11 Kairo", "Ray Kairo" and "Kairo G" produced confused replies.
- "Hey Kairo" + pause + command lost the command. KAIRO was saying "Yes, sir?" while you spoke. It now beeps and
  listens.
- Glitches from the recognition service (JSONDecodeError) were treated as microphone failures, which caused a
  5-second pause and a recalibration each time.
- A failed internet connection logged a warning on every phrase (46 lines). This is now limited to one warning every
  5 minutes.
- The log file grew forever. It now rotates at 1 MB.
- `close_application` with a 1–2 letter name could kill many unrelated programs. Short names are now refused.
- `read_notes(0)` returned every note.
- The one-off MCI error 277 on playback is now retried once.
- Personal files (`notes.txt`, `reminders.json`) moved to `data/`, which git ignores.
