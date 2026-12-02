# Running JeepTrack

Everything needed to set up and run the project, in one place. Component details are in the other docs (see the end).

## What you can run

| Mode | What it shows | Needs | Section |
|------|---------------|-------|---------|
| **Simulator** | 10 virtual jeepneys on the map and kiosk, ETAs, dead zones | Docker, Node, Python | 3 |
| **Real iPhone (OwnTracks)** | One real phone as jeep 201 over HTTP | the above + ngrok + an iPhone | 4 |
| **Real Android driver app + SMS fallback** | Jeep 202: MQTT, offline buffer, SMS when MQTT is down | the above + Android SDK, an Android phone with a SIM, a second phone to receive the texts (an iPhone Shortcut or an Android forwarder app), ngrok | 5 |
| **Latency measurement (R1, R2)** | How long reports and fallback texts take to reach the server, read from the database | the driver app setup above, Docker, Python | 5.7 |
| **Simulator SMS fallback** | A simulated jeep texts its position in a dead zone | the simulator + the gateway phone (optional) | 6 |

Commands are for **Git Bash on Windows** (that is what the repo is developed on). On macOS/Linux replace `.venv/Scripts/` with `.venv/bin/`.
**Windows PowerShell 5.1** has no `&&`, `( … )` subshells or `touch`, and it mangles quotes passed to `curl.exe`. Use Git Bash for setup and tests. Where a section says PowerShell, use it.

## 1. Prerequisites

| Needed for | Tool |
|------------|------|
| everything | Docker Desktop (running), Node.js 20+, Python 3.11+, Git Bash (provides `bash` and `openssl`) |
| real phone demos | ngrok (`ngrok http 8080` makes the laptop reachable from the internet), an account for it if it asks |
| Android driver app | Android SDK (platform 35 or 36, build-tools, platform-tools), **JDK 17+** (JDK 25 works), internet for the first Gradle build |
| Kotlin protocol tests | JDK 21 |
| iPhone demos | OwnTracks from the App Store (jeep 201), or the Shortcuts app (SMS gateway, section 5.4) |

You also need, for the full demo: an Android phone with a SIM that has texting load (the driver phone), a second phone with a SIM to receive the texts (an iPhone with Shortcuts, or an Android with the forwarder app), the laptop, and a network the driver phone and the laptop share (section 5.3).

## 2. First-time setup

Run from the repo root.

```bash
# 1. Config. Never overwrite an existing .env. Then edit it: see section 2.1.
[ -f .env ] || cp .env.example .env

# 2. Dev TLS certs for the broker (written to infra/certs/, gitignored).
#    Re-running makes a NEW CA, so phones and the Android app that trusted the old one stop connecting.
[ -f infra/certs/ca.crt ] || bash infra/gen-certs.sh

# 3. Start Mosquitto + PostGIS
touch infra/mosquitto/passwd infra/mosquitto/acl
docker compose -f infra/docker-compose.yml --env-file .env up -d --wait

# 4. Server deps, broker user, DB schema, route + stops
cd server
npm install
node --env-file=../.env scripts/bootstrap-broker.js
npm run migrate
node --env-file=../.env scripts/load-route.js
cd ..

# 5. Python env for the simulator and eval scripts
python -m venv .venv
.venv/Scripts/pip install -r simulator/requirements.txt -e protocol/python

# 6. Register simulator jeeps 101-110 (writes simulator/.fleet.json with each jeep's token, sms_key and seq)
.venv/Scripts/python simulator/seed_fleet.py
```

Optional check: `bash infra/smoke.sh` should print `3 passed, 0 failed`.

### 2.1 `.env` reference

`.env` is gitignored. `.env.example` holds placeholders only: **never put real values in `.env.example`**.

| Variable | Meaning |
|----------|---------|
| `LAN_IP` | the laptop's IPv4 on the network the phones use. Used when issuing the broker certificate |
| `MQTT_TLS_URL`, `MQTT_CA` | where the server reaches the broker (`mqtts://localhost:8883`) and the CA file |
| `MQTT_TEST_URL` | plain local broker listener (`mqtt://127.0.0.1:1883`), local tests only |
| `MQTT_SERVER_USER`, `MQTT_SERVER_PASS` | the server's own broker login. Replace `change-me` |
| `POSTGRES_PASSWORD`, `DATABASE_URL` | must match each other. Replace `change-me` in both |
| `HTTP_PORT` | server port, default 8080 |
| `MQTT_CLIENT_ID` | optional. Set a different one to run a second server beside the first without disconnecting it |
| `OWNTRACKS_PASSWORD` | password for the iPhone/OwnTracks endpoint. Without it `/api/owntracks` is off |
| `SMS_INGEST_KEY` | secret in the SMS webhook URL. Without it `/api/sms-ingest` is off (404). Make it random, e.g. `openssl rand -hex 16` |
| `SMS_GATEWAY_USER`, `SMS_GATEWAY_PASS`, `SMS_GATEWAY_NUMBER` | only for the simulator's `--sms phone` mode (section 6) |

## 3. Run the simulator demo

Terminal 1, the server (ingest + ETA engine + API + static web app). **Restart it after any code change; it is not hot-reloaded.**

```bash
cd server
npm start
```

Terminal 2, the simulated fleet:

```bash
.venv/Scripts/python simulator/replay.py --jeeps 10 --interval 10 --minutes 30
```

Open:

| Page | URL |
|------|-----|
| Commuter app | http://localhost:8080/ |
| Terminal kiosk | http://localhost:8080/kiosk.html |
| Health | http://localhost:8080/healthz |
| API | `/api/stops`, `/api/route`, `/api/jeeps`, `/api/etas?stop_id=15` |

Jeep markers should start moving within about 10 s. The first visit needs internet (Leaflet and the map tiles).

Useful simulator options:

```bash
--dead-zone 500:1500                      # stop publishing between 500 m and 1500 m, send a batch on exit
--sms direct                              # with --dead-zone: also send the SMS fallback (section 6)
--mode trace --trace my.csv --speedup 10  # replay a recorded CSV (ts,lat,lon,speed,heading,accuracy)
--jeep-id 104                             # trace mode: which fleet jeep to replay as
```

## 4. Real iPhone with OwnTracks (jeep 201)

One-time: register jeep 201 and set `OWNTRACKS_PASSWORD` in `.env`.

```bash
cd server && node --env-file=../.env scripts/add-jeep.js --id 201 --plate REAL-PHONE && cd ..
```

Then on demo day: restart the server, run `ngrok http 8080`, and configure OwnTracks (Mode HTTP, URL `https://<ngrok host>/api/owntracks`, password from `.env`, location "Always", Move mode). The full steps, the checks and the plan B are in `docs/real-phone.md`. Jeep 201 may be off the route; it then shows as "off route" without ETAs.

## 5. Real Android driver app (jeep 202) with the SMS fallback

The app reports GPS over MQTT every 10 s, keeps every fix in a local outbox, uploads missed ones in a batch after an outage, and texts its newest fix once a minute while MQTT is down. Full detail: `docs/driver-app.md` and `docs/sms-fallback.md`.

### 5.1 Build and install the app

PowerShell, from the repo root. The first build downloads Gradle dependencies, so it needs internet. `infra/certs/ca.crt` must already exist (step 2 above): the app bundles it as the broker's trusted CA. If you ever regenerate the CA with `gen-certs.sh`, rebuild the app.

```powershell
cd android\driver
$env:JAVA_HOME = "C:\Program Files\Java\jdk-25"      # any JDK 17+
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```

`adb install` needs USB debugging on the phone. Without it, copy `android\driver\app\build\outputs\apk\debug\app-debug.apk` to the phone and open it (allow "install unknown apps"). `android/driver/local.properties` holds the SDK path (`sdk.dir=C:/Users/<you>/AppData/Local/Android/Sdk`, forward slashes) and is gitignored.

### 5.2 Register the device and make the settings line

This **re-keys jeep 202** (a new token and SMS key each run) and prints them once:

```bash
cd server
node --env-file=../.env scripts/add-jeep.js --id 202 --plate DRIVER-APP --json
```

Build one JSON line and send it to the phone. Put the **receiving phone's** number in `gateway` (the iPhone, or the Android that forwards the texts), not Phone A's own number, or the app will text itself. Edit the line on the laptop, not on the phone, and send it as one unbroken line through a note-to-self app (Telegram, WhatsApp or Google Keep). SMS and email wrap or trim long text.

```json
{"uri":"ssl://<LAPTOP_IP>:8883","jeepId":202,"token":"<token>","smsKey":"<sms_key>","gateway":"+63<receiving phone number>"}
```

Copy the line on the phone and tap **Paste settings from clipboard** in the app. Check the settings text it shows, then tap **Stop** and **Start**: the app reads its settings only when it starts, so a line pasted while it was running is not used. Treat the line as a secret and delete the message afterwards. Every run of `add-jeep.js` re-keys jeep 202, so only the newest line works.

### 5.3 Network: Phone A and the laptop must share a local network

The MQTT port is not tunnelled, so a phone on mobile data alone cannot reach the broker. Phone A and the laptop must be on the same local network. Pick one way to get there:

| Option | When to use it |
|--------|----------------|
| **A. Same Wi-Fi** (router or lab Wi-Fi) | The simplest. Laptop and Phone A join the same Wi-Fi. The laptop's internet for ngrok comes from that Wi-Fi. |
| **B. Phone A's own hotspot** | No suitable Wi-Fi. Phone A shares its mobile data and the laptop joins it, so the laptop's internet uses Phone A's data. |
| **C. A classmate's hotspot** | Both phones join it. |

1. **Get both on the network.**
   - **A:** join the laptop and Phone A to the same Wi-Fi name. It must not be a guest network, and the router must not have "AP isolation" or "client isolation" turned on (those stop devices reaching each other). Phone A's mobile data can stay on; its SIM sends the SMS.
   - **B:** Phone A: hotspot on, plugged in (hotspot, GPS and SMS drain the battery and warm the phone). Laptop: join it.
   - **C:** the laptop and Phone A join the classmate's hotspot.
2. **Find the laptop's IPv4** with `ipconfig` (the Wi-Fi adapter, after it has joined that network) and set `LAN_IP` in `.env`. The address can change after a router restart or when a hotspot is switched off and on. Check it again then, and repeat steps 2 to 4. On a router, reserving the laptop's address (a DHCP reservation) avoids the change.
3. **Re-issue the broker certificate for that IP.** It keeps the CA (so the app needs no rebuild) and restarts Mosquitto:
   `bash infra/reissue-server-cert.sh <laptop-ip>`
4. **Put `ssl://<laptop-ip>:8883` in the app settings** (5.2).
5. **Windows Firewall**, once, in an **administrator** PowerShell:
   `New-NetFirewallRule -DisplayName "JeepTrack MQTT 8883" -Direction Inbound -Protocol TCP -LocalPort 8883 -Action Allow`
6. **Check the phone can reach the laptop.** With the server running (5.5), open `http://<laptop-ip>:8080/healthz` in Phone A's browser. It should show `{"ok":true}`. If Windows asks about Node.js on first start, allow it on private networks. If the page does not load, the phone cannot reach the laptop (isolation, a different network, or the firewall), and the app will not connect either.

### 5.4 The SMS gateway phone

A second phone with a SIM and mobile data receives the texts and posts each one to your server through ngrok. It can be in another city. There are two ways, and both use the same server endpoint:

- **iPhone with a Shortcuts automation** (tested on 2 December 2026): a Message automation that fires on texts containing `JT1:` and posts `{"text": <message>}` as JSON to `https://<ngrok host>/api/sms-ingest?key=<SMS_INGEST_KEY>`, with the header `ngrok-skip-browser-warning` set to `true`. The steps and a dry run are in `docs/phone-a-iphone.md`, section 3. Set the `text` field to the **Shortcut Input** variable (it shows as a pill), not typed words, and choose Run Immediately.
- **Android forwarder app (SMS Received Webhook):** install steps and the exact rule are in `docs/sms-fallback.md`, section "Gateway phone".

The gateway's number is the `gateway` in 5.2. The URL contains the ngrok host and `SMS_INGEST_KEY`, so **edit it every time ngrok restarts**.

### 5.5 Demo day, in order

1. Docker Desktop running: `docker compose -f infra/docker-compose.yml --env-file .env up -d --wait`
2. Laptop and Phone A on the same network, then 5.3 steps 2 and 3 (IP, certificate). Firewall rule once.
3. `cd server && npm start` (a fresh start, so it has `/api/sms-ingest`; `SMS_INGEST_KEY` is set).
4. New terminal: `ngrok http 8080`. Copy the new ngrok host into the gateway's rule (the iPhone Shortcut's URL, or the forwarder app's rule).
5. Phone A: on the same network (hotspot on, if you use option B), plugged in, app open, settings pasted. Tap **Start** and grant location, notifications and SMS. Set the app's battery to Unrestricted. Go near a window; indoors GPS may have no fix.
6. Open http://localhost:8080/. Optional: also run the simulator (section 3) or the iPhone (section 4) so the map is busy.

The three checks:

1. Phone A shows `Running | MQTT: connected`, and jeep 202 moves on the map within about 5 s (it reads "off route" if the phone is not on the Lyceum to Grand Terminal line).
2. Switch **Simulate dead zone** on. MQTT drops, **Unsent** grows, and after about 20 s the first SMS leaves. The gateway phone forwards it, the server logs `sms_stored` with `delay_s`, and the marker reads `202 · via SMS`.
3. Switch it off. MQTT reconnects, **Unsent** returns to 0 and the missed points arrive as `batch` rows. The key `(jeep_id, seq)` rules out duplicates, so check for gaps: `rows` equals `span` when no point is missing.
   `docker exec jeeptrack-db-1 psql -U jeeptrack -d jeeptrack -c "SELECT count(*) AS rows, max(seq) - min(seq) + 1 AS span FROM positions WHERE jeep_id = 202 AND seq >= (SELECT min(seq) FROM positions WHERE jeep_id = 202 AND source = 'sms') AND received_at >= now() - interval '40 minutes'"`

If the app stays `MQTT: not connected`, check in this order: the IP in the settings, the certificate re-issued for that IP, the firewall rule, then whether the network isolates its clients (the browser check in 5.3 step 6 tells you).

### 5.6 Test the app without a phone (emulator)

Create an AVD from the installed API 35 system image with `avdmanager`. The emulator reaches the laptop's loopback at `10.0.2.2`, so use `tcp://10.0.2.2:1883` as the `uri` (the broker's plain, local-only listener). `adb emu geo fix <lon> <lat>` sets the location (repeat it; the app ignores a location older than 2 minutes). The service is not exported, so start it with the **Start** button.

### 5.7 Measure R1 and R2 (update delay and SMS delay)

`eval/latency.py` reads `received_at - ts` for jeep 202 from the database. It reports the share of live MQTT reports within 5 s (R1) and of fallback texts within 30 s (R2), and needs no change to the app or the server:

```bash
.venv/Scripts/python eval/latency.py --minutes 30      # defaults: --jeep 202 --container jeeptrack-db-1
```

A run is about 12 minutes of normal reporting for R1, then about 22 minutes with **Simulate dead zone** on for R2. `batch` rows are left out because they are backfill. Both phones and the Docker container need correct clocks: the receive time comes from the container's clock, so compare `date -u` with `docker exec jeeptrack-db-1 date -u`. The procedure, the verdicts (PASS, FAIL, TOO FEW SAMPLES, NOT RUN, CLOCK SKEW) and the limits to quote with the numbers are in `docs/phone-a-iphone.md`. R1 measured this way is phone to server over the shared network, not over LTE.

## 6. SMS fallback from the simulator (no driver app)

With `SMS_INGEST_KEY` set and the server running, a simulated jeep texts its position while it is inside a dead zone:

```bash
.venv/Scripts/python simulator/replay.py --jeeps 1 --minutes 6 --dead-zone 300:3000 --sms direct
```

`--sms direct` posts the SMS text straight to the server (no phones). `--sms phone` makes a real Android phone send it through a cloud API and needs the extra `SMS_GATEWAY_*` settings and the gateway phone: see `docs/sms-fallback.md`. SMS rows arrive about once a minute, then `batch` rows after the zone, with no duplicate `(jeep_id, seq)`. Re-run `seed_fleet.py` first if `simulator/.fleet.json` has no `sms_key` for the jeep. The simulated jeep here is 101, so measure it with `eval/latency.py --jeep 101`. A 6-minute run sends only a handful of texts, so expect TOO FEW SAMPLES unless you lower `--min-sms`.

## 7. Day-to-day

After the first-time setup:

```bash
docker compose -f infra/docker-compose.yml --env-file .env up -d --wait
cd server
npm start
# in another terminal, from the repo root:
.venv/Scripts/python simulator/replay.py --jeeps 10 --minutes 30
```

Stop the containers with `docker compose -f infra/docker-compose.yml down` (data is kept in Docker volumes; add `-v` to wipe it). Stop the server and ngrok with Ctrl+C.

## 8. Tests

```bash
(cd server && npm test)                                  # unit
(cd server && npm run test:integration)                  # needs the containers up
(cd web && npm test)
(cd protocol/js && npm test)
.venv/Scripts/python -m pytest protocol/python
(cd simulator && ../.venv/Scripts/python -m pytest)
.venv/Scripts/python -m pytest eval/test_latency.py      # the latency script
(cd protocol/kotlin && ./gradlew test)                   # needs JDK 21
(cd android/driver && JAVA_HOME="C:/Program Files/Java/jdk-25" ./gradlew :app:testDebugUnitTest)
```

ETA accuracy against simulator ground truth (server running, simulator started about 90 s earlier with `--minutes 35`):

```bash
.venv/Scripts/python eval/eta_accuracy.py --minutes 30
```

## 9. Registering devices

```bash
cd server
node --env-file=../.env scripts/add-jeep.js --id <id> --plate <plate> [--json]
```

It prints the MQTT user, token and SMS key **once**. Re-running **re-keys** that jeep. Ids in use: 101-110 simulator, 201 OwnTracks iPhone, 202 Android driver app. Phones connect to `mqtts://<LAN_IP>:8883` and must trust `infra/certs/ca.crt`.

## 10. Troubleshooting

- **Port 5434 or 8883 already in use:** another project is using it. Stop that project, or change the host port in `infra/docker-compose.yml` and `DATABASE_URL`.
- **`password authentication failed for user "jeeptrack"`:** Postgres keeps the password it was first created with, so editing `POSTGRES_PASSWORD` later has no effect. Run `docker exec -it jeeptrack-db-1 psql -U jeeptrack -c "ALTER USER jeeptrack PASSWORD '<value from .env>'"`, then re-run `bootstrap-broker.js`.
- **Server can't connect to MQTT:** run `bootstrap-broker.js` again (step 4). Also check that `infra/certs/ca.crt` exists.
- **Phones or the app get TLS errors / "not connected":** the broker certificate does not contain the laptop's current IP. Run `bash infra/reissue-server-cert.sh <ip>` (keeps the CA; do not run `gen-certs.sh`, which makes a new CA and breaks the app's bundled one).
- **`/api/sms-ingest` returns 404:** `SMS_INGEST_KEY` is not set, or the server was started before it was added. Set it and restart the server. **401:** the `?key=` in the gateway phone's URL does not match.
- **The gateway phone's forwarded texts never arrive:** the ngrok host changed (edit the rule), the phone has no data, or the webhook URL is wrong. Test the rule against a throwaway webhook.site URL first.
- **`--sms phone` prints `HTTP Error 403` or the cloud API returns 404/401:** check `SMS_GATEWAY_USER` / `SMS_GATEWAY_PASS` against what the sender phone's app shows. If 404, try `/3rdparty/v1/message` and change `GATEWAY_URL` in `simulator/sms_send.py`. See `docs/sms-fallback.md`.
- **Gradle fails on JDK or SDK:** `JAVA_HOME` must point at JDK 17 or newer, and `android/driver/local.properties` needs `sdk.dir` with forward slashes. In `local.properties` a backslash is an escape character, so `C:\Users\…` breaks the path.
- **`kotlin.test` annotations do not resolve in the Android project:** the app's tests use JUnit 4 (`org.junit.Test`).
- **Another server is already on 8080:** run a second one with `HTTP_PORT=8081 MQTT_CLIENT_ID=jeeptrack-server-test node --env-file=../.env src/index.js` from `server/`. A different client id stops it from disconnecting the first.
- **Map is blank on first load:** Leaflet and the OSM tiles come from the internet, so the first visit needs a connection.
- **Re-seeding or re-registering a jeep:** it changes that jeep's token. Anything still using the old token (a running simulator, the app's pasted settings) stops working until updated.
- **The app stays `MQTT: not connected` and the broker log says `jeep-202 … not authorised`:** the token in the app is not the broker's current one. Check with `docker logs --tail 20 jeeptrack-mosquitto-1`, paste the newest settings line, then tap **Stop** and **Start**. A broker log showing the connection but no `not authorised` means the network and TLS are fine.
- **`smsKey must be 64 hex characters` when pasting:** the line was cut or changed in transit. Send it again as one unbroken line through a note-to-self app (5.2).
- **`SMS: Attempt to invoke virtual method …` in the app:** on Android 10 and 11 the SMS service lookup returned nothing. This was fixed in `TrackingService.kt` on 2 December 2026, so rebuild and reinstall the app (5.1).
- **The server logs `sms_reject` with a reason:** `auth` means the key in the URL is wrong. `bad text` means the request's `text` field is empty or not a string, usually a Shortcut field that was added but not filled in. `prefix` means the text does not start with `JT1:`, usually the words "Shortcut Input" typed instead of the variable. `format` means the text is not a valid report, which is expected for a `JT1:test` dry run. `hmac` means the SMS key in the app is not the server's current one, so paste the newest settings line.
- **See what the gateway actually sent:** open `http://127.0.0.1:4040` (the ngrok inspector) on the laptop. The request URL contains the key, so never share a screenshot of it.
- **Delay numbers look wrong or `latency.py` says CLOCK SKEW:** fix the phones' automatic time, and compare `date -u` on the laptop with `docker exec jeeptrack-db-1 date -u`. If they differ by more than a second, restart Docker Desktop.

## More detail

Per component: `docs/stage-0.md` … `stage-5.md`. The ETA algorithm: `docs/eta.md`. Known data gaps: `docs/open-questions.md`. The iPhone demo: `docs/real-phone.md`. The Android app: `docs/driver-app.md`. SMS fallback: `docs/sms-fallback.md`. Phone A with an iPhone gateway, and the R1/R2 measurement: `docs/phone-a-iphone.md`. The design and plan documents are under `docs/superpowers/`.
