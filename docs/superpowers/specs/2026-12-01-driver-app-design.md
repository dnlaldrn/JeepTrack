# Driver Android app (README stages 6, 7 and 8 driver side), minimal — Design

Date: 2026-12-01. Demo: 2026-12-02. Status: **draft, awaiting approval.** Size: a project, scoped down to one evening.

## Intent
Show a real Android phone acting as a jeepney that (a) reports its GPS to the server over MQTT, (b) keeps every fix when the connection drops and uploads the missed ones afterwards, and (c) while MQTT is down, texts its latest position so the map still shows it. This replaces the simulator for the demo's dead-zone story. The server side of the SMS fallback is already built (`docs/superpowers/specs/2026-12-01-sms-fallback-design.md`).

## What the user told us
- Option 1 chosen: one minimal real app covering stages 6, 7 and 8 together, with the simulator demo kept as the safety net.
- Demo is tomorrow. The driver phone must be on the same network as the laptop. Decision (later on 2026-12-01): **Phone A hosts its own mobile hotspot using its own data and the laptop joins it** (a classmate's hotspot or shared Wi-Fi remain alternatives). The app reaches the broker over that local network, so the MQTT leg uses no mobile data.
- **Phone A** (with the user) runs the driver app, with a SIM that has texting load. **Phone B** (user has it, can set it up tonight) becomes the gateway: forwarder app, internet, rule posting to the ngrok URL.

## Goals
- Phone A shows up on the commuter map as a new jeep (id 202), updated about every 10 s, coming from `source='mqtt'`.
- A debug switch "simulate dead zone" blocks MQTT without airplane mode. While it is on, fixes are stored locally, and after 20 s the app texts one `JT1:` SMS per minute to the gateway number. The server stores them as `source='sms'` and the marker reads "via SMS".
- Switching the dead zone off: MQTT reconnects, SMS stop, and the stored fixes upload in one batch (`flags` bit0 set). The server ends up with every `seq` and no duplicates.
- No server code change is needed (all of this already exists), only registering jeep 202.

## Non-goals (cut for tonight)
- QR setup, encrypted preferences, battery-optimization exemption screens (the user sets battery to Unrestricted by hand).
- The README acceptance runs: 30 min with the screen off, 20 LTE/Wi-Fi toggles, median reconnect ≤ 3 s, 5-minute forced outage measurement.
- `NetworkCallback` forced-reconnect logic (the library's automatic reconnect is used), pruning rows older than 24 h.
- MQTT over mobile data (needs a public MQTT address; not available on the free ngrok plan).
- iOS, Play Store packaging, any UI beyond a setup screen, a status screen and the debug switch.

## Anti-goals
- A build that works only on the emulator. The demo succeeds only if it runs on Phone A.
- The app losing a fix on restart (the outbox is written before publishing; `seq` never repeats).

## Constraints
- Kotlin, minSdk 29 (README). Reuse the existing codec: `Codec.encode(Report)`, `Codec.smsEncode(report, key)` in `protocol/kotlin` (JVM, Kotlin 2.4.21, Java 21 target).
- Toolchain on this PC: Android SDK at `%LOCALAPPDATA%\Android\Sdk` (platforms 35 and 36, build-tools 36.0.0, platform-tools, emulator, system images). Only JDK 25 is installed; no Android Studio found. Build with the Gradle wrapper from the command line.
- **The broker certificate is issued for `localhost` and `LAN_IP` only** (`infra/gen-certs.sh`). The phone connects to the laptop's IP on the demo network. If that IP differs from `LAN_IP` in `.env` (it will on Phone A's hotspot, and it can change when the hotspot is switched off and on), re-issue the server certificate with `bash infra/reissue-server-cert.sh <ip>`. It keeps the CA, so the app does not need a rebuild.
- The phone reaches the broker at `mqtts://<LAN_IP>:8883`. Broker user `jeep-202`, password = device token, clean start = false, session expiry 3600 s, keepalive 60 s, QoS 1, client id `jeep-202` (protocol/SPEC.md).
- The SMS needs `jeep 202`'s `sms_key` (hex, printed once by `add-jeep.js`), so the setup screen takes it as well as the token.
- The server rejects an SMS whose `ts` is older than 15 min or more than 2 min ahead, so the phone's clock must be right (automatic network time).

## Approaches considered
1. **Minimal real app covering stages 6, 7 and 8. Chosen.** The most that shows the real thing tomorrow. Risk: a Kotlin, Gradle, permissions, TLS and SMS build in one evening, untested on a device until late.
2. **Keep the simulator for tomorrow, build the real app afterwards.** Safe but shows no real driver app. Kept as the safety net, because the simulator dead-zone demo (`--sms direct` or `--sms phone`) already works.
3. **App posting over HTTPS instead of MQTT** (reusing an OwnTracks-style endpoint plus a batch endpoint). Easier tonight, but loses the persistent MQTT session, which is the README's "home address" idea. Rejected.

## Design

### Structure (`android/driver/`)
One Android app module, with the codec included from `protocol/kotlin` (as a project in a multi-project build). Pure logic is kept out of Android classes so it can be unit-tested on the JVM:

- **`FallbackPolicy`** (pure): `onTick(nowMs, mqttConnected, hasFix) → Action` where `Action` is `None` or `SendSms`. Rules: no SMS while MQTT has been down less than 20 s; once down 20 s or more, one SMS per 60 s; none while connected; none after 200 SMS in a UTC day.
- **`Outbox`** over a local database (Room): `add(report bytes, seq, createdAt)` before publishing; `markSent(seq)` after the publish is acknowledged; `unsent()` oldest first; chunks of at most 200 per batch publish.
- **`SeqStore`**: persists `seq`, increments once per GPS fix, never resets, even across restarts.
- **`ReportBuilder`**: Android `Location` → `Report` (units per protocol/SPEC.md: degrees ×1e7, cm/s, degrees ×100, decimeters).
- **`TrackingService`** (foreground service with a persistent notification): location updates (high accuracy, 10 s), then for each fix: `SeqStore` → `Outbox.add` → publish `…/pos` if connected → on PUBACK `markSent`. Every second it asks `FallbackPolicy` what to do and sends the SMS with `SmsManager`, built with `Codec.smsEncode`.
- **`MqttLink`**: MQTT v5 client over TLS using the bundled dev CA, persistent session, automatic reconnect. On (re)connect it uploads the outbox backlog on `…/batch` (flags bit0 set), then continues live. The debug switch makes it refuse to connect and drop the connection.
- **`MainActivity`**: setup (server host, jeep id, token, SMS key, gateway number), permissions, Start/Stop, "simulate dead zone" switch, and a status line (connected or not, last fix, unsent count, SMS sent today).

### Settings
Server host and port 8883, jeep id (202), token, SMS key, gateway number. Stored in plain preferences (a stated shortcut). The dev CA file (`infra/certs/ca.crt`) is copied into the app at build time; the CA is a public certificate, not a secret.

### Server and demo setup
- `node scripts/add-jeep.js --id 202 --plate DRIVER-APP` (prints token and SMS key once).
- Phone B: install the forwarder app and the rule from `docs/sms-fallback.md`, with the ngrok URL. The "gateway number" typed into the driver app is Phone B's number.
- Demo network: Phone A's hotspot (see above). Set `LAN_IP` to the laptop's IP on it, run `infra/reissue-server-cert.sh <ip>` (this also restarts the broker), and put `ssl://<ip>:8883` in the app settings. The checklist is in `docs/driver-app.md`.

### Tests
- JVM unit tests (JUnit, in the app module): `FallbackPolicy` (19 s down gives nothing, 20 s gives one, a second one at 79 s but not 70 s, reconnect stops them, the 201st SMS in a day is refused), `SeqStore` (persists across instances), `ReportBuilder` units (a fix at lat 13.7633, lon 121.065, 5 m/s, bearing 90 gives the expected integers), `Outbox` ordering and chunking with an in-memory database.
- By hand: emulator first (set a mock location, simulated SMS to the console), then Phone A with the real checks in "Demo check" below.

## Demo check (what must work tomorrow)
1. Phone A, app started: jeep 202 moves on the map within 5 s.
2. Switch "simulate dead zone" on: after about 20 s the first SMS leaves, the server logs `sms_stored`, the marker shows "via SMS" and does not turn gray, and the app's unsent count grows.
3. Switch it off: the unsent count returns to 0, the batch arrives (`source='batch'`), and `SELECT … GROUP BY source` shows no duplicate `seq`.

## Calls I made (not yours)
- Jeep id 202, plain preferences, Room for the outbox, the SMS key entered by hand.
- Eclipse Paho MQTT v5 Java client (pure Java) in the foreground service, not the deprecated Paho Android service.
- Include `protocol/kotlin` as a project in the build; if that fights the Android plugin, copy `Codec.kt` into the app and note it.
- Copy `ca.crt` into the app at build time instead of committing a second copy.
- A single "simulate dead zone" switch also covers the real-world case for the demo.

## Risks
- **Time:** untested on a device until late. If Phone A isn't reporting by the time you present, run the simulator demo (option 2).
- **Toolchain:** only JDK 25; the Android Gradle plugin and Kotlin 2.4.21 may need a different JDK or version. The first build downloads a lot (needs internet).
- **Certificate/IP:** a wrong IP in the certificate fails the TLS handshake with an unhelpful error.
- **Android limits:** foreground-service location needs the right permissions and a notification on Android 13+; background location may need "Allow all the time". SMS sending needs the SMS permission and a SIM with load.
- **Clock:** the SMS window depends on both clocks being correct.
- **Phone B:** the forwarder rule needs the ngrok URL, which changes whenever ngrok restarts.

## Left open (builder's call, or yours)
- Exact library versions and the build layout.
- Whether to show a map or any UI beyond the status line (not planned).
- Which demo network (see Server and demo setup): yours to decide.
