"""The browser dashboard: it must refuse anyone without the key, and its API must change the real stores."""
import http.client
import json
import logging
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import dashboard
import memory
import tasks
import tools


class FakeAssistant:
    def __init__(self):
        self.muted = False
        self.mode = "conversation"
        self._hud_state = "standby"
        self._hud_detail = "Say 'Kairo' to start"
        self.last_error = ""
        self.typed = []
        self.stopped = 0
        self.brain = type("B", (), {"name": "Test AI"})()

    def submit_text(self, text):
        self.typed.append(text)

    def toggle_mute(self):
        self.muted = not self.muted

    def stop_speaking(self):
        self.stopped += 1


class DashboardTests(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        d = Path(self.dir.name)
        patches = [
            mock.patch.object(dashboard, "KEY_FILE", d / "key.txt"),
            mock.patch.object(dashboard, "MOBILE_TOKENS_FILE", d / "mobile_tokens.json"),
            mock.patch.object(tools, "task_store", tasks.TaskStore(d / "tasks.json")),
            mock.patch.object(tools, "memory_store", memory.MemoryStore(d / "memory.json", embedder=None)),
            mock.patch.object(tools, "NOTES_FILE", d / "notes.txt"),
            mock.patch.object(tools, "REMINDERS_FILE", d / "reminders.json"),
            mock.patch.object(tools, "_reminders", []),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        self.assistant = FakeAssistant()
        self.activity = dashboard.ActivityLog()
        self.dash = dashboard.Dashboard(self.assistant, {"dashboard": {"port": 0}}, self.activity)
        self.assertTrue(self.dash.start())
        self.addCleanup(self.dash.close)
        self.addCleanup(self.dir.cleanup)

    def request(self, method, path, body=None, key=True, host=None, marker=True):
        conn = http.client.HTTPConnection("127.0.0.1", self.dash.port, timeout=5)
        headers = {"Host": host or f"127.0.0.1:{self.dash.port}"}
        if key:
            headers["Cookie"] = f"{dashboard.COOKIE}={self.dash.key}"
        if method != "GET" and marker:
            headers["X-Requested-By"] = "kairo-dashboard"
        data = json.dumps(body).encode() if body is not None else None
        if data:
            headers["Content-Type"] = "application/json"
        conn.request(method, path, body=data, headers=headers)
        resp = conn.getresponse()
        raw = resp.read()
        resp.close()
        conn.close()
        try:
            return resp.status, json.loads(raw), resp
        except ValueError:
            return resp.status, raw, resp

    # ------------------------------------------------------------------ security
    def test_locked_without_key(self):
        self.assertEqual(self.request("GET", "/", key=False)[0], 403)
        self.assertEqual(self.request("GET", "/api/state", key=False)[0], 401)
        self.assertEqual(self.request("POST", "/api/command", {"text": "hi"}, key=False)[0], 401)
        self.assertEqual(self.assistant.typed, [])

    def test_link_sets_cookie_and_hides_key(self):
        status, _, resp = self.request("GET", f"/?k={self.dash.key}", key=False)
        self.assertEqual(status, 303)
        self.assertEqual(resp.getheader("Location"), "/")
        cookie = resp.getheader("Set-Cookie")
        self.assertIn(self.dash.key, cookie)
        self.assertIn("HttpOnly", cookie)
        self.assertIn("SameSite=Strict", cookie)
        self.assertEqual(self.request("GET", "/?k=wrong", key=False)[0], 403)

    def test_page_served_with_key(self):
        status, body, resp = self.request("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn(b"KAIRO Dashboard", body)
        self.assertIn("default-src 'none'", resp.getheader("Content-Security-Policy"))

    def test_other_hostnames_refused(self):
        """A website that points its own name at 127.0.0.1 (DNS rebinding) gets nothing."""
        self.assertEqual(self.request("GET", "/api/state", host="evil.example:80")[0], 403)
        self.assertEqual(self.request("POST", "/api/command", {"text": "x"}, host="evil.example")[0], 403)
        self.assertEqual(self.assistant.typed, [])

    def test_remote_access_requires_allowlisted_host_and_client(self):
        self.dash.settings["dashboard"] = {
            "remote_access": True,
            "allowed_hosts": ["100.70.0.2"],
            "allowed_clients": ["127.0.0.1"],
        }
        self.assertEqual(
            self.request("GET", "/api/state", host=f"100.70.0.2:{self.dash.port}")[0], 200
        )
        self.assertEqual(
            self.request("GET", "/api/state", host=f"100.70.0.3:{self.dash.port}")[0], 403
        )

    def test_changes_need_the_marker_header(self):
        """Plain cross-site form posts can't add that header."""
        self.assertEqual(self.request("POST", "/api/command", {"text": "hi"}, marker=False)[0], 401)
        self.assertEqual(self.assistant.typed, [])

    def test_mobile_pairing_is_one_time_and_token_authenticates(self):
        code = self.dash._pairing_code
        status, result, _ = self.request("POST", "/api/pair", {"code": code}, key=False, marker=False)
        self.assertEqual(status, 200)
        token = result["token"]
        self.assertEqual(self.request("GET", "/api/state", key=False)[0], 401)

        conn = http.client.HTTPConnection("127.0.0.1", self.dash.port, timeout=5)
        conn.request("GET", "/api/state", headers={
            "Host": f"127.0.0.1:{self.dash.port}",
            "Authorization": f"Bearer {token}",
        })
        response = conn.getresponse()
        self.assertEqual(response.status, 200)
        response.read()
        conn.close()
        self.assertEqual(self.request("POST", "/api/pair", {"code": code}, key=False, marker=False)[0], 401)

    def test_pairing_code_is_rotatable_and_dashboard_only(self):
        status, initial, _ = self.request("GET", "/api/pairing-code")
        self.assertEqual(status, 200)
        self.assertEqual(initial["code"], self.dash._pairing_code)
        status, rotated, _ = self.request("POST", "/api/pairing-code", {})
        self.assertEqual(status, 200)
        self.assertNotEqual(rotated["code"], initial["code"])
        self.assertGreater(rotated["expires_in"], 0)

        paired = self.request("POST", "/api/pair", {"code": rotated["code"]}, key=False, marker=False)[1]
        conn = http.client.HTTPConnection("127.0.0.1", self.dash.port, timeout=5)
        conn.request("GET", "/api/pairing-code", headers={
            "Host": f"127.0.0.1:{self.dash.port}",
            "Authorization": f"Bearer {paired['token']}",
        })
        response = conn.getresponse()
        self.assertEqual(response.status, 401)
        response.read()
        conn.close()

    def test_key_survives_restart(self):
        again = dashboard.Dashboard(self.assistant, {"dashboard": {"port": 0}}, self.activity)
        self.assertEqual(again.key, self.dash.key)

    # ------------------------------------------------------------------ API
    def test_state_and_controls(self):
        status, s, _ = self.request("GET", "/api/state")
        self.assertEqual(status, 200)
        self.assertEqual((s["state"], s["ai"], s["muted"]), ("standby", "Test AI", False))
        self.assertIn("cpu", s["system"])
        self.request("POST", "/api/mute", {})
        self.assertTrue(self.assistant.muted)
        self.request("POST", "/api/stop", {})
        self.assertEqual(self.assistant.stopped, 1)
        self.assertEqual(self.request("POST", "/api/command", {"text": "  what time is it "})[0], 200)
        self.assertEqual(self.assistant.typed, ["what time is it"])
        self.assertEqual(self.request("POST", "/api/command", {"text": " "})[0], 400)

    def test_tasks(self):
        status, item, _ = self.request("POST", "/api/tasks", {"title": "Math worksheet", "kind": "assignment",
                                                               "subject": "math", "priority": "1"})
        self.assertEqual(status, 200)
        self.assertEqual(tools.task_store.get(item["id"])["title"], "Math worksheet")
        self.request("POST", f"/api/tasks/{item['id']}", {"done": True})
        self.assertTrue(tools.task_store.get(item["id"])["done"])
        self.assertEqual(self.request("GET", "/api/tasks")[1], [])
        self.assertEqual(len(self.request("GET", "/api/tasks?all=1")[1]), 1)
        self.request("DELETE", f"/api/tasks/{item['id']}")
        self.assertIsNone(tools.task_store.get(item["id"]))
        self.assertEqual(self.request("DELETE", "/api/tasks/999")[0], 404)
        self.assertEqual(self.request("POST", "/api/tasks", {"title": ""})[0], 400)

    def test_memories(self):
        status, item, _ = self.request("POST", "/api/memories", {"text": "Favourite colour is blue", "category": "preference"})
        self.assertEqual(status, 200)
        self.assertEqual([m["text"] for m in self.request("GET", "/api/memories")[1]], ["Favourite colour is blue"])
        self.request("DELETE", f"/api/memories/{item['id']}")
        self.assertEqual(tools.memory_store.all(), [])

    def test_reminders(self):
        self.assertEqual(self.request("POST", "/api/reminders", {"text": "stretch", "minutes": 10})[0], 200)
        items = self.request("GET", "/api/reminders")[1]
        self.assertEqual([r["message"] for r in items], ["stretch"])
        self.assertEqual(self.request("POST", "/api/reminders", {"text": "x", "minutes": -1})[0], 400)
        self.request("DELETE", f"/api/reminders/{items[0]['id']}")
        self.assertEqual(tools._reminders, [])

    def test_activity_feed(self):
        log = logging.getLogger("kairo.test")
        log.addHandler(self.activity)
        self.addCleanup(log.removeHandler, self.activity)
        log.setLevel(logging.INFO)
        log.info("You: open spotify")
        log.info("Tool: open_application(name='spotify')")
        log.info("KAIRO: Opening Spotify.")
        events = self.request("GET", "/api/events?after=0")[1]
        self.assertEqual([(e["kind"], e["text"]) for e in events][-3:],
                         [("you", "open spotify"), ("tool", "open_application(name='spotify')"),
                          ("kairo", "Opening Spotify.")])
        self.assertEqual(self.request("GET", f"/api/events?after={events[-1]['id']}")[1], [])


class ToolLogging(unittest.TestCase):
    def test_every_tool_call_is_logged(self):
        with self.assertLogs("kairo.tools", level="INFO") as logs:
            tools.get_current_time.call({})
        self.assertIn("Tool: get_current_time()", logs.output[0])

    def test_open_dashboard_tool(self):
        with mock.patch.object(tools, "open_dashboard_hook", lambda: "opened"):
            self.assertEqual(tools.open_dashboard.call({}), "opened")
        with mock.patch.object(tools, "open_dashboard_hook", None):
            self.assertIn("turned off", tools.open_dashboard.call({}))


if __name__ == "__main__":
    unittest.main()
