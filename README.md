# Telecom Server — Android app

The shop's service phone for the telecom server (h:\projects\telecom).
Package: `software.toolshub.telecomserverapp` · Kotlin + Jetpack Compose · Android 8.0+ (minSdk 26).

API it talks to: the server's `docs/android-phone-api.md`.

## What it does

- Sign in with a **QR** (Admin → Phones → Pair phone (QR)) or with email + password.
- Register the phone: name + SIM numbers (slots read from Android).
- Wait for the admin to approve, then stay connected in the background
  (foreground service, WebSocket to Reverb, heartbeat every minute, reconnect with backoff,
  starts again after a reboot).
- **USSD jobs** (`job.assign`): a job line runs them one at a time. The app dials the code from the
  job's SIM, reads each USSD screen with its Accessibility service, checks the issue rules, then
  the step's `expect`, and types the step's value. `{{PIN}}` is filled from the job. The PIN is
  never written to disk or the log.
  - Before the final (PIN) step every problem is **failed** (nothing was sent, staff can send again).
    After it, an unclear end is **waiting** (the server waits for the wallet SMS / staff check).
  - Results are kept on disk until the server confirms them (`POST /phone/job-result`).
  - `job.status` is answered queued / running / done / unknown. A re-sent msg_id never runs twice.
- **SMS**: every received SMS goes to the server (`POST /phone/sms`, buffered while offline,
  can be turned off on the phone). `sms.send` sends from the asked SIM and reports `app-sms-status`.
- **Pause jobs** switch; an admin pause shows up live (`phone.pause`).
- **Setup list** on the home screen: USSD access, phone, SMS, notifications, battery, screen lock,
  each with its button. A warning notification comes when a job arrives and USSD access is off.
- **Test USSD**: dial an info code (balance, menu) on a SIM and see what the app read.

## Phone setup (once)

1. Install the APK, sign in, register, admin approves.
2. On the home screen press **Allow** on each red / yellow line.
3. **USSD access**: Settings → Accessibility → Installed apps → Telecom Server → On.
   On Android 13+ an APK not from Play Store is blocked at first ("Restricted setting"):
   App info → ⋮ (top right) → **Allow restricted settings**, then turn it on.
4. Screen lock: None or Swipe (USSD dialogs may stay behind a PIN lock screen).
5. Brand phones (Realme / Xiaomi / Vivo): also allow **Auto start** and set battery to
   **No restrictions** for the app, or the system may stop it.
6. **Test USSD** with a balance code to see the phone's menus are read.

A USSD list that needs a person (`ask_user` rule, e.g. offers for this amount): the phone holds the
USSD open, staff get a popup on the admin panel, and their option is typed. Not answered in time:
the request goes to Check, where Send again can carry the option.

**Offers** (POS → Offers, e.g. GP Power Load): the phone dials the operator's code, turns every page of
the offer list ("* Next", "Next Page #" …) and sends them all; nothing is bought. When staff pick one,
the recharge job dials the same code, finds the offer by its text on whatever page it is now, types its
number, then the PIN. Not in the list any more: it stops before the PIN.

**A USSD that stops answering** is cancelled after the seconds the server gives (25 before the PIN,
45 after it) and the next job runs. Before the PIN the job runs once more later; after the PIN never
by itself (the server waits for the wallet SMS, then staff check). Right before every dial the phone
asks the server (`job-start`): a job that was sent again, cancelled or paid meanwhile is not dialed.

**SMS** are saved on the phone first and sent apart from the USSD line; the home screen shows how
many still wait to go to the server.

Not yet: PIN encryption with a phone key.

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
agent/JobLine.kt         job line, results outbox, msg_id memory
agent/BootReceiver.kt    start again after a reboot / update
ussd/UssdEngine.kt       runs one script: steps, rules, money-safe verdicts
ussd/UssdAccessibilityService.kt  reads / answers USSD dialogs (only during a job)
ussd/SimDialer.kt        dial from the chosen SIM
ussd/UssdModels.kt       job, steps, rules, result
ussd/UssdOffers.kt       reads an offer list and its "next page" key (same rules as the server's UssdMenu)
sms/SmsReceiver.kt       received SMS → outbox → server
sms/SmsOutbox.kt         buffered SMS (file), POST /phone/sms
sms/SmsSender.kt         sms.send from a SIM
setup/Readiness.kt       the setup list (what the phone must allow)
sim/SimReader.kt         SIM slots + numbers
ui/MainViewModel.kt      sign in → register → wait → home
ui/Screens.kt            Compose screens
```
