"""More of KAIRO's abilities: email drafts, typing and keys in any app, windows, the clipboard, and finding, opening
and writing files. (Browser control is in browser.py; the original tools are in tools.py.)"""
from __future__ import annotations

import ctypes
import datetime as dt
import difflib
import logging
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.parse
import webbrowser
from pathlib import Path

from anthropic import beta_tool

import platform_support

log = logging.getLogger("kairo.skills")
IS_WINDOWS = sys.platform == "win32"
NO_WINDOW = 0x08000000 if IS_WINDOWS else 0  # CREATE_NO_WINDOW: no black console flashing up

email_service = "gmail"  # settings: "gmail", "outlook" or "default" (the PC's mail app)


def init(settings: dict):
    global email_service
    email_service = settings.get("email_service", "gmail")


# --------------------------------------------------------------------------- email

def email_url(to: str, subject: str, body: str, service: str) -> str:
    q = lambda d: urllib.parse.urlencode(d, quote_via=urllib.parse.quote)  # noqa: E731 - %20, not '+'
    if service == "gmail":
        return "https://mail.google.com/mail/?" + q({"view": "cm", "fs": "1", "to": to, "su": subject, "body": body})
    if service == "outlook":
        return "https://outlook.live.com/mail/0/deeplink/compose?" + q({"to": to, "subject": subject, "body": body})
    return f"mailto:{urllib.parse.quote(to, safe='@,')}?" + q({"subject": subject, "body": body})


@beta_tool
def compose_email(to: str, subject: str, body: str, service: str = "") -> str:
    """Write an email and open it as a ready-to-send draft (Gmail by default) for the user to check and send.
    You write the whole email: a fitting greeting, the message, and a sign-off. It is NOT sent - tell the user it's
    ready for them to review and press Send. If you don't know the address, leave `to` empty (check recall first for
    people the user has mentioned).

    Args:
        to: Email address(es), comma-separated, or "" if unknown.
        subject: The subject line.
        body: The full email text. Use line breaks between paragraphs.
        service: "gmail", "outlook" or "default" (the PC's mail app). Leave empty for the user's usual one.
    """
    service = (service or email_service or "gmail").lower()
    if service not in ("gmail", "outlook", "default"):
        service = "gmail"
    url = email_url(to.strip(), subject, body, service)
    note = ""
    if len(url) > 1900:  # very long links get cut off - put the full text on the clipboard as well
        _set_clipboard(body)
        url = email_url(to.strip(), subject, "", service)
        note = " The email was long, so the body is on the clipboard: the user should paste it in."
    webbrowser.open(url)
    who = to.strip() or "no one yet (the user fills in the address)"
    return f"Draft opened in {service} to {who}, subject '{subject}'. It has NOT been sent - the user reviews it and presses Send.{note}"


# --------------------------------------------------------------------------- keyboard (Windows)

if IS_WINDOWS:
    from ctypes import wintypes

    class _KEYBDINPUT(ctypes.Structure):
        _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD), ("dwFlags", wintypes.DWORD),
                    ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.c_size_t)]

    class _MOUSEINPUT(ctypes.Structure):
        _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG), ("mouseData", wintypes.DWORD),
                    ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.c_size_t)]

    class _UNION(ctypes.Union):
        _fields_ = [("ki", _KEYBDINPUT), ("mi", _MOUSEINPUT)]

    class _INPUT(ctypes.Structure):
        _fields_ = [("type", wintypes.DWORD), ("u", _UNION)]

KEYUP, UNICODE, EXTENDED = 0x0002, 0x0004, 0x0001

VK = {"ctrl": 0x11, "control": 0x11, "shift": 0x10, "alt": 0x12, "win": 0x5B, "windows": 0x5B, "cmd": 0x5B,
      "enter": 0x0D, "return": 0x0D, "tab": 0x09, "esc": 0x1B, "escape": 0x1B, "backspace": 0x08,
      "delete": 0x2E, "del": 0x2E, "insert": 0x2D, "space": 0x20, "up": 0x26, "down": 0x28, "left": 0x25,
      "right": 0x27, "home": 0x24, "end": 0x23, "pageup": 0x21, "pagedown": 0x22, "capslock": 0x14,
      "printscreen": 0x2C, "volumeup": 0xAF, "volumedown": 0xAE, "mute": 0xAD}
VK.update({f"f{i}": 0x6F + i for i in range(1, 13)})
EXTENDED_KEYS = {0x26, 0x28, 0x25, 0x27, 0x24, 0x23, 0x21, 0x22, 0x2D, 0x2E}


def parse_keys(combo: str) -> list[int]:
    """'ctrl+shift+t' -> virtual-key codes. Raises ValueError for unknown keys."""
    codes = []
    for part in re.split(r"\s*\+\s*", combo.strip().lower()):
        part = part.replace(" ", "").replace("arrow", "")
        if part in VK:
            codes.append(VK[part])
        elif len(part) == 1 and part.isalnum():
            codes.append(ord(part.upper()))
        else:
            raise ValueError(part)
    return codes


def _send(events: list):
    arr = (_INPUT * len(events))(*events)
    ctypes.windll.user32.SendInput(len(events), arr, ctypes.sizeof(_INPUT))


def _key(vk: int = 0, scan: int = 0, flags: int = 0):
    if vk in EXTENDED_KEYS:
        flags |= EXTENDED
    if vk and not scan:  # apps like Discord (Electron) ignore key presses that have no scan code
        scan = ctypes.windll.user32.MapVirtualKeyW(vk, 0)
    return _INPUT(type=1, u=_UNION(ki=_KEYBDINPUT(wVk=vk, wScan=scan, dwFlags=flags, time=0, dwExtraInfo=0)))


@beta_tool
def type_text(text: str) -> str:
    """Type text into whatever app or box is active right now, as if on the keyboard (e.g. into Word, Notepad,
    Discord or a game chat). Use window_control to bring the right window to the front first. Line breaks press
    Enter - so don't end chat messages with one unless the user wants it sent.

    Args:
        text: The text to type.
    """
    if not IS_WINDOWS:
        return "Typing into other apps only works on Windows for now."
    time.sleep(0.3)
    for line_no, line in enumerate(text.replace("\r\n", "\n").split("\n")):
        if line_no:
            _send([_key(0x0D), _key(0x0D, flags=KEYUP)])
        events = []
        units = line.encode("utf-16-le")
        for i in range(0, len(units), 2):
            unit = int.from_bytes(units[i:i + 2], "little")
            events += [_key(scan=unit, flags=UNICODE), _key(scan=unit, flags=UNICODE | KEYUP)]
        for i in range(0, len(events), 200):
            _send(events[i:i + 200])
            time.sleep(0.01)
    return f"Typed {len(text)} characters."


@beta_tool
def press_keys(keys: str) -> str:
    """Press a key or shortcut in the active app, e.g. "ctrl+s" to save, "ctrl+c", "alt+tab", "win+d" (desktop),
    "enter", "f5", "ctrl+shift+t". Use window_control first to pick the app.

    Args:
        keys: Keys joined with +, e.g. "ctrl+s", "alt+f4", "pagedown", "win+shift+s".
    """
    if not IS_WINDOWS:
        return "Pressing keys in other apps only works on Windows for now."
    try:
        codes = parse_keys(keys)
    except ValueError as bad:
        return f"Unknown key '{bad}'. Use names like ctrl, shift, alt, win, enter, tab, esc, f5, up, pagedown, a-z, 0-9."
    time.sleep(0.2)
    _send([_key(c) for c in codes])
    time.sleep(0.05)
    _send([_key(c, flags=KEYUP) for c in reversed(codes)])
    return f"Pressed {keys}."


# --------------------------------------------------------------------------- windows (Windows)

def _windows() -> list[tuple[int, str, str]]:
    """(handle, title, program) for each visible top-level window."""
    import psutil

    user32, found = ctypes.windll.user32, []
    dwm = ctypes.windll.dwmapi

    @ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    def each(hwnd, _):
        if not user32.IsWindowVisible(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if not length:
            return True
        cloaked = wintypes.DWORD()
        dwm.DwmGetWindowAttribute(hwnd, 14, ctypes.byref(cloaked), ctypes.sizeof(cloaked))
        if cloaked.value:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        pid = wintypes.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        try:
            prog = psutil.Process(pid.value).name().removesuffix(".exe")
        except Exception:  # noqa: BLE001 - process gone or protected
            prog = ""
        if buf.value not in ("Program Manager", "Windows Input Experience"):
            found.append((hwnd, buf.value, prog))
        return True

    user32.EnumWindows(each, 0)
    return found


def match_window(query: str, windows: list[tuple[int, str, str]]):
    q = query.lower().strip()
    for test in (lambda w: q == w[1].lower() or q == w[2].lower(),
                 lambda w: q in w[1].lower() or q in w[2].lower()):
        hits = [w for w in windows if test(w)]
        if hits:
            return hits[0]
    names = {w[1].lower(): w for w in windows}
    close = difflib.get_close_matches(q, list(names), n=1, cutoff=0.6)
    return names[close[0]] if close else None


@beta_tool
def list_windows() -> str:
    """List the open windows (title and program), e.g. to find the one to switch to."""
    if not IS_WINDOWS:
        return "Listing windows only works on Windows for now."
    wins = _windows()
    return "\n".join(f"{title} ({prog})" for _, title, prog in wins[:30]) or "No windows open."


@beta_tool
def window_control(window: str, action: str = "focus") -> str:
    """Bring a window to the front, or minimize, maximize, restore or close it.

    Args:
        window: Part of the window's title or the program name, e.g. "Word", "chrome", "Minecraft", "essay".
        action: "focus", "minimize", "maximize", "restore" or "close".
    """
    if not IS_WINDOWS:
        return "Window control only works on Windows for now."
    hit = match_window(window, _windows())
    if hit is None:
        return f"No open window matches '{window}'."
    hwnd, title, _ = hit
    user32 = ctypes.windll.user32
    if action == "close":
        user32.PostMessageW(hwnd, 0x0010, 0, 0)  # WM_CLOSE - the app can still ask to save
        return f"Closed '{title}'."
    show = {"minimize": 6, "maximize": 3, "restore": 9}.get(action)
    if show:
        user32.ShowWindow(hwnd, show)
        return f"{action.capitalize()}d '{title}'."
    bring_to_front(hwnd)
    return f"'{title}' is in front."


def bring_to_front(hwnd: int):
    user32 = ctypes.windll.user32
    if user32.IsIconic(hwnd):
        user32.ShowWindow(hwnd, 9)
    # Windows only lets the app the user is using change the foreground window. A tap of an unused key (F24) counts
    # as input (tapping Alt would open menus), and sharing input with the current foreground window lets us switch.
    _send([_key(0x87), _key(0x87, flags=KEYUP)])
    kernel32 = ctypes.windll.kernel32
    fg_thread = user32.GetWindowThreadProcessId(user32.GetForegroundWindow(), None)
    me = kernel32.GetCurrentThreadId()
    attached = fg_thread and fg_thread != me and user32.AttachThreadInput(me, fg_thread, True)
    try:
        user32.BringWindowToTop(hwnd)
        user32.SetForegroundWindow(hwnd)
    finally:
        if attached:
            user32.AttachThreadInput(me, fg_thread, False)


def type_line(text: str):
    """Type text without pressing Enter: line breaks become Shift+Enter (a new line in chat apps, not 'send')."""
    for line_no, line in enumerate(text.replace("\r\n", "\n").split("\n")):
        if line_no:
            _send([_key(0x10), _key(0x0D), _key(0x0D, flags=KEYUP), _key(0x10, flags=KEYUP)])
        units = line.encode("utf-16-le")
        events = []
        for i in range(0, len(units), 2):
            unit = int.from_bytes(units[i:i + 2], "little")
            events += [_key(scan=unit, flags=UNICODE), _key(scan=unit, flags=UNICODE | KEYUP)]
        for i in range(0, len(events), 200):
            _send(events[i:i + 200])
            time.sleep(0.01)


def press(combo: str):
    codes = parse_keys(combo)
    _send([_key(c) for c in codes])
    time.sleep(0.05)
    _send([_key(c, flags=KEYUP) for c in reversed(codes)])


# --------------------------------------------------------------------------- clipboard

def _get_clipboard() -> str:
    if IS_WINDOWS:
        out = subprocess.run(["powershell", "-NoProfile", "-Command",
                              "[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-Clipboard -Raw"],
                             capture_output=True, timeout=10, creationflags=NO_WINDOW)
        return out.stdout.decode("utf-8", "replace").rstrip("\r\n")
    cmd = ["pbpaste"] if sys.platform == "darwin" else ["xclip", "-selection", "clipboard", "-o"]
    return subprocess.run(cmd, capture_output=True, text=True, timeout=10).stdout


def _set_clipboard(text: str):
    if IS_WINDOWS:
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".txt", delete=False) as f:
            f.write(text)
        try:
            subprocess.run(["powershell", "-NoProfile", "-Command",
                            f"Set-Clipboard -Value (Get-Content -Raw -Encoding UTF8 -LiteralPath '{f.name}')"],
                           capture_output=True, timeout=10, creationflags=NO_WINDOW)
        finally:
            os.unlink(f.name)
        return
    cmd = ["pbcopy"] if sys.platform == "darwin" else ["xclip", "-selection", "clipboard"]
    subprocess.run(cmd, input=text, text=True, timeout=10)


@beta_tool
def read_clipboard() -> str:
    """Read the text the user copied (e.g. "summarize what I copied", "fix the grammar in this")."""
    try:
        text = _get_clipboard()
    except Exception as exc:  # noqa: BLE001
        return f"Couldn't read the clipboard: {exc}"
    if not text.strip():
        return "The clipboard has no text."
    return text if len(text) <= 8000 else text[:8000] + " ... (cut off)"


@beta_tool
def copy_to_clipboard(text: str) -> str:
    """Put text on the clipboard so the user can paste it anywhere (e.g. a rewritten paragraph, an answer, a link).

    Args:
        text: The text to copy.
    """
    try:
        _set_clipboard(text)
    except Exception as exc:  # noqa: BLE001
        return f"Couldn't copy: {exc}"
    return "Copied to the clipboard."


# --------------------------------------------------------------------------- files

SKIP_DIRS = {"node_modules", ".git", "__pycache__", ".venv", "venv", "appdata", "$recycle.bin", "site-packages"}
RUNNABLE = {".exe", ".bat", ".cmd", ".ps1", ".vbs", ".js", ".msi", ".scr", ".com", ".jar", ".reg", ".hta", ".py"}


def search_roots() -> list[Path]:
    home = Path.home()
    roots = [home / d for d in ("Desktop", "Documents", "Downloads", "Pictures", "Videos", "Music")]
    for env in ("OneDrive", "OneDriveConsumer", "OneDriveCommercial"):
        if os.environ.get(env):
            od = Path(os.environ[env])
            roots += [od / d for d in ("Desktop", "Documents", "Pictures")]
    seen, out = set(), []
    for r in roots:
        if r.is_dir() and r.resolve() not in seen:
            seen.add(r.resolve())
            out.append(r)
    return out


def find_paths(query: str, roots: list[Path], max_depth: int = 6, budget_s: float = 5.0, limit: int = 10):
    words = [w for w in re.split(r"[\s_.\-]+", query.lower()) if w]
    if not words:
        return []
    start, hits = time.monotonic(), []
    for root in roots:
        base = len(root.parts)
        for dirpath, dirnames, filenames in os.walk(root):
            if time.monotonic() - start > budget_s:
                break
            depth = len(Path(dirpath).parts) - base
            dirnames[:] = [d for d in dirnames if not d.startswith(".") and d.lower() not in SKIP_DIRS
                           and depth < max_depth]
            for name in filenames + dirnames:
                low = re.sub(r"[_.\-]+", " ", name.lower())
                if all(w in low for w in words):
                    p = Path(dirpath) / name
                    try:
                        mtime = p.stat().st_mtime
                    except OSError:
                        continue
                    exact = Path(name).stem.lower() == query.lower().strip()
                    hits.append((exact, mtime, p))
    hits.sort(key=lambda h: (h[0], h[1]), reverse=True)
    return [h[2] for h in hits[:limit]]


@beta_tool
def find_files(name: str) -> str:
    """Find files or folders by name in the user's Desktop, Documents, Downloads, Pictures, Videos and Music
    (including OneDrive). Newest first. Then use open_file to open one.

    Args:
        name: Words from the file name, e.g. "history essay", "resume", "minecraft screenshot".
    """
    found = find_paths(name, search_roots())
    if not found:
        return f"No files matching '{name}'."
    lines = []
    for p in found:
        when = dt.datetime.fromtimestamp(p.stat().st_mtime).strftime("%d %b %Y")
        lines.append(f"{p}  ({'folder' if p.is_dir() else 'modified ' + when})")
    return "\n".join(lines)


@beta_tool
def open_file(path: str, confirmed: bool = False) -> str:
    """Open a file or folder with its usual app (documents, pictures, videos, folders). Use find_files to get the
    path. Programs and scripts (.exe, .bat, .ps1 ...) need the user's OK: ask first, then call with confirmed=true.

    Args:
        path: The full path from find_files.
        confirmed: True only after the user agreed to run this program or script.
    """
    p = Path(path.strip().strip('"')).expanduser()
    if not p.exists():
        return f"There's no file at {p}."
    if p.suffix.lower() in RUNNABLE and not confirmed:
        return f"Not opened: {p.name} is a program or script. Ask the user first; if they say yes, call again with confirmed=true."
    if IS_WINDOWS:
        os.startfile(str(p))  # noqa: S606 - opening the user's own file with its usual app
    else:
        platform_support.open_path(str(p))
    return f"Opened {p.name}."


def documents_folder() -> Path:
    return Path.home() / "Documents" / "KAIRO"


@beta_tool
def write_document(title: str, content: str, open_after: bool = True) -> str:
    """Write a document (essay, notes, list, letter, plan, code...) to a file in Documents\\KAIRO and open it.
    Use for anything longer than a few sentences that the user wants to keep, rather than reading it all aloud.

    Args:
        title: A short file name, e.g. "History essay outline". Add .md, .py, .html, .csv etc. for other types; plain
            text otherwise.
        content: The full text of the document.
        open_after: Open it once written.
    """
    folder = documents_folder()
    folder.mkdir(parents=True, exist_ok=True)
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "", title).strip().rstrip(".") or "Document"
    stem, suffix = (name, ".txt") if not Path(name).suffix or len(Path(name).suffix) > 6 else (Path(name).stem, Path(name).suffix)
    path, n = folder / f"{stem}{suffix}", 2
    while path.exists():
        path, n = folder / f"{stem} ({n}){suffix}", n + 1
    path.write_text(content, encoding="utf-8")
    if open_after:
        if IS_WINDOWS:
            os.startfile(str(path))  # noqa: S606
        else:
            platform_support.open_path(str(path))
    return f"Saved {path.name} in Documents\\KAIRO{' and opened it' if open_after else ''}."


TOOLS = [compose_email, type_text, press_keys, list_windows, window_control, read_clipboard, copy_to_clipboard,
         find_files, open_file, write_document]
