"""Is another app playing sound (a video, music, a game)?

While it is, KAIRO only answers when you say its name: the microphone also picks up the video, and without
this a line from the video said during a follow-up window could get answered.

Windows: asks Windows which apps are sending sound to the speakers right now (pycaw).
Linux:   asks PulseAudio / PipeWire for playing streams (pactl).
macOS:   there's no simple way to ask, so this always says "no" and KAIRO behaves as before.
KAIRO's own voice plays inside its own process, so it's never counted.
"""

import logging
import os
import re
import shutil
import subprocess
import sys
import threading
import time
from typing import Callable

log = logging.getLogger("kairo.media")

PEAK_THRESHOLD = 0.01  # Windows: sound level (0-1) that counts as "playing"


def _windows_check() -> Callable[[], bool]:
    from pycaw.pycaw import AudioUtilities, IAudioMeterInformation

    local = threading.local()
    me = os.getpid()

    def check() -> bool:
        if not getattr(local, "com_ready", False):
            import comtypes

            comtypes.CoInitialize()  # COM must be set up on each thread that uses it
            local.com_ready = True
        for session in AudioUtilities.GetAllSessions():
            pid = session.ProcessId
            if pid in (0, me) or session.State != 1:  # 0 = Windows system sounds; 1 = active
                continue
            try:
                peak = session._ctl.QueryInterface(IAudioMeterInformation).GetPeakValue()
            except Exception:
                continue
            if peak > PEAK_THRESHOLD:
                return True
        return False

    return check


def _linux_check() -> Callable[[], bool] | None:
    pactl = shutil.which("pactl")
    if not pactl:
        return None
    me = str(os.getpid())

    def check() -> bool:
        out = subprocess.run([pactl, "list", "sink-inputs"], capture_output=True, text=True, timeout=3).stdout
        for block in out.split("Sink Input #")[1:]:
            playing = re.search(r"^\s*Corked:\s*no\s*$", block, re.MULTILINE)
            pid = re.search(r'application\.process\.id = "(\d+)"', block)
            if playing and not (pid and pid.group(1) == me):
                return True
        return False

    return check


def default_check() -> Callable[[], bool] | None:
    try:
        if sys.platform == "win32":
            return _windows_check()
        if sys.platform.startswith("linux"):
            return _linux_check()
    except Exception as exc:
        log.info("Can't tell when other apps play sound (%r).", exc)
    return None


class MediaWatch:
    """Answers "is something else playing sound?", checking at most once a second.

    Sound counts as still playing for `hold` seconds after it goes quiet, so a pause in a video doesn't count.
    """

    def __init__(self, check: Callable[[], bool] | None = None, hold: float = 4.0, interval: float = 1.0,
                 clock: Callable[[], float] = time.monotonic):
        self._check = check if check is not None else default_check()
        self.hold = hold
        self.interval = interval
        self._clock = clock
        self._last_check = float("-inf")
        self._last_sound = float("-inf")
        self._failures = 0

    @property
    def available(self) -> bool:
        return self._check is not None

    def playing(self) -> bool:
        if self._check is None:
            return False
        now = self._clock()
        if now - self._last_check >= self.interval:
            self._last_check = now
            try:
                if self._check():
                    self._last_sound = now
                self._failures = 0
            except Exception as exc:
                self._failures += 1
                if self._failures == 3:
                    log.warning("Checking for other apps' sound keeps failing (%r); ignoring it from now on.", exc)
                    self._check = None
        return now - self._last_sound < self.hold
