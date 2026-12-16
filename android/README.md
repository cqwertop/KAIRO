# KAIRO Android companion

The Android project is a native companion for the desktop KAIRO process. It sends typed or dictated prompts to
the desktop AI, exposes mute/stop controls, and provides a home-screen status/ASK widget. It is not a standalone
AI runtime.

## Build the APK

Open this `android` directory in Android Studio and build the `app` debug variant, or run
`.\gradlew.bat assembleDebug` from this directory. The APK is written to
`app/build/outputs/apk/debug/app-debug.apk`. The project needs Android SDK 35 and a Java 17+ toolchain.

## Pair over a private VPN

1. Install and connect a private VPN such as Tailscale on both the KAIRO PC and phone. Do not expose port 8765
   directly to the public internet.
2. In `data/settings.json` on the PC, enable the dashboard's remote listener and allow only the two VPN IPs:

   ```json
   {
     "dashboard": {
       "remote_access": true,
       "allowed_hosts": ["<desktop VPN IP>"],
       "allowed_clients": ["<phone VPN IP>"]
     }
   }
   ```

3. Restart desktop KAIRO, open its dashboard, and copy the one-time pairing code shown near the top.
4. On the phone, enter `http://<desktop VPN IP>:8765` and the code, then tap **PAIR**. Codes expire after ten
   minutes; use **NEW CODE** in the desktop dashboard to rotate one.
5. Add the KAIRO widget from the Samsung launcher. It shows desktop status and opens the app to ask KAIRO.

Pairing tokens are stored on the PC as SHA-256 hashes and in the app's private storage. The private VPN carries
the HTTP connection; the server additionally checks the exact Host and client IP allowlists.

## Current Android limits

The current companion can send commands to desktop KAIRO and control its microphone/speech. It does not yet
automate other Android apps, read arbitrary phone files, or implement an Accessibility Service. Android keeps
other apps' private data isolated; file access must be user-selected, and UI automation requires an explicitly
enabled, separately designed Accessibility Service.
