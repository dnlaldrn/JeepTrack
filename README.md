# JeepTrack

Real-time jeepney arrival tracker for the **Alangilan → Batangas City Grand Terminal** route, built for CS 312 Mobile Computing (BatStateU).

Driver phones send GPS over **4G LTE (MQTT over TLS)**. In data dead zones they fall back to **GSM SMS**. A server computes **ETAs per stop** and pushes them to a **commuter PWA** and a **terminal kiosk**.

Source: `CS312-LA2 - JeepTrack Proposal.docx`. Final demo: first week of December 2026.

---

## The problem

Commuters on the route cannot tell when the next jeepney will arrive. They wait at the roadside without knowing whether one is two minutes or twenty minutes away.

JeepTrack puts a phone in each jeepney. The phone reports its position, the server turns positions into per-stop arrival times, and commuters see them on a map in their browser.

The hard part is that the sender is a **moving phone on an unreliable network**. The design answers one question: what happens to a position report when the phone enters a dead zone, changes network, or the app is killed? The goals set by the proposal:

| ID | Requirement | Target |
|----|-------------|--------|
| R1 | Location reaches the server and commuter app quickly (LTE) | ≤ 5 s end to end in ≥ 90% of reports |
| R2 | Reports continue in data dead zones | SMS fallback received ≤ 30 s in ≥ 90% of trials; 0 lost points after data returns |
| R3 | Session survives a handoff or IP change | Reconnect ≤ 3 s; 0 duplicate points stored |
| R4 | Reports are authentic | 100% of bad-HMAC, non-TLS and bad-token reports rejected |
| — | ETA accuracy | Mean absolute error ≤ 2 min |
| — | Driver app battery | ≤ 8% per hour with the screen off |

### How it works

```
Driver phone (Android) --4G LTE, MQTT/TLS--> Mosquitto broker --sub--> Node.js server --WebSocket--> Commuter PWA / Kiosk
        |                                                                ^
        +--GSM SMS (fallback)--> SMS gateway phone --HTTPS---------------+
Simulator (Python) --MQTT/TLS--> Mosquitto broker   (test fleet of 10 virtual jeepneys)
Server <--> PostgreSQL + PostGIS
```

| Component | Tech | Folder |
|-----------|------|--------|
| Wire protocol and codecs | spec plus JS, Python and Kotlin implementations | [`protocol/`](protocol/) |
| Broker | Eclipse Mosquitto 2, MQTT 5, TLS, port 8883 | [`infra/mosquitto/`](infra/mosquitto/) |
| Database | PostgreSQL 16 + PostGIS (Docker) | [`infra/db/`](infra/db/) |
| Server | Node.js 20, Express, `mqtt`, `ws`, `pg` | [`server/`](server/) |
| Simulator | Python 3.11, `paho-mqtt` | [`simulator/`](simulator/) |
| Commuter PWA and kiosk | HTML/JS, Leaflet, OpenStreetMap | [`web/`](web/) |
| Driver app | Android (Kotlin), `LocationManager`, Paho MQTT v5, SQLite outbox, `SmsManager` | [`android/driver/`](android/driver/) |
| SMS gateway | an off-the-shelf Android forwarder app, or an iPhone Shortcut | [`docs/sms-fallback.md`](docs/sms-fallback.md), [`docs/phone-a-iphone.md`](docs/phone-a-iphone.md) |
| Evaluation | Python scripts | [`eval/`](eval/) |

---

## Mobile computing principles applied

The longer explanation of each is in [`docs/project-flow.md`](docs/project-flow.md), section 4.

| Principle | How it is applied | Files |
|-----------|-------------------|-------|
| **Location sensing** | The driver app asks Android's `LocationManager` for GPS and network fixes every 10 s and reports the newest one (up to 2 min old). | [`TrackingService.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/TrackingService.kt), [`ReportBuilder.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/ReportBuilder.kt) |
| **Mobile data and lightweight messaging** | MQTT over TLS, QoS 1, small publishes, 60 s keepalive. | [`MqttLink.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/MqttLink.kt), [`mosquitto.conf`](infra/mosquitto/mosquitto.conf) |
| **Session continuity across IP changes** (the Mobile IP "home address" idea) | A fixed client ID `jeep-{id}`, clean start false, session expiry 3600 s and automatic reconnect: the broker keeps the session when the phone's IP changes. | [`MqttLink.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/MqttLink.kt), [`SPEC.md`](protocol/SPEC.md) |
| **Disconnected operation (store-and-forward)** | Every fix is written to a SQLite outbox first and marked sent only after PUBACK. On reconnect the unsent rows go out in batches of up to 200. | [`Outbox.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/Outbox.kt), [`SqliteOutboxStore.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/SqliteOutboxStore.kt), [`TrackingService.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/TrackingService.kt) |
| **Idempotent delivery** | A per-device `seq` that survives restarts, and a `(jeep_id, seq)` primary key with `ON CONFLICT DO NOTHING`, so retries, batches and SMS copies never create duplicates. | [`SeqStore.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/SeqStore.kt), [`001_init.sql`](infra/db/migrations/001_init.sql), [`ingest.js`](server/src/ingest.js) |
| **Out-of-band fallback channel (GSM SMS)** | After 20 s without MQTT the phone texts its newest fix once a minute, at most 200 a day, never the same fix twice and never one the server would reject as too old. | [`FallbackPolicy.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/FallbackPolicy.kt), [`sms.js`](server/src/sms.js), [`sms-fallback.md`](docs/sms-fallback.md), [`phone-a-iphone.md`](docs/phone-a-iphone.md) |
| **Bandwidth and message-size limits** | A 28-byte binary report. The SMS form is 54 characters and fits one 160-character message. | [`SPEC.md`](protocol/SPEC.md), [`index.js`](protocol/js/index.js), [`__init__.py`](protocol/python/jeeptrack_protocol/__init__.py), [`Codec.kt`](protocol/kotlin/src/main/kotlin/jeeptrack/protocol/Codec.kt) |
| **Mobile security** | TLS with a pinned dev CA, a per-device token and ACL, an HMAC on every SMS checked in constant time, a CRC on every report, bcrypt-hashed tokens, and a timestamp window against replay. | [`mosquitto.conf`](infra/mosquitto/mosquitto.conf), [`jeeps.js`](server/src/jeeps.js), [`sms.js`](server/src/sms.js), [`SPEC.md`](protocol/SPEC.md), [`MqttLink.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/MqttLink.kt) |
| **Android platform behaviour** | A foreground service of type location with a persistent notification, plus runtime permissions for location, notifications and SMS. | [`TrackingService.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/TrackingService.kt), [`AndroidManifest.xml`](android/driver/app/src/main/AndroidManifest.xml) |
| **Real-time push to mobile browsers** | A WebSocket with automatic reconnect (backoff 1 s up to 30 s) and an offline banner. | [`live.js`](web/live.js), [`api.js`](server/src/api.js) |
| **Progressive Web App** | An installable app shell cached by a service worker. Live data always goes to the network. | [`sw.js`](web/sw.js), [`manifest.json`](web/manifest.json) |
| **Client-side location and privacy** | The "nearest stop" button uses the browser's geolocation, and the position stays in the browser. | [`app.js`](web/app.js), [`geo.js`](web/geo.js) |
| **Location-based computing** | Map-matching onto the route, a per-segment speed average, and an ETA per stop. Fixes with accuracy over 30 m, or off the route, are stored but not used for ETA. | [`eta.js`](server/src/eta.js), [`geo.js`](server/src/geo.js), [`eta.md`](docs/eta.md) |
| **Heterogeneous devices and graceful degradation** | One server serves the Android app, an iPhone with OwnTracks, an iPhone Shortcut as SMS gateway, a laptop browser and simulated jeeps. Stale and hide times differ by source (MQTT, HTTP, SMS). | [`owntracks.js`](server/src/owntracks.js), [`real-phone.md`](docs/real-phone.md), [`laptop.js`](web/laptop.js), [`replay.py`](simulator/replay.py), [`eta.js`](server/src/eta.js) |
| **Testing under dead zones** | A "Simulate dead zone" switch in the app and `--dead-zone` in the simulator make the outage repeatable without airplane mode. | [`MainActivity.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/MainActivity.kt), [`TrackerState.kt`](android/driver/app/src/main/kotlin/jeeptrack/driver/TrackerState.kt), [`replay.py`](simulator/replay.py) |
| **Evaluation against stated requirements** | R1 and R2 delay read from the database, and ETA error against simulator ground truth. | [`latency.py`](eval/latency.py), [`eta_accuracy.py`](eval/eta_accuracy.py), [`phone-a-iphone.md`](docs/phone-a-iphone.md) |

Not built, so not claimed: the `NetworkCallback` forced reconnect, the battery-exemption screen, encrypted settings storage, and the battery and handoff measurements.

---

## Results of the test

The numbers below come from the stage notes in [`docs/`](docs/) (`stage-0.md` to `stage-5.md`, `driver-app.md`). They are not re-run for this README.

### What was measured

| Area | Test | Result |
|------|------|--------|
| Infrastructure | `infra/smoke.sh`: broker and database up, TLS publish accepted, wrong password refused, `PostGIS_Version()` works | 3 of 3 pass |
| Wire protocol | Shared test vectors (11 reports, 5 bad reports, 3 SMS, 7 bad SMS) run in JS, Python and Kotlin | JS 33 pass, Python 33 pass, Kotlin 8 pass |
| Server ingest | 100 reports + 20 duplicates + 5 corrupted | exactly 100 rows stored, 20 duplicates dropped, 5 rejected |
| Broker ACL | One device publishes to another device's topic | refused, 0 rows |
| Server unit tests | Ingest, ETA, geometry, API | ingest 13 pass; geo 5, ETA 12, API 8 pass |
| Simulator | 10 jeeps, 5 min, every 10 s | 300 rows, 0 duplicates, 0 rejects |
| Dead zone (simulator) | 1 jeep, zone 500–1500 m, 5 min | 12 live + 18 `batch` rows, 30 rows over a span of 30: no gaps |
| **ETA accuracy** (target ≤ 2 min) | 30-min synthetic run, 10 jeeps, 3432 of 3958 predictions matched to ground truth | **MAE 0.88 min, p90 2.31 min: PASS** |
| Commuter PWA | Headless Chrome at 360 × 740 | 10 markers, all moved within 12 s; smallest text 16 px; Lighthouse `installable-manifest` score 1 |
| PWA reconnect | Server killed and restarted | banner shown during the outage and cleared on reconnect without a reload |
| Driver app (Android emulator, API 35) | Reports, then dead-zone switch on, then off | reports every 10 s as `mqtt`; while off, MQTT down, reports queued, one SMS sent; after, queue empty, 8 `batch` rows, 15 rows with 15 distinct `seq`; kill and restart continued `seq` without a repeat |

### Against the stated requirements

| ID | Target | Status |
|----|--------|--------|
| R1 | ≤ 5 s in ≥ 90% | **Not yet measured on a real phone.** [`eval/latency.py`](eval/latency.py) is written and tested ([`test_latency.py`](eval/test_latency.py)). The run steps are in [`docs/phone-a-iphone.md`](docs/phone-a-iphone.md). It measures phone to server over Wi-Fi, not over LTE. |
| R2 | SMS ≤ 30 s in ≥ 90%; 0 lost | **Not yet measured.** The simulator checks the server side, and the emulator sends the text, but no real SMS delay is recorded. |
| R3 | Reconnect ≤ 3 s; 0 duplicates | **Duplicates:** prevented by the primary key and checked in the tests above. **Reconnect time:** not measured. |
| R4 | 100% of bad reports rejected | Forged, bad-CRC, bad-HMAC and unknown-jeep cases are rejected in the unit tests. The end-to-end `eval/security_test.py` is not written. |
| ETA | MAE ≤ 2 min | **PASS**, 0.88 min on the simulator. Not yet checked on real trips. |
| Battery | ≤ 8% per hour | Not measured. |

### Known limits

- The driver app has not been run on a real phone against the TLS broker. Only the emulator run above exists.
- The route in [`data/`](data/) is built from OpenStreetMap and every stop is `verified=false` ([`docs/open-questions.md`](docs/open-questions.md)). The route runs Lyceum to the Grand Terminal.
- The report's `ts` is the time the app builds the report, not the GPS fix time, so delay measured from `ts` understates the true delay by up to the fix age.
- The broker's MQTT port is not tunnelled, so the phone must be on the same network as the laptop for the demo.
- Not built: server hardening (Helmet, CORS limits, rate limit on `/api/sms-ingest`, `revoke-jeep.js`).

---

## Run it

| Guide | Covers |
|-------|--------|
| [`docs/run.md`](docs/run.md) | Setup, environment variables, simulator, tests, troubleshooting |
| [`docs/driver-app.md`](docs/driver-app.md) | Build and install the Android driver app |
| [`docs/phone-a-iphone.md`](docs/phone-a-iphone.md) | Phone A with an iPhone as SMS gateway, and the R1 and R2 runs |
| [`docs/sms-fallback.md`](docs/sms-fallback.md) | SMS fallback and gateway phone |
| [`docs/real-phone.md`](docs/real-phone.md) | An iPhone or a laptop as a jeepney |
| [`docs/project-flow.md`](docs/project-flow.md) | How the system flows, and the mobile computing ideas behind it |
| [`protocol/SPEC.md`](protocol/SPEC.md) | The 28-byte report, MQTT topics, the SMS format, error codes |
| [`docs/eta.md`](docs/eta.md) | The ETA algorithm |

Never commit secrets. Use `.env` (gitignored) and keep placeholder values in `.env.example`.

## Repository layout

```
jeeptrack/
  docs/                guides and stage notes
  protocol/            SPEC.md, test-vectors.json, js/, python/, kotlin/
  infra/               docker-compose.yml, mosquitto/, db/ (migrations)
  data/                route.geojson, stops.csv
  server/              ingest, ETA engine, REST + WebSocket API
  simulator/           virtual fleet and SMS sender
  web/                 commuter PWA and kiosk
  android/driver/      Android driver app
  eval/                latency and ETA accuracy scripts
```
