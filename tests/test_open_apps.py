"""Turning a spoken app name into the right Start menu entry or web app (no apps are actually opened)."""
import unittest
from unittest import mock

import tools

START_MENU = ["Google Chrome", "Minecraft Launcher", "Minecraft for Windows", "Minecraft: Java Edition", "Spotify",
              "Visual Studio", "Visual Studio Code - Insiders", "Visual Studio Installer", "Roblox Player",
              "Roblox Studio", "Calendar", "Steam", "Word"]


def resolve(spoken):
    key = tools._clean_app_name(spoken)
    exact = {n.lower(): n for n in START_MENU}.get(key)
    url = None if exact else tools.WEB_APPS.get(key)
    return exact or (None if url else tools.find_start_app(key, START_MENU)) or url or tools._web_app(key)


class FindApp(unittest.TestCase):
    def test_installed_apps(self):
        cases = {
            "Minecraft": "Minecraft Launcher",
            "minecraft java": "Minecraft: Java Edition",
            "Minecraft Bedrock": "Minecraft for Windows",
            "the Spotify app": "Spotify",
            "VS Code": "Visual Studio Code - Insiders",
            "visual studio": "Visual Studio",
            "Roblox": "Roblox Player",
            "chrome": "Google Chrome",
            "calendar": "Calendar",  # the Windows Calendar app, since it's installed
        }
        for spoken, expected in cases.items():
            self.assertEqual(resolve(spoken), expected, spoken)

    def test_web_apps_when_not_installed(self):
        self.assertEqual(resolve("Google Calendar"), "https://calendar.google.com")
        self.assertEqual(resolve("my google calendar"), "https://calendar.google.com")
        self.assertEqual(resolve("Google"), "https://www.google.com")  # the site, not the Chrome app
        self.assertEqual(resolve("gmail"), "https://mail.google.com")
        self.assertEqual(resolve("google docs"), "https://docs.google.com/document")

    def test_unknown_names_dont_match_something_random(self):
        self.assertIsNone(resolve("photoshop"))
        self.assertIsNone(resolve("zz"))

    def test_open_application_uses_the_browser_for_web_apps(self):
        with mock.patch.object(tools, "IS_WINDOWS", True), \
                mock.patch.object(tools, "_start_apps", return_value={n: f"id-{n}" for n in START_MENU}), \
                mock.patch.object(tools.webbrowser, "open") as browser, \
                mock.patch.object(tools.subprocess, "Popen") as launch:
            self.assertIn("browser", tools.open_application.func("Google Calendar"))
            browser.assert_called_once_with("https://calendar.google.com")
            self.assertEqual(tools.open_application.func("Minecraft"), "Opened Minecraft Launcher.")
            self.assertIn("shell:AppsFolder\\id-Minecraft Launcher", launch.call_args[0][0][1])


if __name__ == "__main__":
    unittest.main()
