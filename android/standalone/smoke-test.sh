#!/bin/bash
# Installs the debug app on a running emulator, turns "Hey Jarvis" on and checks that it keeps listening in the background.
APP=com.kairo.standalone
fail() {
  echo "::error::Smoke test: $1"
  adb logcat -d | grep -E "KairoWake|AndroidRuntime" | tail -8 | cut -c1-400 | sed 's/^/::error::/'
  exit 1
}
check() {
  adb logcat -d | grep -q "FATAL EXCEPTION" && adb logcat -d | grep -A3 "FATAL EXCEPTION" | grep -q "$APP" && fail "KAIRO crashed ($1)"
  adb shell dumpsys activity services $APP | grep -q "isForeground=true" || fail "not listening in the background ($1)"
}
adb root; sleep 5; adb wait-for-device
adb install -r -g "$(dirname "$0")/build/outputs/apk/debug/standalone-debug.apk" || fail "install failed"
SETTINGS=$(echo '<map><boolean name="wake" value="true" /></map>' | base64 -w0)
adb shell "run-as $APP sh -c 'mkdir -p shared_prefs && echo $SETTINGS | base64 -d > shared_prefs/kairo.xml'"
adb logcat -c
adb shell am start -W -n $APP/.MainActivity
sleep 20
check "app open"
adb logcat -d | grep -q "Listening for Hey Jarvis" || fail "the wake word detector never started"
adb shell am start -W -n $APP/.SettingsActivity
sleep 5
check "settings open"
adb shell input keyevent KEYCODE_HOME
sleep 5
adb shell input keyevent KEYCODE_SLEEP
sleep 20
check "screen off"
adb logcat -d | grep -q "Wake word detection stopped" && fail "the detector stopped"
echo "::notice::Smoke test passed: listening with the app open, in the background and with the screen off"
