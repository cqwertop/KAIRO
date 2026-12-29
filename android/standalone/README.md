# KAIRO for Android (standalone)

KAIRO running on the phone itself. It talks directly to the AI service you choose, so it doesn't need desktop KAIRO.
(The companion app that controls desktop KAIRO is the separate `app` module.)

## Build

From the `android` directory: `./gradlew :standalone:testReleaseUnitTest :standalone:assembleRelease`. Needs Android
SDK 35 and Java 17+. The APK is written to `standalone/build/outputs/apk/release/`.

## Release

`.github/workflows/android-standalone.yml` builds pushes to `release/android-standalone` and publishes
`v<versionName>-android`. Raise `versionCode` and `versionName` in `build.gradle` for each new release.

**Signing:** Android only installs an update over an app signed with the same key. Without a key of your own, each
build is signed with a throwaway debug key. To fix that, make a key once and keep a backup:

    keytool -genkeypair -keystore kairo.jks -alias kairo -keyalg RSA -keysize 4096 -validity 10000

Then add these repository secrets: `KAIRO_KEYSTORE_BASE64` (the file, base64-encoded), `KAIRO_KEYSTORE_PASSWORD`
and `KAIRO_KEY_ALIAS`. Never commit the key.

## Hey Jarvis

`WakeService` listens in the background and runs `WakeDetector` on the phone. `smoke-test.sh` checks on an emulator that
it starts and keeps running. The wake word models may only be used non-commercially; see [THIRD_PARTY.md](THIRD_PARTY.md).

## Data

API keys are encrypted with the Android Keystore. Memories, tasks and chats stay in the app's private storage. What
you say, along with stored memories, is sent to the AI service you chose. City names for weather go to Open-Meteo.
