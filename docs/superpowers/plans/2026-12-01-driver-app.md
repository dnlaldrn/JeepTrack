# Driver Android App (minimal stages 6–8) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A real Android phone acts as jeep 202: it reports GPS over MQTT, keeps every fix in a local outbox, uploads the missed ones in a batch after an outage, and texts its latest fix once a minute while MQTT is down.

**Architecture:** One Android app (`android/driver/`, Kotlin). Decision logic (`FallbackPolicy`, `SeqStore`, `ReportBuilder`, `SettingsParser`, `Outbox` batching) is plain Kotlin with JVM unit tests. Android glue (`MqttLink`, `SqliteOutboxStore`, `TrackingService`, `MainActivity`) is checked by hand, first in the emulator, then on Phone A. The wire codec is compiled in from `protocol/kotlin`'s source directory.

**Tech Stack:** Kotlin, Android Gradle Plugin 9.x (built-in Kotlin), minSdk 29, Eclipse Paho MQTT v5 Java client, platform `LocationManager`, `SmsManager`, `SQLiteOpenHelper`, JUnit 5/`kotlin.test`.

**Spec:** `docs/superpowers/specs/2026-12-01-driver-app-design.md` (server side: `docs/superpowers/specs/2026-12-01-sms-fallback-design.md`)

## Global Constraints

- Package `jeeptrack.driver`. minSdk 29, compileSdk 36, targetSdk 35.
- Wire format and SMS text are fixed by `protocol/SPEC.md`: use `Codec.encode(Report)`, `Codec.smsEncode(report, key)`; do not re-implement them. `Report` fields: `version, jeepId, seq, ts (Unix seconds), latE7, lonE7, speedCms, headingCdeg, accuracyDm, flags`.
- MQTT: client id `jeep-<id>`, username `jeep-<id>`, password = token, QoS 1, **clean start = false, session expiry 3600 s**, keepalive 60 s. Topics `jeeptrack/v1/jeep/<id>/pos` (one 28-byte report) and `…/batch` (N ≤ 200 concatenated reports, flags bit0 = 1).
- SMS: starts after MQTT has been down 20 s, then one per 60 s, latest fix only, never a fix older than 10 min (the server rejects > 15 min), at most 200 per UTC day. Stops as soon as MQTT is connected.
- Every fix is written to the outbox **before** publishing; `seq` never repeats, including after a reinstall.
- Secrets (token, SMS key) are entered on the phone and never logged or committed. `android/driver/local.properties` and `app/build/` are gitignored.
- The dev CA (`infra/certs/ca.crt`) is bundled in the app at build time and never committed under `android/`. `ca.key` is never copied anywhere.
- Server serves the demo from the user's laptop on a phone hotspot (Phone A's own, decided after this plan was written; a classmate's phone also works): the broker certificate must contain the laptop's IP on that hotspot (Task 1).
- No server code change. Register the device with `node --env-file=../.env scripts/add-jeep.js --id 202 --plate DRIVER-APP`.

## Review Focus

1. A phone indoors or underground has no GPS fix, so the "latest fix" can be old. The app must not text a fix older than 10 min, or the server rejects it (Task 3 test).
2. The same fix texted twice wastes the daily cap. A second SMS with no new fix is skipped (Task 3 test).
3. Reinstalling the app resets its stored counter. The first `seq` must not collide with rows the server already has for jeep 202 (Task 4 test).
4. A pasted settings string can be malformed (missing token, a SMS key of the wrong length, a gateway number without `+`). It must be rejected with a message, not crash the app (Task 4 test).
5. A batch can exceed the 200-report limit after a long outage, and the server rejects the whole batch if one report is bad. Batches must be split at 200 and every report must carry bit0 (Task 5 test).

---

## File Structure

| File | Responsibility |
|------|----------------|
| `infra/reissue-server-cert.sh` | issue a new broker `server.crt` for an IP using the existing CA |
| `android/driver/{settings.gradle.kts,build.gradle.kts,gradlew*,gradle/wrapper/*}` | Gradle project (wrapper copied from `protocol/kotlin`) |
| `android/driver/app/build.gradle.kts`, `src/main/AndroidManifest.xml` | module, permissions, protocol sources, CA copy |
| `app/src/main/kotlin/jeeptrack/driver/FallbackPolicy.kt` | when to send an SMS |
| `…/SeqStore.kt`, `ReportBuilder.kt`, `SettingsParser.kt` | pure helpers |
| `…/Outbox.kt`, `SqliteOutboxStore.kt` | outbox logic and its SQLite store |
| `…/MqttLink.kt` | MQTT connection |
| `…/TrackingService.kt`, `MainActivity.kt` | foreground service and the one screen |
| `app/src/test/kotlin/jeeptrack/driver/*Test.kt` | unit tests |
| `docs/driver-app.md` | build, install, demo-network checklist |

---

### Task 1: Re-issue the broker certificate for any IP

**Files:** Create `infra/reissue-server-cert.sh`. Modify `docs/run.md` (one pointer line).

**Interfaces:**
- Produces: `bash infra/reissue-server-cert.sh <ipv4>` rewrites `infra/certs/server.crt` and `server.key` with SAN `DNS:localhost, IP:127.0.0.1, IP:<ipv4>`, signed by the existing `ca.crt`/`ca.key` (the CA is not regenerated, so a bundled `ca.crt` stays valid).

- [ ] **Step 1: Write the script** modelled on `infra/gen-certs.sh` (same `openssl` flags, `MSYS_NO_PATHCONV=1`), but skip the CA step, require `ca.key` to exist, reject an argument that is not an IPv4, and also `docker compose -f infra/docker-compose.yml --env-file .env restart mosquitto`.
- [ ] **Step 2: Verify.** Run `bash infra/reissue-server-cert.sh 192.168.43.77`. Expected: `openssl x509 -in infra/certs/server.crt -noout -ext subjectAltName` lists `IP Address:192.168.43.77`; `openssl verify -CAfile infra/certs/ca.crt infra/certs/server.crt` prints `OK`; `sha256` of `ca.crt` is unchanged before and after; a bad argument (`bash infra/reissue-server-cert.sh nope`) exits non-zero. Then re-run with the laptop's real LAN IP to restore it.
- [ ] **Step 3: Commit** (`infra: re-issue broker cert for a new IP without changing the CA`).

---

### Task 2: Android project that builds an APK with the protocol codec

**Files:** Create everything under `android/driver/` listed above, plus `.gitignore` entries for `android/driver/local.properties`, `android/driver/.gradle`, `android/driver/app/build`.

**Interfaces:**
- Produces: `./gradlew :app:assembleDebug` and `./gradlew :app:testDebugUnitTest` work from `android/driver/`; test sources can use `jeeptrack.protocol.Codec` and `Report`; the CA is available to the app as raw resource `R.raw.dev_ca`.

- [ ] **Step 1: Write the failing test** `app/src/test/kotlin/jeeptrack/driver/CodecSmokeTest.kt`: `Codec.encode(Report(1, 202, 5L, 1_794_000_000L, 137633000, 1210650000, 500, 9000, 50, 0)).size == 28`. Run `./gradlew :app:testDebugUnitTest`. Expected: FAIL (project does not exist yet).
- [ ] **Step 2: Create the project.** Copy `gradlew`, `gradlew.bat`, `gradle/wrapper/*` from `protocol/kotlin`. `settings.gradle.kts` includes `:app`. Pin the Android Gradle Plugin to the latest stable 9.x whose minimum Gradle is ≤ 9.8.2 (the wrapper's version); use its built-in Kotlin (no separate Kotlin plugin). `compileSdk 36`, `minSdk 29`, `targetSdk 35`, Java 17. Add the protocol sources by pointing the main source set at `../../../protocol/kotlin/src/main/kotlin` (relative to `app/`; if the new DSL rejects that, add a Gradle `Copy` task that copies that directory into `build/generated/protocol` and add that directory instead). Add a Gradle task that copies `../../infra/certs/ca.crt` to `app/build/generated/res/raw/dev_ca.crt` and registers it as a resource directory (fail with a clear message if the file is missing). Dependencies: `org.eclipse.paho:org.eclipse.paho.mqttv5.client:1.2.5`, `testImplementation(kotlin("test"))`, `testImplementation("org.json:json:20250517")`. Write `local.properties` with `sdk.dir` for `%LOCALAPPDATA%\Android\Sdk`. Manifest: permissions `INTERNET, ACCESS_NETWORK_STATE, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION, FOREGROUND_SERVICE, FOREGROUND_SERVICE_LOCATION, POST_NOTIFICATIONS, SEND_SMS`; a placeholder `MainActivity`; a `TrackingService` entry with `foregroundServiceType="location"` (the class arrives in Task 7; for now a stub).
- [ ] **Step 3: JDK.** Run with `JAVA_HOME=C:\Program Files\Java\jdk-25`. If Gradle/AGP reject JDK 25, stop and ask the user to install a JDK 21 (Temurin); do not change the app's Java target to work around it.
- [ ] **Step 4: Run to verify:** `./gradlew :app:testDebugUnitTest :app:assembleDebug`. Expected: the smoke test passes and `app/build/outputs/apk/debug/app-debug.apk` exists. The first run downloads dependencies; it needs internet.
- [ ] **Step 5: Commit** (`feat(android): driver app project that builds with the protocol codec`).

---

### Task 3: `FallbackPolicy`

**Files:** Create `app/src/main/kotlin/jeeptrack/driver/FallbackPolicy.kt` and `app/src/test/kotlin/jeeptrack/driver/FallbackPolicyTest.kt`.

**Interfaces:**
- Produces:
  - `enum class SmsAction { NONE, SEND }`
  - `class FallbackPolicy(downAfterMs: Long = 20_000, everyMs: Long = 60_000, dailyCap: Int = 200, maxFixAgeMs: Long = 600_000)`
  - `fun onTick(nowMs: Long, mqttConnected: Boolean, fixSeq: Long?, fixTsMs: Long?): SmsAction`. `SEND` means the caller sends the fix `fixSeq` now; the policy records it. State is kept inside the instance.

- [ ] **Step 1: Write the failing tests** (a `tick(t, connected = false, seq = 1, fixTs = t)` helper; names → assertions):
  - `no SMS while connected` → `NONE` for any `t`.
  - `waits 20 s after the first disconnected tick` → first tick at `t0` is `NONE`; at `t0 + 19_999` `NONE`; at `t0 + 20_000` `SEND`.
  - `one per 60 s, only with a new fix` → after `SEND` at `s`: new fix at `s + 30_000` `NONE`; new fix at `s + 60_000` `SEND`; the same `fixSeq` again at `s + 120_000` `NONE`.
  - `reconnecting restarts the 20 s timer` → down, connected tick, down again at `u`: `NONE` until `u + 20_000`.
  - `a fix older than 10 min is never sent` → `fixTsMs = t - 600_001` gives `NONE`; `t - 600_000` can send. No fix (`null`) gives `NONE`.
  - `daily cap` → `dailyCap = 2`: third send attempt the same UTC day is `NONE`; the first attempt after `00:00 UTC` the next day is `SEND`.
- [ ] **Step 2: Run to verify failure:** `./gradlew :app:testDebugUnitTest --tests '*FallbackPolicyTest*'`. Expected: FAIL (class missing).
- [ ] **Step 3: Implement** `FallbackPolicy` per the signature. UTC day = `nowMs / 86_400_000`.
- [ ] **Step 4: Run to verify pass:** same command, Expected: PASS.
- [ ] **Step 5: Commit** (`feat(android): SMS fallback timing policy`).

---

### Task 4: Pure helpers `SeqStore`, `ReportBuilder`, `SettingsParser`

**Files:** Create the three classes and their tests (`SeqStoreTest`, `ReportBuilderTest`, `SettingsParserTest`) under the same folders as Task 3.

**Interfaces:**
- Produces:
  - `interface SeqPrefs { fun get(): Long; fun put(v: Long) }` and `class SeqStore(prefs: SeqPrefs) { fun next(nowSec: Long): Long }`. First call on empty prefs (value 0) returns `nowSec`; every later call returns the stored value + 1; the result is persisted before returning.
  - `fun buildReport(jeepId: Int, seq: Long, tsSec: Long, lat: Double, lon: Double, speedMps: Float, bearingDeg: Float, accuracyM: Float, flags: Int = 0): Report`.
  - `data class DriverSettings(val serverUri: String, val jeepId: Int, val token: String, val smsKey: ByteArray, val gateway: String)` and `object SettingsParser { fun parse(json: String): DriverSettings }` (throws `IllegalArgumentException` with a short message). Keys: `uri, jeepId, token, smsKey (64 hex chars), gateway`.

- [ ] **Step 1: Write the failing tests:**
  - `SeqStoreTest`: `first value is nowSec` (`1_794_000_000`), `then consecutive`, `a second SeqStore on the same prefs continues`, `a fresh prefs after a reinstall starts at the new nowSec, higher than the old last value` (old last = start + 100 fixes; new nowSec = start + 1_000).
  - `ReportBuilderTest`: lat 13.7633, lon 121.065, 5.0 m/s, bearing 90, accuracy 5.0 → `latE7 137633000, lonE7 1210650000, speedCms 500, headingCdeg 9000, accuracyDm 50, version 1`; bearing -90 → `27000`; bearing 360 → `0`; speed 1000 → `65535`; negative speed → `0`; accuracy 10000 → `65535`.
  - `SettingsParserTest`: a valid JSON round-trips (`uri "ssl://192.168.43.77:8883"`, `jeepId 202`, 64-hex `smsKey` → 32 bytes, `gateway "+639633535638"`); each of these throws `IllegalArgumentException`: missing `token`, `smsKey` of 63 chars, non-hex `smsKey`, `uri` with scheme `http`, `jeepId` 0 or 70000, `gateway` without a leading `+`, input that is not JSON. An empty `gateway` is allowed (SMS disabled).
- [ ] **Step 2: Run to verify failure,** **Step 3: implement** (use `org.json.JSONObject` in main), **Step 4: run to verify pass:** `./gradlew :app:testDebugUnitTest`.
- [ ] **Step 5: Commit** (`feat(android): seq store, report builder and settings parser`).

---

### Task 5: Outbox with batching and its SQLite store

**Files:** Create `Outbox.kt`, `SqliteOutboxStore.kt`, `OutboxTest.kt` (with an in-memory `OutboxStore` inside the test file).

**Interfaces:**
- Consumes: `Report`, `Codec.encode` (Task 2).
- Produces:
  - `interface OutboxStore { fun add(r: Report); fun markSent(seq: Long); fun unsent(): List<Report> /* oldest seq first */ }`
  - `class Outbox(store: OutboxStore, maxBatch: Int = 200) { fun add(r: Report); fun markSent(seq: Long); fun batches(): List<Batch> }` where `class Batch(val payload: ByteArray, val seqs: List<Long>)`; each report in `payload` is `r.copy(flags = r.flags or 1)` encoded with `Codec.encode`.
  - `class SqliteOutboxStore(context: Context) : OutboxStore` (`SQLiteOpenHelper`, table `outbox(seq INTEGER PRIMARY KEY, report columns…, sent INTEGER)`; `add` uses `INSERT OR IGNORE`).

- [ ] **Step 1: Write the failing test** (`OutboxTest`): 450 reports with seq 1..450 → `batches()` has sizes 200, 200, 50 in seq order; every report decodes (`Codec.decode`) with `flags and 1 == 1`; `payload.size == 28 * size`; after `markSent(1..200)` the first batch starts at seq 201; an empty outbox gives an empty list.
- [ ] **Step 2: Run to verify failure,** **Step 3: implement** `Outbox` and `SqliteOutboxStore`, **Step 4: run to verify pass:** `./gradlew :app:testDebugUnitTest :app:assembleDebug` (the store is compile-checked here and exercised in Task 7).
- [ ] **Step 5: Commit** (`feat(android): outbox with batching`).

---

### Task 6: `MqttLink`

**Files:** Create `MqttLink.kt`.

**Interfaces:**
- Consumes: `DriverSettings` (Task 4).
- Produces: `class MqttLink(settings: DriverSettings, caPem: InputStream?, listener: Listener)` with `interface Listener { fun onConnected(); fun onDisconnected() }`; `fun start()`, `fun stop()` (disconnect and stop reconnecting), `val connected: Boolean`, `fun publishPos(report: ByteArray, onAck: () -> Unit)`, `fun publishBatch(payload: ByteArray, onAck: () -> Unit)`. Publishing while disconnected does nothing (the outbox already has the data).

- [ ] **Step 1: Implement** with Paho `MqttAsyncClient`, MQTT v5, `cleanStart = false`, `sessionExpiryInterval = 3600`, keepalive 60, `automaticReconnect = true` (max delay 30 s), username `jeep-<id>`, password = token, QoS 1. For `ssl://` URIs build an `SSLSocketFactory` whose trust store contains only the supplied CA (`caPem`); for `tcp://` URIs (emulator only) use no TLS. `onAck` runs when the broker acknowledges the publish. `listener.onConnected` fires on every (re)connect, `onDisconnected` on connection loss and on `stop()`.
- [ ] **Step 2: Verify it compiles:** `./gradlew :app:assembleDebug`. Expected: BUILD SUCCESSFUL. Behaviour is verified in Task 7 (emulator against the broker's plain listener) and Task 8 (TLS on Phone A).
- [ ] **Step 3: Commit** (`feat(android): MQTT link with persistent session and TLS`).

---

### Task 7: Foreground service and screen, verified in the emulator

**Files:** Create `TrackingService.kt`, `MainActivity.kt` (+ layout), update the manifest.

**Interfaces:**
- Consumes: Tasks 3–6.

- [ ] **Step 1: Implement `MainActivity`:** a "Paste settings" button (reads the clipboard, `SettingsParser.parse`, stores the JSON in `SharedPreferences`, shows the error text on failure), runtime permission requests (location, notifications, SMS), Start/Stop buttons, a "Simulate dead zone" switch, and a status text refreshed every second from the service: connected or not, last fix time, unsent count, SMS sent today, last error.
- [ ] **Step 2: Implement `TrackingService`** (foreground, notification "JeepTrack running", type location). On start: load settings, open `MqttLink`, `Outbox(SqliteOutboxStore)`, `SeqStore` (backed by `SharedPreferences`), request `LocationManager` updates every 10 s from both `GPS_PROVIDER` and `NETWORK_PROVIDER` (a fix indoors may come only from the network provider), keeping the newest. For each fix: `SeqStore.next` → `buildReport` → `Outbox.add` → if `link.connected`, `publishPos` and `Outbox.markSent` on ack. `onConnected`: for each `Outbox.batches()` entry `publishBatch` and `markSent` for its seqs on ack. Once a second: `FallbackPolicy.onTick`; on `SEND`, `SmsManager.sendTextMessage(gateway, null, Codec.smsEncode(report, smsKey), null, null)` for the newest fix and bump today's counter. The dead-zone switch calls `link.stop()`; switching off calls `link.start()`. If a permission or the settings are missing, show that in the status and do not start.
- [ ] **Step 3: Build and install in the emulator:** create or reuse an AVD from the installed system image, start it, `adb install -r app/build/outputs/apk/debug/app-debug.apk`. Register the device (`add-jeep.js --id 202 …`, note the token and SMS key), paste settings with `uri` `tcp://10.0.2.2:1883` (the emulator's route to the laptop's loopback broker listener) and a dummy `gateway`.
- [ ] **Step 4: Verify (Expected for each):**
  - `adb emu geo fix 121.065 13.7633`, Start. The server (`docker exec jeeptrack-db-1 psql -U jeeptrack -c "SELECT source, count(*) FROM positions WHERE jeep_id = 202 GROUP BY source"`) shows `mqtt` rows increasing about every 10 s.
  - Switch "Simulate dead zone" on: no new `mqtt` rows, the unsent count grows, and after about 20 s the status shows SMS sent ≥ 1 (the emulator accepts the text; there is no gateway behind it).
  - Switch it off: the unsent count returns to 0 and `batch` rows appear, with no duplicate `seq` for jeep 202.
  - Stop and Start again, or kill and restart the app: `seq` continues (no value lower than before for jeep 202).
- [ ] **Step 5: Commit** (`feat(android): tracking service and screen`).

---

### Task 8: Demo network, docs and the real phone

**Files:** Create `docs/driver-app.md`. Modify `docs/sms-fallback.md` (one pointer line).

- [ ] **Step 1: Write `docs/driver-app.md`** with: build (`JAVA_HOME`, `./gradlew :app:assembleDebug`), install (`adb install -r …`, or copy the APK and allow unknown apps), the settings JSON and how to produce it (`add-jeep.js --id 202 --plate DRIVER-APP --json` gives `token` and `sms_key`; add `uri` and `gateway`; copy the line to the phone's clipboard, e.g. by messaging it to yourself), and the **demo-day checklist**: 1) connect the laptop to the classmate's hotspot; find its IPv4 (`ipconfig`); set `LAN_IP` in `.env`; `bash infra/reissue-server-cert.sh <ip>`; 2) allow inbound TCP 8883 in Windows Firewall for the hotspot network (an administrator action; the user does this) and test from Phone A's browser or `adb shell` that `<ip>:8883` accepts a connection; 3) Phone A joins the same hotspot, `uri` = `ssl://<ip>:8883`; 4) `ngrok http 8080` and Phone B's forwarder rule with the new URL (`docs/sms-fallback.md`), Phone B on mobile data; 5) the three demo checks from the design doc.
- [ ] **Step 2: Real-phone checks (Expected):** (a) the app on Phone A shows connected and jeep 202 appears on the map within 5 s; (b) switch dead-zone on: about 20 s later Phone B forwards a text, the server log shows `sms_stored` with `delay_s`, and the marker reads "via SMS"; (c) switch it off: batch rows arrive and the unsent count returns to 0, with no duplicate `seq`. Record `delay_s` values in the ledger.
- [ ] **Step 3: Commit** (`docs: driver app build, install and demo checklist`).

---

## Self-review

- **Spec coverage:** setup, service, MQTT, outbox/batch, SMS fallback, dead-zone switch (Tasks 5–7); jeep 202 registration, hotspot certificate, Phone B rule (Tasks 1, 8); unit tests for the policy, seq, report, settings and batching (Tasks 3–5); manual checks (Tasks 7–8). Non-goals (QR, encryption, battery screens, 30-minute and 20-toggle tests) are not planned.
- **Deviations from the design, to tell the user:** the outbox uses `SQLiteOpenHelper`, not Room (Room needs a code-generation plugin matching the Kotlin version on AGP 9, a build risk tonight); settings are pasted as one JSON string from the clipboard (typing a 64-character SMS key is error-prone); location uses the platform `LocationManager` with GPS and network providers, not Google's fused provider (no Play Services dependency, and an indoor demo needs the network provider).
- **Not exercised by automated tests:** `MqttLink`, `SqliteOutboxStore`, `TrackingService`, `MainActivity`, the real SMS leg, and TLS to the broker. They are checked by hand in Tasks 7 and 8.
