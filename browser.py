"""KAIRO's own browser window, driven with Playwright, so it can do things on websites (search, click, fill in forms,
read pages) instead of only opening them.

- It uses the Edge or Chrome already installed, with its own profile in data/browser: sign in to a site once in
  that window and KAIRO stays signed in. It never touches your normal browser profile.
- Playwright only works on the thread that started it, and KAIRO calls tools from several threads (voice, hotkeys,
  the dashboard). So one worker thread owns the browser and every tool hands it a job.
- Nothing starts until the first browser tool is used.
- Anything that looks like buying, paying, sending, posting or deleting needs the user's OK first, and KAIRO never
  types passwords or card details.
"""
from __future__ import annotations

import logging
import queue
import re
import threading
import urllib.parse

from anthropic import beta_tool

from settings import DATA_DIR

log = logging.getLogger("kairo.browser")

PROFILE_DIR = DATA_DIR / "browser"
CHANNELS = {"auto": ["msedge", "chrome", None], "edge": ["msedge"], "chrome": ["chrome"], "chromium": [None]}

# Clicking something with one of these words can spend money, send something or delete something.
RISKY = re.compile(
    r"\b(buy|pay|payment|purchase|place (your )?order|order now|checkout|check out|subscribe|donate|transfer|"
    r"send|post|publish|tweet|reply|submit|delete|remove|erase|unsubscribe|confirm|sign up|"
    r"book now|reserve|install|download)\b", re.I)
SECRET_FIELD = re.compile(r"password|passcode|\bpin\b|cc-|card|cvv|cvc|csc|security code|expir|iban|routing|"
                          r"account number|one-time|otp|2fa|verification code", re.I)

# Runs in the page: number every visible thing that can be clicked or typed into, and read the page text.
_SNAPSHOT_JS = r"""
(limit) => {
  const sel = 'a[href], button, input:not([type=hidden]), textarea, select, summary, [contenteditable="true"],' +
              '[role=button], [role=link], [role=tab], [role=menuitem], [role=checkbox], [role=option], [role=switch],' +
              '[role=searchbox], [role=textbox], [role=combobox]';
  document.querySelectorAll('[data-kairo-ref]').forEach(e => e.removeAttribute('data-kairo-ref'));
  const items = [];
  let n = 0;
  for (const el of document.querySelectorAll(sel)) {
    const r = el.getBoundingClientRect();
    const st = getComputedStyle(el);
    if (r.width < 2 || r.height < 2 || st.visibility === 'hidden' || st.display === 'none') continue;
    if (el.disabled) continue;
    const label = el.labels && el.labels[0] ? el.labels[0].innerText : '';
    const name = (el.getAttribute('aria-label') || label || el.innerText || el.getAttribute('placeholder') ||
                  el.getAttribute('title') || el.getAttribute('alt') || el.value || el.getAttribute('name') || '')
                  .replace(/\s+/g, ' ').trim().slice(0, 80);
    const tag = el.tagName.toLowerCase();
    const type = (el.getAttribute('type') || '').toLowerCase();
    if (!name && tag === 'a') continue;
    n += 1;
    el.setAttribute('data-kairo-ref', String(n));
    items.push({ref: n, tag, type, role: el.getAttribute('role') || '', name,
                auto: (el.getAttribute('autocomplete') || '') + ' ' + (el.getAttribute('name') || '') + ' ' + (el.id || '')});
    if (n >= limit) break;
  }
  const text = (document.body ? document.body.innerText : '').replace(/\n\s*\n+/g, '\n').trim();
  return {title: document.title, url: location.href, text, items};
}
"""


def _kind(item: dict) -> str:
    tag, typ, role = item["tag"], item["type"], item["role"]
    if role:
        return role
    if tag == "a":
        return "link"
    if tag == "input":
        return {"submit": "button", "button": "button", "checkbox": "checkbox", "radio": "radio"}.get(typ, "textbox")
    if tag in ("textarea",) or tag == "div":
        return "textbox"
    return {"select": "dropdown", "summary": "button"}.get(tag, tag)


def is_secret_field(item: dict) -> bool:
    return item["type"] == "password" or bool(SECRET_FIELD.search(f"{item['name']} {item.get('auto', '')}"))


def is_risky(name: str) -> bool:
    return bool(RISKY.search(name or ""))


def format_snapshot(snap: dict, text_chars: int = 2500, max_items: int = 60) -> str:
    text = snap["text"]
    if len(text) > text_chars:
        text = text[:text_chars] + " ..."
    lines = [f"Page: {snap['title']} ({snap['url']})", "Text:", text or "(no text)", "",
             "Things you can click or type into (use the number):"]
    for item in snap["items"][:max_items]:
        lines.append(f"[{item['ref']}] {_kind(item)}: {item['name'] or '(no label)'}")
    if not snap["items"]:
        lines.append("(none)")
    return "\n".join(lines)


def to_url(text: str, search_url: str = "https://www.google.com/search?q=") -> str:
    """A web address as-is (adding https://), anything else becomes a web search."""
    t = text.strip()
    if re.match(r"^[a-z][a-z0-9+.-]*://", t, re.I):
        return t
    if " " not in t and re.match(r"^(localhost|[\w-]+(\.[\w-]+)+)(:\d+)?(/.*)?$", t):
        return "https://" + t
    return search_url + urllib.parse.quote_plus(t)


class Browser:
    """Owns the Playwright browser on one worker thread. `launcher(channel_list)` returns (playwright, context)."""

    def __init__(self, channels: list | None = None, launcher=None, job_timeout: float = 60):
        self.channels = channels if channels is not None else CHANNELS["auto"]
        self._launcher = launcher or _launch
        self.job_timeout = job_timeout
        self._jobs: queue.Queue = queue.Queue()
        self._thread: threading.Thread | None = None
        self._lock = threading.Lock()
        self.pw = self.ctx = self.page = None
        self.refs: dict[int, dict] = {}

    # ---------------------------------------------------------------- the worker thread
    def run(self, job, timeout: float | None = None):
        """Run job(self) on the browser thread and return its result (or raise its error)."""
        with self._lock:
            if self._thread is None or not self._thread.is_alive():
                self._thread = threading.Thread(target=self._loop, name="kairo-browser", daemon=True)
                self._thread.start()
        done, box = threading.Event(), {}
        self._jobs.put((job, done, box))
        if not done.wait(timeout or self.job_timeout):
            return "The browser is taking too long to respond."
        if "error" in box:
            raise box["error"]
        return box["result"]

    def _loop(self):
        while True:
            item = self._jobs.get()
            if item is None:
                break
            job, done, box = item
            try:
                box["result"] = job(self)
            except Exception as exc:  # noqa: BLE001 - handed back to the caller
                box["error"] = exc
            finally:
                done.set()
        self._shutdown()

    def close(self):
        if self._thread and self._thread.is_alive():
            self._jobs.put(None)
            self._thread.join(10)

    def _shutdown(self):
        for thing, method in ((self.ctx, "close"), (self.pw, "stop")):
            try:
                if thing is not None:
                    getattr(thing, method)()
            except Exception:  # noqa: BLE001 - already gone
                pass
        self.pw = self.ctx = self.page = None

    # ---------------------------------------------------------------- page handling (browser thread only)
    def current_page(self):
        """The tab KAIRO works in, starting the browser (again, if the user closed it) when needed."""
        if self.ctx is not None:
            pages = [p for p in self.ctx.pages if not p.is_closed()]
            if not pages:
                try:
                    pages = [self.ctx.new_page()]
                except Exception:  # noqa: BLE001 - the window was closed: start again below
                    self._shutdown()
            if self.ctx is not None:
                if self.page is None or self.page.is_closed():
                    self.page = pages[-1]
                return self.page
        self.pw, self.ctx = self._launcher(self.channels)
        self.ctx.on("page", self._new_tab)
        self.page = self.ctx.pages[0] if self.ctx.pages else self.ctx.new_page()
        return self.page

    def _new_tab(self, page):
        self.page = page  # a link that opened a new tab: keep working there

    def settle(self, page):
        try:
            page.wait_for_load_state("domcontentloaded", timeout=15000)
        except Exception:  # noqa: BLE001 - slow pages are still usable
            pass
        page.wait_for_timeout(800)

    def snapshot(self, page) -> dict:
        snap = page.evaluate(_SNAPSHOT_JS, 80)
        self.refs = {item["ref"]: item for item in snap["items"]}
        return snap

    def find(self, page, target: str):
        """(locator, item) for a number from the last page read, or the visible text of an element."""
        t = str(target).strip().strip("[]#")
        if t.isdigit():
            item = self.refs.get(int(t))
            loc = page.locator(f'[data-kairo-ref="{int(t)}"]')
            if item is None or loc.count() == 0:
                return None, None
            return loc.first, item
        snap = self.snapshot(page)
        want = t.lower()
        for test in (lambda n: n == want, lambda n: n.startswith(want), lambda n: want in n):
            for item in snap["items"]:
                if item["name"] and test(item["name"].lower()):
                    return page.locator(f'[data-kairo-ref="{item["ref"]}"]').first, item
        return None, None


def _launch(channels):
    from playwright.sync_api import sync_playwright

    PROFILE_DIR.mkdir(parents=True, exist_ok=True)
    pw = sync_playwright().start()
    last = None
    for channel in channels:
        try:
            ctx = pw.chromium.launch_persistent_context(
                str(PROFILE_DIR), channel=channel, headless=False, no_viewport=True,
                args=["--start-maximized"])
            log.info("Browser started (%s).", channel or "chromium")
            return pw, ctx
        except Exception as exc:  # noqa: BLE001 - try the next browser
            last = exc
    pw.stop()
    raise RuntimeError(f"Couldn't start a browser (Edge or Chrome needed): {last}")


# ---------------------------------------------------------------- the tools

browser: Browser | None = None
search_url = "https://www.google.com/search?q="


def init(settings: dict):
    global browser, search_url
    channel = settings.get("browser", {}).get("channel", "auto")
    search_url = settings.get("browser", {}).get("search_url", search_url)
    browser = Browser(CHANNELS.get(channel, CHANNELS["auto"]))


def close():
    if browser is not None:
        browser.close()


def _run(job) -> str:
    global browser
    if browser is None:
        browser = Browser()
    try:
        return browser.run(job)
    except ImportError:
        return "Browser control isn't installed in this copy of KAIRO; use open_website instead."
    except Exception as exc:  # noqa: BLE001 - tell the model what went wrong, briefly
        msg = str(exc).splitlines()[0][:200] if str(exc) else type(exc).__name__
        log.warning("Browser: %s", msg)
        return f"Browser error: {msg}"


@beta_tool
def browser_open(url_or_search: str) -> str:
    """Open a web page in KAIRO's own browser window, or search the web, and read it. Use this (not open_website)
    whenever you need to DO something on a website or find information: search, look something up, fill in a form,
    shop, check a page. Returns the page text and a numbered list of things you can click or type into.

    Args:
        url_or_search: A web address (e.g. "amazon.com/s?k=usb+hub") or words to search for.
    """
    def job(b: Browser):
        page = b.current_page()
        page.goto(to_url(url_or_search, search_url), wait_until="domcontentloaded", timeout=30000)
        b.settle(page)
        page.bring_to_front()
        return format_snapshot(b.snapshot(page))
    return _run(job)


@beta_tool
def browser_read_page() -> str:
    """Read the page that's open in KAIRO's browser again: its text and the numbered things you can click or type
    into. Use after the page has changed, or when the numbers no longer work."""
    def job(b: Browser):
        if b.ctx is None:
            return "The browser isn't open. Use browser_open first."
        return format_snapshot(b.snapshot(b.current_page()))
    return _run(job)


@beta_tool
def browser_click(target: str, confirmed: bool = False) -> str:
    """Click a link or button in KAIRO's browser. Returns the page after the click.
    Anything that buys, pays, orders, sends, posts, submits, deletes or signs up needs the user's OK: the first call
    is refused; ask the user, and only if they say yes, call again with confirmed=true.

    Args:
        target: The element's number from the last page read (best), or its visible text.
        confirmed: True only after the user said yes to this exact action.
    """
    def job(b: Browser):
        if b.ctx is None:
            return "The browser isn't open. Use browser_open first."
        page = b.current_page()
        loc, item = b.find(page, target)
        if loc is None:
            return f"Couldn't find '{target}' on the page. Read the page again (browser_read_page) for fresh numbers."
        if is_risky(item["name"]) and not confirmed:
            return (f"Not clicked: '{item['name']}' looks like it buys, sends, posts or deletes something. Ask the user "
                    f"if they want you to click it; only if they say yes, call browser_click again with confirmed=true.")
        loc.scroll_into_view_if_needed(timeout=5000)
        loc.click(timeout=10000)
        page = b.current_page()
        b.settle(page)
        return f"Clicked '{item['name']}'.\n" + format_snapshot(b.snapshot(page))
    return _run(job)


@beta_tool
def browser_type(target: str, text: str, press_enter: bool = False) -> str:
    """Type into a text box in KAIRO's browser (search boxes, forms, messages). Replaces what's in the box.
    Never use it for passwords, card numbers or codes - those are refused; the user types them in the window.

    Args:
        target: The box's number from the last page read (best), or its label or placeholder text.
        text: What to type.
        press_enter: Press Enter afterwards (e.g. to run a search). Don't use it to send messages or submit
            orders without the user's OK.
    """
    def job(b: Browser):
        if b.ctx is None:
            return "The browser isn't open. Use browser_open first."
        page = b.current_page()
        loc, item = b.find(page, target)
        if loc is None:
            return f"Couldn't find the box '{target}'. Read the page again (browser_read_page) for fresh numbers."
        if is_secret_field(item):
            return ("Not typed: that's a password, card or security-code field. Ask the user to type it themselves "
                    "in the browser window.")
        loc.scroll_into_view_if_needed(timeout=5000)
        try:
            loc.fill(text, timeout=10000)
        except Exception:  # noqa: BLE001 - boxes that aren't real inputs (rich editors): click and type instead
            loc.click(timeout=10000)
            page.keyboard.type(text, delay=10)
        if not press_enter:
            return f"Typed into '{item['name'] or target}'."
        loc.press("Enter")
        page = b.current_page()
        b.settle(page)
        return f"Typed and pressed Enter.\n" + format_snapshot(b.snapshot(page))
    return _run(job)


@beta_tool
def browser_press(key: str) -> str:
    """Press a key in KAIRO's browser, e.g. "PageDown" to scroll, "Escape" to close a popup, "Tab", "ArrowDown",
    or "Alt+ArrowLeft" to go back. Returns the page afterwards.

    Args:
        key: The key or combination in Playwright's format: "Enter", "PageDown", "Control+A", "Alt+ArrowLeft".
    """
    def job(b: Browser):
        if b.ctx is None:
            return "The browser isn't open. Use browser_open first."
        if key.strip().lower() == "enter":
            return "Use browser_type with press_enter=true, or click the button instead."
        page = b.current_page()
        page.keyboard.press(key)
        b.settle(page)
        return format_snapshot(b.snapshot(b.current_page()), text_chars=1500)
    return _run(job)


@beta_tool
def browser_back() -> str:
    """Go back to the previous page in KAIRO's browser."""
    def job(b: Browser):
        if b.ctx is None:
            return "The browser isn't open. Use browser_open first."
        page = b.current_page()
        page.go_back(wait_until="domcontentloaded", timeout=15000)
        b.settle(page)
        return format_snapshot(b.snapshot(page))
    return _run(job)


TOOLS = [browser_open, browser_read_page, browser_click, browser_type, browser_press, browser_back]
