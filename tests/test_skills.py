"""Tests for the new skills: email drafts, keys, windows, files, documents, and the browser's safety rules and
thread handoff (with a fake browser, so no real window opens)."""
import sys
import tempfile
import threading
import unittest
import urllib.parse
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import browser  # noqa: E402
import skills  # noqa: E402
import tools  # noqa: E402


class EmailTests(unittest.TestCase):
    def test_gmail_url_keeps_special_characters(self):
        url = skills.email_url("a@b.com", "Late & sorry", "Hi,\n\nI'll be 10% late.\nThanks", "gmail")
        q = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
        self.assertEqual(q["to"], ["a@b.com"])
        self.assertEqual(q["su"], ["Late & sorry"])
        self.assertEqual(q["body"], ["Hi,\n\nI'll be 10% late.\nThanks"])
        self.assertNotIn("+", url)  # spaces must be %20 for mail clients

    def test_outlook_and_mailto(self):
        self.assertIn("outlook.live.com", skills.email_url("x@y.z", "s", "b", "outlook"))
        self.assertTrue(skills.email_url("x@y.z", "s", "b", "default").startswith("mailto:x@y.z?"))

    def test_compose_opens_draft_and_never_claims_sent(self):
        with mock.patch.object(skills.webbrowser, "open") as opened:
            out = skills.compose_email.call({"to": "t@school.org", "subject": "Hi", "body": "Hello"})
        opened.assert_called_once()
        self.assertIn("mail.google.com", opened.call_args[0][0])
        self.assertIn("NOT been sent", out)

    def test_long_email_goes_to_clipboard(self):
        with mock.patch.object(skills.webbrowser, "open") as opened, \
                mock.patch.object(skills, "_set_clipboard") as clip:
            out = skills.compose_email.call({"to": "", "subject": "Essay", "body": "word " * 1000})
        clip.assert_called_once()
        self.assertLess(len(opened.call_args[0][0]), 1900)
        self.assertIn("clipboard", out)


class KeyTests(unittest.TestCase):
    def test_parse_combos(self):
        self.assertEqual(skills.parse_keys("ctrl+s"), [0x11, ord("S")])
        self.assertEqual(skills.parse_keys("Ctrl + Shift + T"), [0x11, 0x10, ord("T")])
        self.assertEqual(skills.parse_keys("alt+f4"), [0x12, 0x73])
        self.assertEqual(skills.parse_keys("arrow down"), [0x28])
        with self.assertRaises(ValueError):
            skills.parse_keys("ctrl+banana")

    def test_window_matching(self):
        wins = [(1, "History essay - Word", "WINWORD"), (2, "Minecraft Launcher", "MinecraftLauncher"),
                (3, "YouTube - Google Chrome", "chrome")]
        self.assertEqual(skills.match_window("essay", wins)[0], 1)
        self.assertEqual(skills.match_window("chrome", wins)[0], 3)
        self.assertEqual(skills.match_window("minecraft", wins)[0], 2)
        self.assertIsNone(skills.match_window("spotify", wins))


class FileTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        (self.root / "School").mkdir()
        (self.root / "School" / "History_Essay_final.docx").write_text("x")
        (self.root / "School" / "math notes.txt").write_text("x")
        (self.root / "node_modules").mkdir()
        (self.root / "node_modules" / "history essay.js").write_text("x")

    def test_find_matches_all_words_and_skips_junk(self):
        found = skills.find_paths("history essay", [self.root])
        self.assertEqual([p.name for p in found], ["History_Essay_final.docx"])
        self.assertEqual(skills.find_paths("chemistry", [self.root]), [])

    def test_programs_need_ok(self):
        exe = self.root / "setup.exe"
        exe.write_text("x")
        with mock.patch.object(skills.os, "startfile", create=True) as start:
            out = skills.open_file.call({"path": str(exe)})
            start.assert_not_called()
            self.assertIn("Ask the user", out)
            skills.open_file.call({"path": str(self.root / "School" / "math notes.txt")})
            start.assert_called_once()

    def test_write_document_never_overwrites(self):
        with mock.patch.object(skills, "documents_folder", return_value=self.root / "out"), \
                mock.patch.object(skills.os, "startfile", create=True):
            skills.write_document.call({"title": "Plan: week/1", "content": "one"})
            skills.write_document.call({"title": "Plan: week/1", "content": "two"})
            skills.write_document.call({"title": "script.py", "content": "print(1)", "open_after": False})
        names = sorted(p.name for p in (self.root / "out").iterdir())
        self.assertEqual(names, ["Plan week1 (2).txt", "Plan week1.txt", "script.py"])


class FakeLocator:
    def __init__(self, page, ref):
        self.page, self.ref, self.first = page, ref, self

    def count(self):
        return 1 if self.ref in self.page.items else 0

    def scroll_into_view_if_needed(self, timeout=None):
        pass

    def click(self, timeout=None):
        self.page.clicked.append(self.ref)

    def fill(self, text, timeout=None):
        self.page.typed.append((self.ref, text))

    def press(self, key):
        self.page.typed.append((self.ref, key))


class FakePage:
    def __init__(self):
        self.items = {1: "Search", 2: "Place your order", 3: "Card number", 4: "Next page"}
        self.clicked, self.typed, self.threads = [], [], set()
        self.url = "about:blank"

    def is_closed(self):
        return False

    def evaluate(self, js, limit):
        self.threads.add(threading.get_ident())
        kinds = {1: ("input", "search"), 2: ("button", ""), 3: ("input", "text"), 4: ("a", "")}
        return {"title": "Shop", "url": self.url, "text": "Welcome to the shop",
                "items": [{"ref": r, "tag": kinds[r][0], "type": kinds[r][1], "role": "", "name": n,
                           "auto": "cc-number" if r == 3 else ""} for r, n in self.items.items()]}

    def locator(self, sel):
        return FakeLocator(self, int(sel.split('"')[1]))

    def goto(self, url, **kw):
        self.threads.add(threading.get_ident())
        self.url = url

    def wait_for_load_state(self, *a, **kw):
        pass

    def wait_for_timeout(self, ms):
        pass

    def bring_to_front(self):
        pass


class FakeContext:
    def __init__(self):
        self.pages = [FakePage()]

    def on(self, event, fn):
        pass

    def close(self):
        pass


class BrowserTests(unittest.TestCase):
    def setUp(self):
        self.launches = 0

        def launcher(channels):
            self.launches += 1
            return mock.Mock(), FakeContext()

        browser.browser = browser.Browser(launcher=launcher, job_timeout=5)
        self.addCleanup(browser.browser.close)

    def page(self):
        return browser.browser.page

    def test_open_searches_and_lists_numbered_elements(self):
        out = browser.browser_open.call({"url_or_search": "usb hub"})
        self.assertIn("google.com/search?q=usb+hub", self.page().url)
        self.assertIn("[2] button: Place your order", out)
        self.assertIn("[4] link: Next page", out)
        browser.browser_open.call({"url_or_search": "amazon.com"})
        self.assertEqual(self.page().url, "https://amazon.com")
        self.assertEqual(self.launches, 1)  # started once, then reused

    def test_risky_click_needs_confirmation(self):
        browser.browser_open.call({"url_or_search": "shop.example"})
        out = browser.browser_click.call({"target": "2"})
        self.assertIn("Not clicked", out)
        self.assertEqual(self.page().clicked, [])
        browser.browser_click.call({"target": "2", "confirmed": True})
        self.assertEqual(self.page().clicked, [2])
        browser.browser_click.call({"target": "next page"})  # by text, harmless
        self.assertEqual(self.page().clicked, [2, 4])

    def test_never_types_card_details(self):
        browser.browser_open.call({"url_or_search": "shop.example"})
        out = browser.browser_type.call({"target": "3", "text": "4111 1111 1111 1111"})
        self.assertIn("Not typed", out)
        browser.browser_type.call({"target": "1", "text": "usb hub", "press_enter": True})
        self.assertEqual(self.page().typed, [(1, "usb hub"), (1, "Enter")])

    def test_tools_before_open_and_missing_elements(self):
        self.assertIn("isn't open", browser.browser_click.call({"target": "1"}))
        browser.browser_open.call({"url_or_search": "shop.example"})
        self.assertIn("Couldn't find", browser.browser_click.call({"target": "99"}))

    def test_all_calls_run_on_one_browser_thread(self):
        results = []
        workers = [threading.Thread(target=lambda: results.append(
            browser.browser_open.call({"url_or_search": "example.com"}))) for _ in range(3)]
        for w in workers:
            w.start()
        for w in workers:
            w.join()
        self.assertEqual(len(results), 3)
        self.assertEqual(len(self.page().threads), 1)
        self.assertNotIn(threading.get_ident(), self.page().threads)


class HelpersTests(unittest.TestCase):
    def test_to_url(self):
        self.assertEqual(browser.to_url("https://x.com/a"), "https://x.com/a")
        self.assertEqual(browser.to_url("docs.python.org/3"), "https://docs.python.org/3")
        self.assertTrue(browser.to_url("weather in london").endswith("weather+in+london"))

    def test_risky_words(self):
        for name in ("Buy now", "Place your order", "Send", "Delete account", "Proceed to checkout", "Post"):
            self.assertTrue(browser.is_risky(name), name)
        for name in ("Posts", "Search", "Next", "Accept cookies", "Sign in", "Add to cart"):
            self.assertFalse(browser.is_risky(name), name)

    def test_new_tools_are_registered(self):
        names = {t.name for t in tools.ALL_TOOLS}
        for n in ("browser_open", "browser_click", "compose_email", "type_text", "window_control", "find_files",
                  "write_document", "read_clipboard"):
            self.assertIn(n, names)
        self.assertEqual(len(names), len(tools.ALL_TOOLS))


if __name__ == "__main__":
    unittest.main()
