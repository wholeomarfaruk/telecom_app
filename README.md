# Telecom Server — Android app

The shop's service phone for the telecom server (h:\projects\telecom).
Package: `software.toolshub.telecomserverapp` · Kotlin + Jetpack Compose · Android 8.0+ (minSdk 26).

API it talks to: the server's `docs/android-phone-api.md`.

## Phase 1 (this version)

- Sign in with a **QR** (Admin → Phones → Pair phone (QR)) or with email + password.
- Register the phone: name + SIM numbers (slots read from Android).
- Wait for the admin to approve, then stay connected in the background
  (foreground service, WebSocket to Reverb, heartbeat every minute, reconnect with backoff).
- Every socket message is acknowledged (`app-received`).
- **Pause jobs** switch (POST /phone/pause); an admin pause shows up live (`phone.pause`).
- Not yet: USSD. A `job.assign` is answered *failed* at once ("This app version can't run USSD jobs yet"),
  so no request is left waiting. A `job.status` is answered *unknown*.

Next phases: USSD engine (Accessibility service) + job line, SMS, hardening.

## Build and run

1. Install **Android Studio** (it brings the JDK and the Android SDK).
2. *File → Open* → this folder. Let it sync (it downloads Gradle 8.11.1 and the libraries the first time).
3. On the phone: *Developer options → USB debugging* on, plug it in, allow the PC.
4. Press **Run ▶**. The debug APK is in `app/build/outputs/apk/debug/`.

There is no `gradlew` script in the folder yet. For command-line builds, run once in Android Studio's
Gradle panel: *Tasks → build setup → wrapper*. Then `gradlew assembleDebug`.

## Server for a phone on the same Wi-Fi

The phone can't reach `localhost` or `127.0.0.1`. Use the PC's LAN address, e.g. `http://192.168.0.104:8000`.

```
php artisan serve --host=0.0.0.0 --port=8000
php artisan reverb:start            # restart it after server code changes
php artisan schedule:work           # timeouts, job checks
```

In the server's `.env`:

```
AGENT_SERVER_URL=http://192.168.0.104:8000      # goes into the QR
# AGENT_SOCKET_URL=ws://192.168.0.104:8080      # only if the default (same host, REVERB_PORT) is wrong
```

Allow ports 8000 and 8080 in the Windows firewall for the private network.

## Security notes

- Plain `http://` / `ws://` works in **debug builds only** (`src/debug/AndroidManifest.xml`).
  A release build needs `https://` and `wss://`.
- The device id + secret and the token are kept in EncryptedSharedPreferences (Android Keystore).
  They are never shown or logged. A PIN must never go into the activity log either.
- `allowBackup` is off: a restored phone signs in again and the admin approves it again.

## Code map

```
TelecomApp.kt            one Store + one Api
data/Store.kt            encrypted settings: device identity, server, token
data/DeviceInfo.kt       the "device" object sent with login / pair
net/Api.kt               HTTP calls ({server}/api/...), never throw
agent/PusherSocket.kt    small Pusher-protocol client on OkHttp WebSocket
agent/AgentService.kt    foreground service: status → socket → auth → subscribe → messages
agent/AgentState.kt      live status / paused / activity log for the screen
agent/Notifications.kt   the ongoing notification
sim/SimReader.kt         SIM slots + numbers
ui/MainViewModel.kt      sign in → register → wait → home
ui/Screens.kt            Compose screens
```
