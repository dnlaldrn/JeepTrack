# JeepTrack: how it flows, and the mobile computing ideas behind it

Everything below is read from the code as of 2026-12-02 (branch `driver-app`). Where something is planned but not built, or built but never run on a real phone, it says so.

## 1. What the system does

Commuters on the Lyceum/Alangilan → Batangas City Grand Terminal route cannot tell when the next jeepney arrives. JeepTrack puts a phone in each jeepney. The phone reports its position, a server turns positions into per-stop arrival times (ETAs), and commuters see them on a map in their browser.

The hard part is that the sender is a **moving mobile device on an unreliable network**. Most of the design answers one question: what happens to a position report when the phone is in a dead zone, changes network, or the app is killed?

## 2. The pieces

```
Driver phone (Android app, jeep 202)
   |  GPS fix every 10 s
   |  -> SQLite outbox (always written first)
   |  -> MQTT over TLS 1.3, QoS 1 ------------------> Mosquitto broker (port 8883)
   |                                                        | subscribe
   |  (no MQTT for 20 s)                                    v
   |  -> SMS "JT1:..." once a minute          Node.js server: decode, check, INSERT ... ON CONFLICT DO NOTHING
   v                                                        |  -> PostgreSQL + PostGIS (positions)
Gateway phone (forwarder app)  --HTTPS POST-->  /api/sms-ingest   |  -> ETA engine (in memory)
                                                                  v
                                                    WebSocket /ws  ->  Commuter PWA (map) and Kiosk
Simulator (Python)   -> same MQTT topics, same wire format (10 virtual jeeps)
iPhone OwnTracks     -> HTTP POST /api/owntracks (jeep 201)
Laptop browser       -> laptop.html, browser Geolocation -> same endpoint
```

| Piece | Where | Job |
|---|---|---|
| Driver app | `android/driver/` | Read GPS, build reports, store, publish, fall back to SMS |
| Wire protocol | `protocol/` (JS, Python, Kotlin) | One 28-byte binary report plus the SMS text form, tested against shared vectors |
| Broker | `infra/mosquitto/` | TLS 1.3 only on 8883, no anonymous users, password file, per-device ACL |
| Server | `server/src/` | Ingest, de-duplicate, ETA engine, REST, WebSocket, SMS and OwnTracks endpoints |
| Database | `infra/db/` | `positions` with primary key `(jeep_id, seq)` |
| Web | `web/` | PWA map, service worker, kiosk board |
| Simulator | `simulator/` | Fleet of fake jeeps, dead-zone and SMS tests |

## 3. The flow, step by step

### 3.1 Normal path (data available)

1. **Fix.** `TrackingService` asks Android's `LocationManager` for GPS and network-provider updates every 10 s and keeps the newest `Location`.
2. **Tick.** A `Handler` runs once a second. Every 10th tick it calls `reportOnce`. If the newest fix is older than 2 minutes, it reports nothing rather than a stale position.
3. **Sequence number.** `SeqStore.next` gives the report a number that never repeats. It is saved with `commit()` before use, so a kill right after cannot reuse it. The first value is the current Unix time, so a reinstalled app still starts above anything the server holds.
4. **Encode.** `buildReport` converts to wire units (degrees × 1e7, cm/s, degrees × 100, decimeters). `Codec.encode` writes 28 bytes big-endian and a CRC-16 over bytes 0–25.
5. **Store first.** `outbox.add` writes the report into SQLite (`sent = 0`). Publishing is second. A crash between the two loses nothing.
6. **Publish.** If MQTT is connected, `publishPos` sends it to `jeeptrack/v1/jeep/202/pos` at QoS 1. When the broker returns the acknowledgement, `outbox.markSent(seq)` runs.
7. **Ingest.** The server subscribes to `+/pos` and `+/batch`. `handleMessage` checks the topic, decodes, checks the CRC, checks that the jeep id inside the payload equals the one in the topic, and inserts with `ON CONFLICT DO NOTHING`. The acknowledgement back to the broker is held until that insert finishes (`attachHandlers`), so "sent" on the phone means "stored on the server". A transient database failure retries forever with capped backoff instead of dropping the report.
8. **Emit.** Each genuinely new row is emitted as a `position` event, marked `eta_eligible` only if its accuracy is 30 m or better.
9. **ETA engine.** It projects the point onto the route, updates per-segment speed, and the API pushes a `pos` message to every WebSocket client and a fresh `eta` message for each client's selected stop. Every push carries `server_sent_at`.
10. **Commuter.** `app.js` moves the marker and re-renders the arrival list without a page reload.

### 3.2 Dead zone

1. The phone loses data. Reports keep being built and stored (`sent = 0`); the publish is skipped.
2. `FallbackPolicy.onTick` sees MQTT down. After 20 s it returns `SEND`. It then allows one SMS per 60 s, never the same fix twice, never a fix older than 10 minutes, at most 200 per UTC day.
3. `sendSms` builds `JT1:<base64url report>:<base64url hmac8>` (54 characters, so one SMS) with `SmsManager` and sends it to the gateway phone's number.
4. The gateway phone has the **SMS Received Webhook** app. A rule POSTs `{"text": ...}` over HTTPS to `/api/sms-ingest?key=<SMS_INGEST_KEY>` through an ngrok tunnel.
5. The server checks the key (constant time), loads the active jeeps' SMS keys, and decodes in this order: prefix, format, report decode, known jeep, HMAC. It then rejects any `ts` older than 15 minutes or more than 2 minutes ahead. A good text is inserted with `source = 'sms'` and flows into the same event path.
6. Permanent rejections answer HTTP 200 `{ok:false, reason}` so the forwarder does not retry a forged or stale text. Only a database failure answers 500, which the forwarder does retry.
7. The map shows the jeep as `202 · via SMS`. SMS jeeps stay live for 150 s, so a once-a-minute text does not turn the marker gray between messages.

### 3.3 Recovery

1. MQTT reconnects. `connectComplete` fires `onConnected` on the Paho thread.
2. `outbox.batches()` takes every unsent row, oldest first, sets flag bit0 (from offline buffer), and packs up to 200 reports per message.
3. `publishBatch` sends them to `.../batch`. Each batch is marked sent only after its acknowledgement.
4. The server inserts them. Rows already delivered by SMS or by a live publish hit the primary key and are silently ignored. Result: a full track, no duplicates, no gaps.
5. Late points feed history only. `EtaEngine.update` returns `null` for any point whose `ts` is not newer than the jeep's latest, so backfill cannot drag the live marker backwards.

### 3.4 Other inputs

- **iPhone (OwnTracks, HTTP mode)** posts JSON to `/api/owntracks` with HTTP Basic auth. It becomes jeep 201 with `source = 'http'`; Unix seconds act as `seq`, so OwnTracks retries are de-duplicated.
- **`laptop.html`** uses the browser Geolocation API and sends to the same endpoint.
- **Simulator** (`replay.py`) speaks the same MQTT topics and binary format, sets flag bit1 (simulated), models dwell at stops, GPS noise (σ = 5 m), dead zones and SMS, and writes ground truth for ETA evaluation.

## 4. Mobile computing concepts used

### 4.1 Location sensing (GPS plus network positioning)
`TrackingService` registers for both `GPS_PROVIDER` and `NETWORK_PROVIDER`. GPS is accurate but slow to get a fix indoors; the network provider (Wi-Fi/cell) is coarse but quick. The app uses whichever updated last and records the reported `accuracy`, converted to decimeters, in every report. Downstream, accuracy is a first-class filter: anything worse than 30 m is stored but never used for ETA, and anything more than 40 m from the route is shown as "off route" with no ETA. The app also refuses to report a fix older than 2 minutes.

### 4.2 Mobile data and a lightweight messaging protocol (MQTT over TLS)
MQTT is a publish/subscribe protocol with tiny headers, built for constrained devices and flaky links. The phone is a publisher only; the server is a subscriber. Keepalive is 60 s so a dead link is noticed. Transport is TLS 1.3. QoS 1 means the broker acknowledges every publish, which gives "at least once" delivery. At-least-once can deliver twice, which is why every report carries `(jeep_id, seq)` and the database refuses duplicates.

### 4.3 Session continuity across IP changes (the Mobile IP idea)
A phone moving between cell towers or between LTE and Wi-Fi gets a new IP address, which would normally break a connection. The project borrows the **Mobile IP "home address"** idea: the identity is the MQTT **client id** (`jeep-202`), not the IP. With `cleanStart = false` and a 3600 s session expiry, the broker keeps the session across reconnects. Paho's automatic reconnect retries with delay 1 s growing to 30 s. A separate 5 s retry covers a failed *first* connect, which Paho does not retry on its own. The server's own MQTT client uses the same persistent-session settings.
*Honest limit:* the plan called for a `ConnectivityManager.NetworkCallback` to force an instant reconnect on a network change. That was not built, so reconnect after a handoff waits for Paho/keepalive. The "reconnect ≤ 3 s" target (R3) is not measured.

### 4.4 Disconnected operation: store-and-forward
This is the central mobile-computing idea in the app. The SQLite **outbox** is the source of truth on the phone: write first, publish second, mark sent only on acknowledgement. Because rows survive an app or phone restart, a long outage loses nothing. On reconnect the backlog goes up in batches of ≤ 200. Batching matters on a mobile link: one message and one acknowledgement instead of hundreds, which saves radio time and battery. Sent rows are kept; pruning is not implemented.

### 4.5 Idempotent delivery and sequence numbers
Three delivery paths (live MQTT, batch, SMS) can carry the same fix. The primary key `(jeep_id, seq)` makes the server idempotent, so "send everything again" is always safe. The persistent, never-reset sequence number is what makes that possible. This is how R3 ("0 duplicate points") is met by construction rather than by careful timing.

### 4.6 A second, out-of-band channel: GSM SMS
SMS travels over the cellular **signalling** channel, not the IP data plane, so it often works where data does not. The app switches channels based on context: MQTT connected → no SMS; down for 20 s → SMS at a controlled rate. Constraints shaped the design:
- **Size:** one SMS is 160 characters, so the 28-byte report is base64url-encoded to 38 characters plus a prefix and an 11-character tag, 54 in total.
- **Cost:** prepaid load is limited, so the policy caps at one SMS per minute and 200 per day, and never repeats a fix.
- **Relay:** the phone cannot POST over the internet in a dead zone, so a **gateway phone** with data receives the SMS and forwards it by HTTPS.

### 4.7 Compact binary protocol
The wire format is a 28-byte fixed layout using fixed-point integers (degrees × 1e7 is about 1 cm resolution) instead of JSON or floating point. That keeps radio payloads small, fits SMS, and is cheap to parse. A CRC-16/CCITT-FALSE catches corruption. The same format is implemented in Kotlin, JavaScript and Python and each passes the same `test-vectors.json`, so a phone, a server and a simulator always agree. The same bytes are used on MQTT and, wrapped, in SMS.

### 4.8 Android platform behaviour
- **Foreground service** (`foregroundServiceType="location"`) with a persistent notification, so the OS does not kill tracking when the app is in the background.
- **Runtime permissions:** fine/coarse location, `SEND_SMS`, and `POST_NOTIFICATIONS` on API 33+.
- **API-level differences:** `SmsManager` is a system service only from Android 12, so the code falls back to `SmsManager.getDefault()` on Android 10–11.
- **Process death:** `START_STICKY`, state in `SharedPreferences` and SQLite, not in memory.
- **Not done:** the battery-optimization exemption screen and the screen-off battery test. Doze and OEM battery savers are the main known risk for a real ride.

### 4.9 Mobile security
- **Transport:** TLS 1.3 with a development CA bundled in the app; `MqttLink.trustOnly` trusts only that CA, a simple form of certificate pinning.
- **Identity and authorization:** username = client id, password = a per-device token; the broker ACL lets each device publish only to its own topics. Server-side, a mismatch between topic jeep id and payload jeep id is rejected.
- **Message authenticity over an untrusted relay:** an SMS passes through a gateway and the public network, so it carries `HMAC-SHA256(device_sms_key, report)` truncated to 8 bytes, compared in constant time. A freshness window (15 min back, 2 min ahead) limits replay.
- **Known gaps, stated plainly:** the webhook secret is in the URL query; `usesCleartextTraffic` is enabled in the manifest for emulator tests; settings are in plain `SharedPreferences` (not encrypted); no rate limit yet on `/api/sms-ingest`; `security_test.py` and token revocation (Stage 9) are not written.

### 4.10 Real-time push to mobile browsers (WebSocket)
Commuters also move between LTE and Wi-Fi, so the client assumes the connection will drop. `live.js` reconnects with exponential backoff (1 s → 30 s), shows a visible "reconnecting" banner, and re-sends its stop subscription on every reconnect. The server pushes on every update and also on a 10 s tick, so a jeep's "stale" state changes even with no new points.

### 4.11 Progressive Web App
`manifest.json` makes the page installable (standalone display, icons, theme color). `sw.js` caches the app shell with cache-first plus background refresh, so the page opens on weak signal. It deliberately never caches `/api`, `/ws`, or map tiles, because stale arrival data is worse than none.

### 4.12 Client-side location services and privacy
The "Nearest stop" button uses `navigator.geolocation` with high accuracy and a 10 s timeout, and degrades to tapping a stop if permission is denied. The coordinates stay in the browser and are never sent to the server; no commuter data is collected.

### 4.13 Location-based computing: map matching and ETA
The server turns noisy points into meaning (`server/src/eta.js`, `docs/eta.md`):
1. Drop low-accuracy points for ETA; project the rest onto the route to get distance along it (`route_m`); ignore points more than 40 m away.
2. Between consecutive stops, keep an exponentially weighted moving average of speed (α = 0.3) pooled from all jeeps over 30 minutes, with a 15 km/h default.
3. ETA to stop *k* = remaining distance in each segment ÷ that segment's speed, plus 20 s dwell per intermediate stop.
4. Stationary points do not update speeds (otherwise dwell is counted twice). A backward jump over 500 m means a new trip.
5. Staleness is source-aware because mobile reporting rates differ: 60 s for MQTT, 150 s for SMS, 30 min for HTTP phones.

Measured on the simulator: ETA mean absolute error about 0.88 min against a 2 min target. Not measured with real rides.

### 4.14 Networking realities of a mobile demo
The MQTT port is not tunnelled, so the driver phone and the laptop must share a network (same Wi-Fi, or a hotspot). The broker certificate carries the laptop's IP as a subject alternative name, so it is re-issued whenever that IP changes (`infra/reissue-server-cert.sh`). The HTTPS side (gateway phone, iPhone) goes through an **ngrok** tunnel, which gets past NAT and carrier networks but changes URL on every restart. The SMS leg is independent of all of this because it uses Phone A's cellular network.

### 4.15 Heterogeneous devices and graceful degradation
Android (native MQTT + SMS), iOS (OwnTracks over HTTP), a laptop browser (Geolocation), and a simulator all feed one pipeline. The `source` column (`mqtt`, `batch`, `sms`, `http`) records which path each point took, and the UI and staleness windows adapt to it. If a phone or network is missing, the simulator and `--sms direct` are the fallbacks.

### 4.16 Evaluation against stated requirements
| ID | Target | Evidence in the repo |
|---|---|---|
| R1 | Update ≤ 5 s in ≥ 90% | `eval/latency.py` (new, untracked) computes `received_at − ts` for MQTT rows from the database. LAN, not LTE. |
| R2 | SMS ≤ 30 s in ≥ 90%; 0 lost | Same script on `sms` rows; the server logs `delay_s`. Real-SMS delay not yet verified. |
| R3 | Reconnect ≤ 3 s, 0 duplicates | Duplicates prevented by primary key; reconnect time not measured. |
| R4 | Bad HMAC/token/plaintext rejected | Rejection logic exists in server and broker; `security_test.py` not written. |
| ETA | MAE ≤ 2 min | 0.88 min on simulator. |
| Battery | ≤ 8%/h | Not measured. |

## 5. Why the design holds together

- **Write-ahead outbox + idempotent server** means the phone can retry any way it likes and the result is exactly one row per fix.
- **Three channels, one format, one key** (MQTT live, MQTT batch, SMS) means the fallback adds a transport, not a new data model.
- **Acknowledge after store** pushes durability to the server's database, so a crash on either side loses nothing.
- **Accuracy and staleness are explicit** because mobile positions are never exact and never continuous.

## 6. Status, honestly

Built and unit-tested: protocol (3 languages), server, ETA, PWA/kiosk, simulator, driver app. Run on an emulator: MQTT, outbox, batch recovery, dead-zone switch. **Not run on a real phone:** TLS to the broker, real SMS to the gateway and its delay, background behaviour with the screen off, the paste-settings button. Not built: `NetworkCallback` handoff, battery exemption, encrypted settings, Stage 9 hardening, most of Stage 10.

One detail to know when reading the code: the report's `ts` is the moment the app builds the report (`TrackingService.reportOnce` uses the current time), not the GPS fix time. The fix can be older than that (up to 2 minutes is accepted), so delay measured from `ts` understates the true delay from the GPS fix and the 10 s reporting wait is not counted.

Note: the route in `data/` runs Lyceum → Grand Terminal; the README title says Alangilan. The stops are all `verified=false`.
