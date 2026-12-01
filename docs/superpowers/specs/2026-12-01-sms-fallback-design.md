# GSM SMS fallback with two Android phones — Design

Date: 2026-12-01. Status: **draft, awaiting approval.** Size: a project (about one day: server route, simulator mode, web label, phone setup, docs).

> **Note (2026-12-01, later):** "Phone A" and "Phone B" in this document are the roles of the simulator-only path (A = gateway, B = cloud sender). With the real driver app the roles differ: the driver phone texts, and a second Android is the gateway. See `docs/driver-app.md` and `docs/sms-fallback.md`, which now name the phones by role.

## Intent
In a data dead zone a jeepney should still show up on the commuter map, roughly where it is, because its position travels by SMS (README Stage 8, requirement R2). The demo should show the real thing: a real SMS sent by one Android phone and received by another.

## What the user has told us
- Two Android phones, no more. **Phone A** (yours) is the gateway. **Phone B** (in another city) is the sender.
- The sender is simulated: no driver Android app (Stages 6–7) will be written for this.
- The real iPhone/OwnTracks path stays as it is.

## Goals
- A simulated jeep entering a dead zone sends one `JT1:` SMS per minute. The server stores it with `source='sms'`, and the map keeps the marker live with a visible "via SMS" label.
- The SMS hop is real: simulator → Phone B (sends SMS) → Phone A (receives SMS) → HTTPS webhook → server.
- A repeatable fallback with no phones: the simulator posts the same text straight to the server.
- Forged, replayed or unknown-jeep SMS are rejected and logged, and store nothing.

## Non-goals
- Android driver app, Room outbox, 20 s MQTT-loss trigger, daily SMS cap (Stages 6–8, driver side).
- Using Phone B's real GPS. The simulator generates the position.
- Rate limiting, Helmet, CORS (Stage 9). Only the 30/min SMS limit from Stage 9 is deferred; see "Left open".
- A paid or hosted SMS gateway (TextBee, Twilio).

## Anti-goals
- Real position data or secrets going through a third-party service. Only simulated positions go through the SMS cloud, and the per-jeep SMS key never leaves the laptop.

## Constraints
- The server runs on the laptop. Phone A reaches it only through a public HTTPS tunnel (ngrok is installed, see `docs/real-phone.md`). The URL changes on every restart.
- Phone B and Phone A each need a SIM that can send/receive texts, and Phone B needs mobile data while the demo runs.
- The SMS text format is fixed by `protocol/SPEC.md` (54 chars, `JT1:` + report + hmac8). The codecs already exist in JS and Python.
- The server rejects an SMS whose `ts` is older than 15 min or more than 2 min in the future (spec).

## Approaches considered
**Receiving side (Phone A)**
1. **Write our own gateway app (`android/gateway/`, Kotlin).** Matches the README, but it is a new app: permissions, retry queue, build. Rejected, too much for the time.
2. **Hosted gateway (TextBee).** Account, free-tier caps (reported about 50 messages a day, unverified), and every message goes through their service. Rejected.
3. **Open-source forwarder app on Phone A. Chosen:** `android_income_sms_gateway_webhook` (MIT, F-Droid or APK). It POSTs each incoming SMS to a URL as JSON that we template, retries up to 10 times, and needs no account.

**Sending side (Phone B)**
1. **A person types each text by hand.** Works, but not repeatable and a 15-minute window makes it clumsy.
2. **Write a minimal driver sender app.** Too much, and the spare phone is in another city.
3. **SMS Gateway for Android (capcom6), cloud mode, on Phone B. Chosen:** the simulator calls its public cloud API and Phone B sends the real SMS. Risk: it depends on `api.sms-gate.app`.
4. **Skip real SMS: the simulator posts the text straight to the server.** Kept as a flag, the backup and the way to test without phones.

## Design

### Data flow
```
replay.py (dead zone)
  --sms phone  -> POST api.sms-gate.app (Basic auth) -> Phone B sends SMS -> carrier -> Phone A
                    Phone A app -> POST https://<tunnel>/api/sms-ingest?key=<secret> {from,text,sentStamp}
  --sms direct -> POST https://<server>/api/sms-ingest?key=<secret>   (same body, no phones)
server: decode + CRC + HMAC + time window -> insertPositions(source='sms') -> emit 'position' -> map
```
Later the batch upload brings the full track. Rows already stored from SMS are ignored by the `(jeep_id, seq)` primary key.

### Server
- **`server/src/sms.js`** (new, same shape as `owntracks.js`): `smsIngestHandler({ key, loadKeys, insert, emit, now })`.
  - Checks `?key=` against `SMS_INGEST_KEY` with `timingSafeEqual`. Wrong key → 401.
  - Body `{from, text, sentStamp}`. `text` must be a string of at most 200 chars, else 400.
  - Reads active jeeps' keys with one query (`SELECT id, sms_key FROM jeepneys WHERE active`), then runs `smsDecode(text, id => keys.get(id))` from `protocol/js`.
  - Rejects `ts` older than 15 min or more than 2 min ahead.
  - `toRow(report, 'sms')` (already exported from `ingest.js`), then `insert`, then `emit({...row, eta_eligible: accuracy_m <= 30})`.
  - **My call:** permanent rejections (bad HMAC, bad CRC, unknown jeep, bad prefix, out of window) answer **200** `{ok:false, reason}` and are logged. The forwarder app retries on any non-2xx up to 10 times, and retrying a forged message is pointless. Transient DB errors answer 500 so the app retries.
- **`server/src/index.js`:** mount `POST /api/sms-ingest` with `express.json({limit:'10kb'})` only when `SMS_INGEST_KEY` is set; otherwise log `sms_ingest_disabled`, like OwnTracks.
- **`.env.example`:** add `SMS_INGEST_KEY=change-me`.
- **No migration:** `001_init.sql` already allows `source='sms'`.

### ETA engine and web
- **`server/src/eta.js`:** SMS points arrive once a minute, so the 60 s stale window would flicker. Add `smsStaleMs` (**my call: 150 s**) and `smsHideMs` (**my call: 10 min**), chosen by `row.source === 'sms'` in the same place as the `http` windows. Add `source` to the view. On-route SMS points feed position and ETAs like any point; off-route ones are shown with no ETA (existing behaviour). A late SMS older than the live state is ignored by the existing `ts <= lastTs` guard.
- **`web/app.js`:** add a "via SMS" label next to "off route" (color is not the only cue).

### Simulator
- **`seed_fleet.py` / `fleet.py`:** `.fleet.json` currently keeps only the token, but `add-jeep.js --json` already returns `sms_key` (hex). Store it too, and update `merge_seed`. Existing `.fleet.json` has no keys, so the seed must be re-run (it re-keys the jeeps; then re-run the broker bootstrap per `docs/run.md`).
- **`replay.py`:** new `--sms {off,direct,phone}` (default `off`) and `--sms-interval 60`. Inside a dead zone, once per interval, turn that tick's report into `sms_encode(decode(payload), key)` and send it. Sending runs in a daemon thread with a 5 s timeout so the 1 s loop does not stall. Uses `urllib`, no new dependency.
  - `direct`: POST to `--sms-url/api/sms-ingest?key=…`.
  - `phone`: POST `https://api.sms-gate.app/3rdparty/v1/messages` with HTTP Basic auth and `{"textMessage":{"text":…},"phoneNumbers":[gateway number]}`.
  - Secrets come from `.env` (`SMS_INGEST_KEY`, `SMS_GATEWAY_USER`, `SMS_GATEWAY_PASS`, `SMS_GATEWAY_NUMBER`), never from the command line or git.

### Tests
- `server/test/sms.test.js`, mirroring `owntracks.test.js`: valid SMS stored and emitted with `source:'sms'`; wrong key 401; bad prefix, bad CRC, bad HMAC, unknown jeep, old `ts`, future `ts` each rejected and nothing stored; duplicate stored once; DB down → 500.
- `server/test/eta.test.js`: SMS jeep is not stale at 100 s and is stale after 150 s; an SMS point does not make later MQTT points use the long window.
- Simulator: a small test that the generated `JT1:` text decodes with the jeep's key.

## Phone requirements and setup

**Phone A: gateway (you)**
- Android, a SIM that can receive texts (note its number), mobile data (venue Wi-Fi may block the tunnel), power.
- Install `tech.bogomolov.incomingsmsgateway` from F-Droid, or the APK from the GitHub releases page (allow unknown apps; Play Protect may warn).
- Grant SMS permission (and notifications on Android 13+); set battery to Unrestricted.
- Add a rule: sender `*`, POST, JSON, URL `https://<ngrok host>/api/sms-ingest?key=<SMS_INGEST_KEY>`, body `{"from":"%from%","text":"%text%","sentStamp":%sentStamp%}`, default retries.
- Test first against a throwaway webhook.site URL using a harmless text like `hello`. Edit the URL whenever ngrok restarts.

**Phone B: sender (other city)**
- Android 5.0+, a SIM with texting load able to text Phone A's number, mobile data, power, Google Play Services (for push).
- Install SMS Gateway for Android from the GitHub releases APK (allow unknown apps); grant SEND_SMS.
- Turn on **Cloud Server**, tap **Start Service**, use **Sign Up**. The app shows a username and password: put them in `.env` as `SMS_GATEWAY_USER` / `SMS_GATEWAY_PASS`. Set battery to Unrestricted. Check the app's send-rate-limit setting is not stricter than one SMS a minute.
- Test with `curl` (a single text to Phone A's number) before any simulator run.

## Calls I made (not yours)
Your answers to the earlier questions on purpose and deadline, SMS point treatment, late SMS, URL token, dead-zone behaviour and Phone B availability were not given, so I used my recommendations:
- Shown on the map with a label, ETAs only if on the route.
- Late or forged SMS rejected (200 + log), not stored.
- Endpoint secret in the URL query, over HTTPS.
- The simulator sends an SMS once a minute during the dead zone.
- Stale 150 s and hide 10 min for SMS jeeps.
- Deadline: planned to work end to end at the demo; direct mode is the backup if Phone B is not ready.

## Risks
- **Endpoint path:** the capcom6 docs disagree (`/messages` vs `/message`). Check the Swagger at `https://api.sms-gate.app/` if the first call fails. Not tested.
- **Third-party cloud:** `api.sms-gate.app` sees the message text and the gateway number. Only simulated positions pass through it. The pricing page says it is free but warns of possible future tiers.
- **SMS delay:** the 30 s target depends on the carriers and is unmeasured. Log send and store times to measure it.
- **ngrok URL changes**, venue Wi-Fi may block the tunnel, and the forwarder's HTTPS behaviour is only inferred from its README examples.
- Re-seeding the fleet re-keys the simulator jeeps.

## Left open (builder's call, or yours)
- The 30/min rate limit on `/api/sms-ingest` is deferred to Stage 9.
- Whether to also keep a manual "type the SMS by hand" helper. Not planned.
- Exact app menu names on the phones: I read only READMEs, not the apps.
