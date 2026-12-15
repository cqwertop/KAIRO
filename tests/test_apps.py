"""Tests for the app skills (apps.py) with fake Steam folders and no real keys pressed or apps opened."""
import sys
import tempfile
import unittest
import urllib.parse
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import apps  # noqa: E402

ACF = '''"AppState"
{
	"appid"		"%s"
	"name"		"%s"
	"installdir"		"x"
}'''


class SteamTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp()) / "Steam"
        other = Path(tempfile.mkdtemp()) / "SteamLibrary"
        (self.root / "steamapps").mkdir(parents=True)
        (other / "steamapps").mkdir(parents=True)
        (self.root / "steamapps" / "libraryfolders.vdf").write_text(
            '"libraryfolders"\n{\n "0" { "path" "%s" }\n "1" { "path" "%s" }\n}' % (
                str(self.root).replace("\\", "\\\\"), str(other).replace("\\", "\\\\")))
        for folder, appid, name in ((self.root, "4398690", "MoSimulator"), (other, "252950", "Rocket League"),
                                    (other, "228980", "Steamworks Common Redistributables")):
            (folder / "steamapps" / f"appmanifest_{appid}.acf").write_text(ACF % (appid, name))

    def test_finds_games_in_every_library(self):
        self.assertEqual(apps.steam_games(self.root), {"MoSimulator": "4398690", "Rocket League": "252950"})

    def test_play_matches_loose_names(self):
        with mock.patch.object(apps, "steam_dir", return_value=self.root), \
                mock.patch.object(apps, "_launch") as launch:
            self.assertIn("Launching Rocket League", apps.steam.call({"action": "play", "game": "rocket league"}))
            launch.assert_called_with("steam://rungameid/252950")
            apps.steam.call({"action": "play", "game": "mo simulator"})
            launch.assert_called_with("steam://rungameid/4398690")
            out = apps.steam.call({"action": "play", "game": "Fortnite"})
            self.assertIn("isn't installed", out)
            self.assertEqual(launch.call_count, 2)


class LinkTests(unittest.TestCase):
    def test_whatsapp_link(self):
        link = apps.whatsapp_link("+1 (555) 123-4567", "On my way & see you at 5!")
        q = urllib.parse.parse_qs(urllib.parse.urlparse(link).query)
        self.assertEqual(q["phone"], ["15551234567"])
        self.assertEqual(q["text"], ["On my way & see you at 5!"])

    def test_whatsapp_needs_number_and_ok(self):
        with mock.patch.object(apps, "_launch") as launch, mock.patch.object(apps.skills, "press") as press:
            self.assertIn("phone number", apps.whatsapp.call({"phone": "mom", "message": "hi"}))
            launch.assert_not_called()
            self.assertIn("NOT sent", apps.whatsapp.call({"phone": "+44 7700 900123", "message": "hi"}))
            press.assert_not_called()

    def test_settings_pages(self):
        with mock.patch.object(apps, "_launch") as launch, mock.patch.object(apps, "IS_WINDOWS", True):
            apps.open_settings.call({"page": "Bluetooth settings"})
            launch.assert_called_with("ms-settings:bluetooth")
            apps.open_settings.call({"page": "dark mode"})
            launch.assert_called_with("ms-settings:colors")
            apps.open_settings.call({"page": "wi-fi"})
            launch.assert_called_with("ms-settings:network-wifi")

    def test_spotify_search_only(self):
        with mock.patch.object(apps, "_launch") as launch:
            out = apps.spotify.call({"query": "lofi beats", "play": False})
            launch.assert_called_with("spotify:search:lofi%20beats")
            self.assertIn("showing results", out)

    def test_spotify_picks_result_not_player_bar(self):
        buttons = [("Play", ["Player controls", "Now playing bar", "Spotify"]),
                   ("Play", ["lofi beats", "Top result", "Spotify"]),
                   ("Play Lo-Fi Chill Mix", ["Lo-Fi Chill Mix", "Spotify"])]
        self.assertEqual(apps.pick_play_button(buttons), 1)
        self.assertIsNone(apps.pick_play_button(buttons[:1]))


class DiscordTests(unittest.TestCase):
    def run_discord(self, **args):
        keys, typed = [], []
        with mock.patch.object(apps, "IS_WINDOWS", True), mock.patch.object(apps, "_launch"), \
                mock.patch.object(apps, "_focus", return_value=True), mock.patch.object(apps.time, "sleep"), \
                mock.patch.object(apps.skills, "press", side_effect=keys.append), \
                mock.patch.object(apps.skills, "type_line", side_effect=typed.append):
            out = apps.discord.call(args)
        return out, keys, typed

    def test_message_is_not_sent_without_ok(self):
        out, keys, typed = self.run_discord(action="message", target="Alex", message="gg\nwp")
        self.assertIn("NOT sent", out)
        self.assertEqual(typed, ["Alex", "gg\nwp"])
        self.assertEqual(keys, ["ctrl+k", "enter", "ctrl+a", "backspace"])  # Enter only picks the chat

    def test_confirmed_message_is_sent(self):
        out, keys, _ = self.run_discord(action="message", target="Alex", message="gg", confirmed=True)
        self.assertEqual(keys[-1], "enter")
        self.assertIn("Sent", out)

    def test_mute(self):
        _, keys, _ = self.run_discord(action="mute")
        self.assertEqual(keys, ["ctrl+shift+m"])


if __name__ == "__main__":
    unittest.main()
