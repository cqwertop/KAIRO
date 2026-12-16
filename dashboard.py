"""KAIRO's dashboard: a page in your web browser that shows what KAIRO is doing and lets you manage it.

  - Live status, everything KAIRO heard, said and did, and a box to type commands.
  - Tasks and homework, reminders, memories and notes: add, tick off and delete them.
  - CPU, memory, battery and disk.

By default it listens only on this computer (127.0.0.1). The dashboard needs the key that KAIRO puts in the link
it opens (kept as a cookie afterwards), so other websites you visit can't read it or send it commands either.
Remote access is opt-in. Use a private VPN and list the desktop VPN IP in allowed_hosts and the phone VPN IP
in allowed_clients, for example "dashboard": {"remote_access": true, "allowed_hosts": ["100.10.0.2"],
"allowed_clients": ["100.10.0.3"]}.
"""

import collections
import hashlib
import http.server
import json
import logging
import re
import secrets
import threading
import time
import webbrowser
from http import HTTPStatus
from urllib.parse import parse_qs, urlparse

import psutil

import paths
import tools
from settings import DATA_DIR
from version import __version__

log = logging.getLogger("kairo.dashboard")

PAGE = paths.APP_DIR / "dashboard.html"
LOGOS = [paths.APP_DIR / "assets" / "kairo.png", paths.APP_DIR / "packaging" / "assets" / "kairo.png"]
KEY_FILE = DATA_DIR / "dashboard_key.txt"
MOBILE_TOKENS_FILE = DATA_DIR / "mobile_tokens.json"
COOKIE = "kairo_key"
MAX_BODY = 64 * 1024


# --------------------------------------------------------------------------- activity feed

class ActivityLog(logging.Handler):
    """Keeps the latest log lines as dashboard events: what you said, KAIRO's replies, tools it used, problems."""

    def __init__(self, size: int = 500):
        super().__init__(logging.INFO)
        self._events: collections.deque = collections.deque(maxlen=size)
        self._next_id = 1
        self._events_lock = threading.Lock()

    def emit(self, record: logging.LogRecord):
        try:
            text = record.getMessage()
        except Exception:
            return
        kind = "info"
        for prefix, name in (("You: ", "you"), ("KAIRO: ", "kairo"), ("Tool: ", "tool")):
            if text.startswith(prefix):
                kind, text = name, text[len(prefix):]
                break
        else:
            if record.levelno >= logging.WARNING:
                kind = "warn"
        with self._events_lock:
            self._events.append({"id": self._next_id, "t": record.created, "kind": kind, "text": text[:2000]})
            self._next_id += 1

    def since(self, after: int) -> list[dict]:
        with self._events_lock:
            return [e for e in self._events if e["id"] > after]


def install_activity_log() -> ActivityLog:
    """Call early in start-up so the feed includes start-up messages."""
    handler = ActivityLog()
    logging.getLogger("kairo").addHandler(handler)
    return handler


def _load_key() -> str:
    """A random key kept between runs, so a bookmarked dashboard keeps working."""
    try:
        key = KEY_FILE.read_text(encoding="utf-8").strip()
        if re.fullmatch(r"[A-Za-z0-9_-]{20,}", key):
            return key
    except OSError:
        pass
    key = secrets.token_urlsafe(24)
    try:
        KEY_FILE.parent.mkdir(parents=True, exist_ok=True)
        KEY_FILE.write_text(key, encoding="utf-8")
    except OSError as exc:
        log.warning("Couldn't save the dashboard key (%r); bookmarks will stop working after a restart.", exc)
    return key


# --------------------------------------------------------------------------- data for the page

def _system() -> dict:
    out = {"cpu": psutil.cpu_percent(interval=None), "memory": psutil.virtual_memory().percent}
    try:
        out["disk"] = psutil.disk_usage(str(DATA_DIR.anchor or "/")).percent
    except OSError:
        out["disk"] = None
    battery = psutil.sensors_battery() if hasattr(psutil, "sensors_battery") else None
    out["battery"] = {"percent": round(battery.percent), "plugged": bool(battery.power_plugged)} if battery else None
    return out


def _reminders() -> list[dict]:
    with tools._reminders_lock:
        items = sorted(tools._reminders, key=lambda r: r["due"])
    return [{"id": str(r["due"]), "message": r["message"], "due": r["due"]} for r in items]


def _notes(limit: int = 50) -> list[str]:
    try:
        lines = tools.NOTES_FILE.read_text(encoding="utf-8").strip().splitlines()
    except OSError:
        return []
    return list(reversed(lines[-limit:]))


class Dashboard:
    def __init__(self, assistant, settings: dict, activity: ActivityLog | None):
        self.assistant = assistant
        self.settings = settings
        self.activity = activity or ActivityLog()
        self.key = _load_key()
        self.started = time.time()
        self.port = 0
        self._server = None
        self._pairing_code = "".join(secrets.choice("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") for _ in range(10))
        self._pairing_expires = time.time() + 600
        self._pair_lock = threading.Lock()
        psutil.cpu_percent(interval=None)  # the first reading is always 0; prime it

    # ------------------------------------------------------------------ server
    def start(self) -> bool:
        wanted = int(self.settings.get("dashboard", {}).get("port") or 8765)
        host = "0.0.0.0" if self.settings.get("dashboard", {}).get("remote_access") else "127.0.0.1"
        for port in (wanted, 0):  # 0 = any free port, if the usual one is taken
            try:
                self._server = _Server((host, port), _Handler)
                break
            except OSError as exc:
                log.info("Dashboard port %s unavailable (%r).", port, exc)
        if not self._server:
            log.warning("The dashboard couldn't start.")
            return False
        self._server.dashboard = self
        self.port = self._server.server_address[1]
        threading.Thread(target=self._server.serve_forever, daemon=True, name="dashboard").start()
        log.info("Dashboard ready on port %s.", self.port)
        return True

    @property
    def link(self) -> str:
        """The link to open: it carries the key, which the page then keeps as a cookie."""
        return f"http://127.0.0.1:{self.port}/?k={self.key}"

    def open(self) -> str:
        if not self._server:
            return "The dashboard isn't running. Check that it's turned on in settings."
        webbrowser.open(self.link)
        return "Opening the dashboard in your browser."

    def close(self):
        if self._server:
            self._server.shutdown()
            self._server.server_close()

    # ------------------------------------------------------------------ API
    def state(self) -> dict:
        a = self.assistant
        brain = getattr(a, "brain", None)
        return {
            "version": __version__,
            "state": getattr(a, "_hud_state", None) or "starting",
            "detail": getattr(a, "_hud_detail", "") or "",
            "muted": bool(getattr(a, "muted", False)),
            "mode": getattr(a, "mode", ""),
            "in_conversation": bool(getattr(getattr(a, "state", None), "active", False)),
            "ai": getattr(brain, "name", "") or "",
            "last_error": getattr(a, "last_error", "") or "",
            "uptime": int(time.time() - self.started),
            "name": self.settings.get("assistant_name", "KAIRO"),
            "system": _system(),
            "counts": {
                "tasks": len(tools.task_store.open_items()) if tools.task_store else 0,
                "reminders": len(tools._reminders),
                "memories": len(tools.memory_store.all()) if tools.memory_store else 0,
            },
        }

    def handle(self, method: str, path: str, query: dict, body: dict) -> tuple[int, object]:
        a, store, mem = self.assistant, tools.task_store, tools.memory_store
        parts = [p for p in path.split("/") if p][1:]  # drop "api"
        what = parts[0] if parts else ""
        ident = parts[1] if len(parts) > 1 else None

        if what == "pair" and method == "POST":
            with self._pair_lock:
                supplied = str(body.get("code", ""))
                if time.time() >= self._pairing_expires or not secrets.compare_digest(supplied, self._pairing_code):
                    return 401, {"error": "Pairing code is invalid or expired."}
                token = secrets.token_urlsafe(32)
                try:
                    try:
                        saved = json.loads(MOBILE_TOKENS_FILE.read_text(encoding="utf-8"))
                    except FileNotFoundError:
                        saved = []
                    if not isinstance(saved, list):
                        raise ValueError("Mobile device token file must contain a list.")
                    saved.append(hashlib.sha256(token.encode()).hexdigest())
                    MOBILE_TOKENS_FILE.parent.mkdir(parents=True, exist_ok=True)
                    tmp = MOBILE_TOKENS_FILE.with_suffix(".tmp")
                    tmp.write_text(json.dumps(saved), encoding="utf-8")
                    tmp.replace(MOBILE_TOKENS_FILE)
                except (OSError, ValueError) as exc:
                    log.error("Couldn't save a paired mobile device: %r", exc)
                    return 500, {"error": "Couldn't save the paired device."}
                self._pairing_code = ""
                return 200, {"token": token}
        if what == "pairing-code":
            if method == "POST":
                with self._pair_lock:
                    self._pairing_code = "".join(
                        secrets.choice("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") for _ in range(10)
                    )
                    self._pairing_expires = time.time() + 600
            if method in ("GET", "POST"):
                return 200, {
                    "code": self._pairing_code,
                    "expires_in": max(0, int(self._pairing_expires - time.time())),
                }

        if method == "GET":
            if what == "state":
                return 200, self.state()
            if what == "events":
                return 200, self.activity.since(int((query.get("after") or ["0"])[0] or 0))
            if what == "tasks":
                items = list(store.items) if (query.get("all") or [""])[0] else store.open_items()
                return 200, sorted(items, key=lambda i: (i["done"], i["due"] or "9999", i["priority"]))
            if what == "memories":
                return 200, list(reversed(mem.all()))
            if what == "reminders":
                return 200, _reminders()
            if what == "notes":
                return 200, _notes()
            return 404, {"error": "Not found."}

        text = str(body.get("text", "")).strip()
        if what == "command" and method == "POST":
            if not text:
                return 400, {"error": "Type something first."}
            a.submit_text(text[:2000])
            return 200, {"ok": True}
        if what == "mute" and method == "POST":
            a.toggle_mute()
            return 200, {"muted": a.muted}
        if what == "stop" and method == "POST":
            a.stop_speaking()
            return 200, {"ok": True}

        if what == "tasks":
            if method == "POST" and ident is None:
                try:
                    item = store.add(str(body.get("title", "")), str(body.get("due", "")),
                                     str(body.get("kind", "task")), str(body.get("subject", "")),
                                     int(body.get("priority", 2)), str(body.get("notes", "")))
                except ValueError as exc:
                    return 400, {"error": str(exc)}
                log.info("Dashboard: added task %r.", item["title"])
                return 200, item
            if ident and ident.isdigit():
                if method == "POST":
                    item = store.set_done(int(ident), bool(body.get("done", True)))
                elif method == "DELETE":
                    item = store.delete(int(ident))
                else:
                    item = None
                return (200, item) if item else (404, {"error": "That task no longer exists."})

        if what == "memories":
            if method == "POST" and ident is None:
                try:
                    item, _new = mem.add(text, str(body.get("category", "fact")))
                except ValueError as exc:
                    return 400, {"error": str(exc)}
                return 200, item
            if method == "DELETE" and ident and ident.isdigit():
                removed = mem.delete([int(ident)])
                return (200, removed[0]) if removed else (404, {"error": "That memory no longer exists."})

        if what == "reminders":
            if method == "POST" and ident is None:
                try:
                    minutes = float(body.get("minutes", 0))
                except (TypeError, ValueError):
                    minutes = 0
                if not text or not 0 < minutes <= 60 * 24 * 365:
                    return 400, {"error": "Give the reminder a message and a time in the future."}
                return 200, {"result": tools.set_reminder.func(text, minutes)}
            if method == "DELETE" and ident:
                with tools._reminders_lock:
                    before = len(tools._reminders)
                    tools._reminders[:] = [r for r in tools._reminders if str(r["due"]) != ident]
                    tools._save_reminders()
                    removed = before - len(tools._reminders)
                return (200, {"ok": True}) if removed else (404, {"error": "That reminder already went off."})

        return 404, {"error": "Not found."}


# --------------------------------------------------------------------------- HTTP plumbing

class _Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = False  # never share the port with another program
    dashboard: Dashboard


class _Handler(http.server.BaseHTTPRequestHandler):
    server: _Server
    server_version = "KAIRO"
    sys_version = ""

    def log_message(self, fmt, *args):  # keep requests out of kairo.log
        pass

    # ------------------------------------------------------------------ checks
    def _host_ok(self) -> bool:
        """Blocks 'DNS rebinding': a website pointing its own name at 127.0.0.1 to reach this server."""
        port = self.server.server_address[1]
        allowed = {f"127.0.0.1:{port}", f"localhost:{port}"}
        dashboard = self.server.dashboard.settings.get("dashboard", {})
        if dashboard.get("remote_access"):
            remote_host = (self.headers.get("Host") or "").lower()
            hosts = {f"{host.lower()}:{port}" for host in dashboard.get("allowed_hosts", []) if host}
            clients = set(dashboard.get("allowed_clients", []))
            if remote_host in hosts and self.client_address[0] in clients:
                return True
        return (self.headers.get("Host") or "").lower() in allowed and \
            self.client_address[0] in ("127.0.0.1", "::1")

    def _cookie_key(self) -> str:
        for part in (self.headers.get("Cookie") or "").split(";"):
            name, _, value = part.strip().partition("=")
            if name == COOKIE:
                return value
        return ""

    def _mobile_token_ok(self) -> bool:
        authorization = self.headers.get("Authorization") or ""
        supplied = authorization[7:].strip() if authorization.startswith("Bearer ") else ""
        if not supplied:
            return False
        try:
            tokens = json.loads(MOBILE_TOKENS_FILE.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return False
        digest = hashlib.sha256(supplied.encode()).hexdigest()
        return any(isinstance(item, str) and secrets.compare_digest(item, digest) for item in tokens)

    def _dashboard_key_ok(self) -> bool:
        key = self.server.dashboard.key
        return secrets.compare_digest(self._cookie_key(), key) or \
            secrets.compare_digest(self.headers.get("X-KAIRO-Key") or "", key)

    def _authed(self) -> bool:
        return self._dashboard_key_ok() or self._mobile_token_ok()

    # ------------------------------------------------------------------ responses
    def _send(self, status: int, body: bytes, ctype: str, extra: dict | None = None):
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json(self, status: int, data):
        self._send(status, json.dumps(data, ensure_ascii=False).encode("utf-8"), "application/json; charset=utf-8")

    def _locked_page(self):
        html = ("<!doctype html><meta charset=utf-8><title>KAIRO dashboard</title>"
                "<body style='font:16px system-ui;background:#07111c;color:#d8f6ff;padding:40px'>"
                "<h2>Open the dashboard from KAIRO</h2><p>For your safety this page needs the link KAIRO opens. "
                "Right-click KAIRO's panel and choose <b>Open dashboard</b>, or say "
                "<i>\"Kairo, open the dashboard\"</i>.</p>")
        self._send(HTTPStatus.FORBIDDEN, html.encode(), "text/html; charset=utf-8")

    # ------------------------------------------------------------------ methods
    def do_GET(self):
        if not self._host_ok():
            return self._send(HTTPStatus.FORBIDDEN, b"Wrong host.", "text/plain")
        url = urlparse(self.path)
        query = parse_qs(url.query)
        dash = self.server.dashboard
        if url.path == "/":
            given = (query.get("k") or [""])[0]
            if given and secrets.compare_digest(given, dash.key):
                # Keep the key as a cookie and drop it from the address bar (and the browser history).
                cookie = f"{COOKIE}={dash.key}; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000"
                return self._send(HTTPStatus.SEE_OTHER, b"", "text/plain", {"Location": "/", "Set-Cookie": cookie})
            if not self._authed():
                return self._locked_page()
            try:
                page = PAGE.read_bytes()
            except OSError:
                return self._send(500, b"dashboard.html is missing from this install.", "text/plain")
            csp = ("default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                   "img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'")
            return self._send(200, page, "text/html; charset=utf-8", {"Content-Security-Policy": csp})
        if url.path == "/logo.png":
            logo = next((p for p in LOGOS if p.exists()), None)
            return self._send(200, logo.read_bytes(), "image/png") if logo else self._send(404, b"", "text/plain")
        if url.path.startswith("/api/"):
            if url.path == "/api/pairing-code" and not self._dashboard_key_ok():
                return self._json(401, {"error": "Only the desktop dashboard can view the pairing code."})
            if not self._authed():
                return self._json(401, {"error": "Open the dashboard from KAIRO's menu."})
            return self._api("GET", url.path, query, {})
        self._send(404, b"Not found.", "text/plain")

    def _write(self, method: str):
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = -1
        if not 0 <= length <= MAX_BODY:
            self.close_connection = True
            return self._json(413, {"error": "Too much data."})
        raw = self.rfile.read(length) if length else b""  # read it first, so a refusal reaches the sender cleanly
        if not self._host_ok():
            return self._send(HTTPStatus.FORBIDDEN, b"Wrong host.", "text/plain")
        # Every change needs the key AND a header that plain web forms can't send (stops other sites posting here).
        try:
            body = json.loads(raw or b"{}")
        except ValueError:
            return self._json(400, {"error": "Bad request."})
        url = urlparse(self.path)
        if not url.path.startswith("/api/") or not isinstance(body, dict):
            return self._json(404, {"error": "Not found."})
        pairing = url.path == "/api/pair"
        if url.path == "/api/pairing-code" and not self._dashboard_key_ok():
            return self._json(401, {"error": "Only the desktop dashboard can rotate the pairing code."})
        if not pairing and (not self._authed() or self.headers.get("X-Requested-By") != "kairo-dashboard"):
            return self._json(401, {"error": "Not allowed."})
        self._api(method, url.path, {}, body)

    def do_POST(self):
        self._write("POST")

    def do_DELETE(self):
        self._write("DELETE")

    def _api(self, method, path, query, body):
        try:
            status, data = self.server.dashboard.handle(method, path, query, body)
        except Exception as exc:
            log.warning("Dashboard request %s %s failed: %r", method, path, exc)
            status, data = 500, {"error": "Something went wrong. Details are in kairo.log."}
        self._json(status, data)
