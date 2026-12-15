"""Skills for specific apps that have a real way in (a link scheme, a command line or a library file):
Steam games, Discord, WhatsApp, Spotify, Windows Settings pages and VS Code.

Everything else (SOLIDWORKS, DaVinci Resolve, Office, OBS, Unity...) is handled by the general tools: KAIRO brings the
window to the front and uses the app's keyboard shortcuts (skills.py), and answers how-to questions itself.
Sending a message is never done without the user's OK.
"""
from __future__ import annotations

import difflib
import logging
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
from pathlib import Path

from anthropic import beta_tool

import skills

log = logging.getLogger("kairo.apps")
IS_WINDOWS = sys.platform == "win32"


def _launch(uri: str):
    if IS_WINDOWS:
        os.startfile(uri)  # noqa: S606 - opens a link with the app registered for it
    else:
        import webbrowser

        webbrowser.open(uri)


def _focus(program: str, wait: float = 8.0) -> bool:
    """Bring the program's main window to the front, waiting for it to appear."""
    end = time.monotonic() + wait
    while time.monotonic() < end:
        wins = [w for w in skills._windows() if w[2].lower() == program.lower()]
        if wins:
            skills.bring_to_front(wins[0][0])
            time.sleep(1.0)  # let the app take keyboard focus before keys arrive
            return True
        time.sleep(0.5)
    return False


# --------------------------------------------------------------------------- Steam

def steam_dir() -> Path | None:
    if IS_WINDOWS:
        try:
            import winreg

            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Valve\Steam") as k:
                return Path(winreg.QueryValueEx(k, "SteamPath")[0])
        except OSError:
            pass
        guess = Path(os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")) / "Steam"
    elif sys.platform == "darwin":
        guess = Path.home() / "Library" / "Application Support" / "Steam"
    else:
        guess = Path.home() / ".local" / "share" / "Steam"
    return guess if guess.exists() else None


def steam_games(root: Path | None) -> dict[str, str]:
    """{game name: appid} for every installed game in all Steam library folders."""
    if root is None:
        return {}
    libraries = {root}
    vdf = root / "steamapps" / "libraryfolders.vdf"
    if vdf.exists():
        for path in re.findall(r'"path"\s+"([^"]+)"', vdf.read_text(encoding="utf-8", errors="replace")):
            libraries.add(Path(path.replace("\\\\", "\\")))
    games = {}
    for lib in libraries:
        for acf in (lib / "steamapps").glob("appmanifest_*.acf"):
            text = acf.read_text(encoding="utf-8", errors="replace")
            name = re.search(r'"name"\s+"([^"]+)"', text)
            appid = re.search(r'"appid"\s+"(\d+)"', text)
            if name and appid and not re.search(r"redistributable|steamworks common|proton|steam linux runtime",
                                                name.group(1), re.I):
                games[name.group(1)] = appid.group(1)
    return games


def match_name(query: str, names: list[str]) -> str | None:
    q = re.sub(r"[^a-z0-9 ]", "", query.lower()).strip()
    simple = {re.sub(r"[^a-z0-9 ]", "", n.lower()).strip(): n for n in names}
    if q in simple:
        return simple[q]
    for key, n in simple.items():
        if q and (key.startswith(q) or q in key):
            return n
    squashed = {k.replace(" ", ""): n for k, n in simple.items()}
    if q.replace(" ", "") in squashed:
        return squashed[q.replace(" ", "")]
    close = difflib.get_close_matches(q, list(simple), n=1, cutoff=0.7)
    return simple[close[0]] if close else None


@beta_tool
def steam(action: str = "play", game: str = "") -> str:
    """Steam: launch an installed game, list installed games, or open a game's store page or the library.

    Args:
        action: "play" (launch an installed game), "list" (installed games), "store" (search the store for a game),
            "library" (open the Steam library) or "friends".
        game: The game's name, for play and store.
    """
    if action == "library":
        _launch("steam://nav/games")
        return "Opened the Steam library."
    if action == "friends":
        _launch("steam://open/friends")
        return "Opened Steam friends."
    if action == "store":
        _launch("steam://openurl/https://store.steampowered.com/search/?term=" + urllib.parse.quote_plus(game))
        return f"Searching the Steam store for {game}."
    root = steam_dir()
    if root is None:
        return "Steam isn't installed."
    games = steam_games(root)
    if action == "list":
        return ("Installed Steam games: " + ", ".join(sorted(games))) if games else "No Steam games are installed."
    name = match_name(game, list(games))
    if name is None:
        return (f"'{game}' isn't installed on Steam. Installed: {', '.join(sorted(games)) or 'none'}. "
                f"(It may be a non-Steam game: try open_application.)")
    _launch(f"steam://rungameid/{games[name]}")
    return f"Launching {name} through Steam."


# --------------------------------------------------------------------------- Discord

@beta_tool
def discord(action: str, target: str = "", message: str = "", confirmed: bool = False) -> str:
    """Discord desktop app: go to a friend's DM, a server channel or a voice channel, write a message, or mute or
    deafen yourself. Writing a message leaves it in the box UNSENT: tell the user what it says and ask if they want
    it sent; only if they say yes, call again with the same target and message and confirmed=true.

    Args:
        action: "go_to" (open a DM, channel or server - voice channels join the call), "message" (write a message
            to someone or a channel), "mute" (toggle your microphone), "deafen" (toggle sound), "open".
        target: For go_to and message: the friend's name, or the channel or server name, as you'd search for it.
        message: For message: the text to write.
        confirmed: True only once the user has said yes to sending this exact message.
    """
    if not IS_WINDOWS:
        return "The Discord skill only works on Windows for now."
    _launch("discord://-/channels/@me" if action == "open" else "discord://")
    if not _focus("Discord"):
        return "Discord didn't open. Is it installed and signed in?"
    if action == "open":
        return "Discord is open."
    if action == "mute":
        skills.press("ctrl+shift+m")
        return "Toggled your Discord microphone (mute)."
    if action == "deafen":
        skills.press("ctrl+shift+d")
        return "Toggled Discord deafen."
    if action not in ("go_to", "message") or not target.strip():
        return "Say who or which channel, e.g. action='message', target='Alex'."
    skills.press("ctrl+k")  # the quick switcher: finds friends, channels and servers by name
    time.sleep(0.6)
    skills.type_line(target.strip())
    time.sleep(1.2)
    skills.press("enter")
    time.sleep(1.2)
    if action == "go_to":
        return f"Opened '{target}' in Discord (the best match for that name)."
    if not message.strip():
        return f"Opened '{target}'. What should the message say?"
    skills.press("ctrl+a")  # replace anything already typed in the box
    skills.press("backspace")
    skills.type_line(message.strip())
    if not confirmed:
        return (f"Message written to '{target}' but NOT sent. Read it to the user and ask if you should send it; "
                f"if yes, call discord again with confirmed=true.")
    skills.press("enter")
    return f"Sent to {target}."


# --------------------------------------------------------------------------- WhatsApp

def whatsapp_link(phone: str, message: str) -> str:
    digits = re.sub(r"\D", "", phone)
    return "whatsapp://send?" + urllib.parse.urlencode({"phone": digits, "text": message},
                                                       quote_via=urllib.parse.quote)


@beta_tool
def whatsapp(phone: str, message: str, confirmed: bool = False) -> str:
    """WhatsApp desktop: open a chat with a phone number and write a message in it. It's left UNSENT unless
    confirmed - read it to the user and ask; if they say yes, call again with confirmed=true.
    WhatsApp needs a phone number with the country code (e.g. +1 555 123 4567); use recall to look up numbers the
    user has told you, and ask if you don't have one.

    Args:
        phone: The phone number with country code.
        message: The message to write.
        confirmed: True only once the user has said yes to sending this exact message.
    """
    digits = re.sub(r"\D", "", phone)
    if len(digits) < 8:
        return "I need their phone number with the country code to open a WhatsApp chat."
    _launch(whatsapp_link(digits, message))
    if not confirmed:
        return "WhatsApp chat opened with the message written but NOT sent. Ask the user whether to send it."
    if not IS_WINDOWS or not _focus("WhatsApp", wait=10):
        return "The message is written in WhatsApp; the user needs to press Send."
    time.sleep(1.5)
    skills.press("enter")
    return "Sent on WhatsApp."


# --------------------------------------------------------------------------- Spotify

def _uia():
    import comtypes
    import comtypes.client

    comtypes.CoInitialize()
    comtypes.client.GetModule("UIAutomationCore.dll")
    from comtypes.gen import UIAutomationClient as U

    return U, comtypes.client.CreateObject("{ff48dba4-60ef-4201-aa87-54103eef594e}", interface=U.IUIAutomation)


def pick_play_button(buttons: list[tuple[str, list[str]]]) -> int | None:
    """Index of the first Play button that belongs to the search results, not to the player bar.
    buttons: (name, ancestor names) in screen order."""
    for i, (name, ancestors) in enumerate(buttons):
        if not (name == "Play" or name.startswith("Play ")):
            continue
        if any(a in ("Player controls", "Now playing bar") for a in ancestors):
            continue
        return i
    return None


def _spotify_play_top_result(timeout: float = 10.0) -> bool:
    U, uia = _uia()
    walker = uia.ControlViewWalker
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        wins = [w for w in skills._windows() if w[2].lower() == "spotify"]
        if wins:
            root = uia.ElementFromHandle(wins[0][0])
            cond = uia.CreatePropertyCondition(U.UIA_ControlTypePropertyId, U.UIA_ButtonControlTypeId)
            found = root.FindAll(U.TreeScope_Descendants, cond)
            buttons, elements = [], []
            for i in range(found.Length):
                el = found.GetElement(i)
                name = el.CurrentName or ""
                if not name.startswith("Play"):
                    continue
                ancestors, parent = [], el
                for _ in range(8):
                    parent = walker.GetParentElement(parent)
                    if not parent:
                        break
                    ancestors.append(parent.CurrentName or "")
                buttons.append((name, ancestors))
                elements.append(el)
            pick = pick_play_button(buttons)
            if pick is not None:
                pattern = elements[pick].GetCurrentPattern(U.UIA_InvokePatternId)
                pattern.QueryInterface(U.IUIAutomationInvokePattern).Invoke()
                return True
        time.sleep(0.8)
    return False


@beta_tool
def spotify(query: str, play: bool = True) -> str:
    """Play something on the Spotify app: searches for a song, artist, album, playlist or podcast and starts the
    top result. With play=false it only shows the results. (Pause, skip and resume: use media_control.)

    Args:
        query: What to play, e.g. "lofi beats", "Taylor Swift", "Blinding Lights by The Weeknd".
        play: Start the top result (default) or just show the search results.
    """
    _launch("spotify:search:" + urllib.parse.quote(query.strip(), safe=""))
    if not play or not IS_WINDOWS:
        return f"Spotify is showing results for {query}."
    time.sleep(1.5)
    try:
        started = _spotify_play_top_result()
    except Exception as exc:  # noqa: BLE001 - accessibility not available: results are still showing
        log.warning("Spotify play: %r", exc)
        started = False
    if started:
        return f"Playing the top Spotify result for {query}."
    return f"Spotify is showing results for {query}, but I couldn't press Play - the user can pick one."


# --------------------------------------------------------------------------- Windows Settings

SETTINGS_PAGES = {
    "wifi": "network-wifi", "network": "network", "internet": "network", "vpn": "network-vpn",
    "airplane mode": "network-airplanemode", "hotspot": "network-mobilehotspot", "bluetooth": "bluetooth",
    "devices": "bluetooth", "printers": "printers", "mouse": "mousetouchpad", "touchpad": "devices-touchpad",
    "keyboard": "keyboard", "display": "display", "brightness": "display", "night light": "nightlight",
    "sound": "sound", "audio": "sound", "microphone": "sound", "notifications": "notifications",
    "do not disturb": "notifications", "focus": "focus", "battery": "batterysaver", "power": "powersleep",
    "storage": "storagesense", "apps": "appsfeatures", "installed apps": "appsfeatures",
    "default apps": "defaultapps", "startup apps": "startupapps", "background": "personalization-background",
    "wallpaper": "personalization-background", "personalization": "personalization", "themes": "themes",
    "colors": "colors", "dark mode": "colors", "lock screen": "lockscreen", "taskbar": "taskbar",
    "accounts": "yourinfo", "sign-in options": "signinoptions", "date and time": "dateandtime",
    "time": "dateandtime", "language": "regionlanguage", "region": "regionlanguage", "gaming": "gaming-gamebar",
    "game mode": "gaming-gamemode", "game bar": "gaming-gamebar", "accessibility": "easeofaccess",
    "privacy": "privacy", "camera privacy": "privacy-webcam", "microphone privacy": "privacy-microphone",
    "location": "privacy-location", "windows update": "windowsupdate", "update": "windowsupdate",
    "security": "windowsdefender", "recovery": "recovery", "about": "about", "system": "about",
    "multitasking": "multitasking", "clipboard": "clipboard", "projecting": "project", "graphics": "display-advancedgraphics",
}


@beta_tool
def open_settings(page: str) -> str:
    """Open a page of Windows Settings, e.g. wifi, bluetooth, display, sound, notifications, do not disturb,
    battery, storage, default apps, startup apps, wallpaper, dark mode, taskbar, windows update, privacy, gaming.

    Args:
        page: The settings page, in plain words.
    """
    if not IS_WINDOWS:
        return "Opening Settings pages only works on Windows."
    key = page.lower().strip().removesuffix(" settings")
    hit = SETTINGS_PAGES.get(key) or SETTINGS_PAGES.get(match_name(key, list(SETTINGS_PAGES)) or "")
    _launch(f"ms-settings:{hit or ''}")
    return f"Opened {key} settings." if hit else "Opened Settings (no exact page for that - it's on the home page)."


# --------------------------------------------------------------------------- VS Code

def vscode_cli() -> str | None:
    for name in ("code-insiders", "code"):
        found = shutil.which(name)
        if found:
            return found
    local = Path(os.environ.get("LOCALAPPDATA", "")) / "Programs"
    for exe in (local / "Microsoft VS Code Insiders" / "bin" / "code-insiders.cmd",
                local / "Microsoft VS Code" / "bin" / "code.cmd"):
        if exe.exists():
            return str(exe)
    return None


@beta_tool
def open_in_vscode(path: str) -> str:
    """Open a folder or file in VS Code (e.g. a project the user is working on). Use find_files to get the path.

    Args:
        path: Full path of the folder or file.
    """
    p = Path(path.strip().strip('"')).expanduser()
    if not p.exists():
        return f"There's nothing at {p}."
    cli = vscode_cli()
    if cli is None:
        return "VS Code isn't installed."
    subprocess.Popen([cli, str(p)], creationflags=skills.NO_WINDOW, shell=cli.endswith(".cmd"))
    return f"Opened {p.name} in VS Code."


TOOLS = [steam, discord, whatsapp, spotify, open_settings, open_in_vscode]
