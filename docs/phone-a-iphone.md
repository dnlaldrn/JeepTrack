# Running JeepTrack with Phone A (Android) and an iPhone

Phone A runs the driver app and reports as jeep 202. When it has no MQTT connection it texts its position. The **iPhone receives that text** and forwards it to the server with an iOS Shortcut, so it plays the SMS gateway ("Phone B" in the other guides). `eval/latency.py` then measures how long each report took to reach the server:

- **R1:** MQTT reports, target at most 5 s for at least 90% of rows.
- **R2:** SMS reports, target at most 30 s for at least 90% of rows.

```
Phone A (driver app) --MQTT/TLS, same Wi-Fi--> laptop broker --> server --> map
Phone A --SMS (JT1:...)--> iPhone --Shortcut, HTTPS--> ngrok --> /api/sms-ingest --> server
eval/latency.py: received_at - ts for jeep 202, read from the database
```

The design is in `docs/superpowers/specs/2026-12-02-r1-r2-measurement-design.md`. This guide covers the run itself. The general setup is in `docs/run.md` and `docs/driver-app.md`.

## What you need

- The laptop (Windows) with Docker Desktop, Node.js, Python 3.11+ and ngrok, and the repo set up as in `docs/run.md` section 2 (`.env`, certs, migrations, route loaded, `.venv`).
- **Phone A:** Android 10 or later, with the driver app installed (`docs/driver-app.md`, "Build and install"), a SIM that can send texts, and location on.
- **iPhone:** a SIM that can receive texts, mobile data, and the Shortcuts app.
- Phone A and the laptop on the **same Wi-Fi** (not a guest network). The MQTT port is not tunnelled, so Phone A cannot reach the broker over mobile data alone.
- `SMS_INGEST_KEY` set in `.env`. Without it `/api/sms-ingest` answers 404.

## 1. Laptop

Run from the repo root. Replace `<laptop-ip>` with the Wi-Fi IPv4 from `ipconfig`, and set the same value as `LAN_IP` in `.env`.

```bash
docker compose -f infra/docker-compose.yml --env-file .env up -d --wait
bash infra/reissue-server-cert.sh <laptop-ip>       # keeps the CA; run again whenever the IP changes
```

Allow the MQTT port once (administrator PowerShell):

```powershell
New-NetFirewallRule -DisplayName "JeepTrack MQTT 8883" -Direction Inbound -Protocol TCP -LocalPort 8883 -Action Allow
```

Start the server, and the tunnel in a second terminal:

```bash
cd server && npm start
ngrok http 8080          # prints https://<something>.ngrok-free.dev; it changes on every restart
```

Check `https://<ngrok host>/healthz` shows `{"ok":true}`.

## 2. Phone A settings

Register jeep 202. This **re-keys it** each time, so only the newest settings line works. The token is shown once and cannot be looked up later.

```bash
cd server
node --env-file=../.env scripts/add-jeep.js --id 202 --plate DRIVER-APP --json
```

Build one JSON line from the output and put the iPhone's number in `gateway` (a `+`, the country code, no spaces):

```json
{"uri":"ssl://<laptop-ip>:8883","jeepId":202,"token":"<token>","smsKey":"<sms_key, 64 hex characters>","gateway":"+639XXXXXXXXX"}
```

Do the editing on the laptop, send the finished line to Phone A through a note-to-self app (Telegram, WhatsApp or Google Keep, not SMS or email, which wrap or trim long text), copy it on the phone and tap **Paste settings from clipboard**. The app shows `Jeep 202 -> ssl://<laptop-ip>:8883` and the gateway number. Treat the line as a secret and delete the message afterwards.

If it says `smsKey must be 64 hex characters`, the line was cut or changed on the way. Send it again as one unbroken line that starts with `{"uri"` and ends with `}`.

## 3. iPhone Shortcut

The menu names below come from Apple's documentation and a how-to guide, so they may differ a little by iOS version.

1. Shortcuts, **Automation** tab, **+**, **Message**.
2. **Message Contains:** `JT1:`. Leave Sender empty, or use Phone A's number.
3. **Next**, **Create New Shortcut** (blank), **Add Action**, **Get Contents of URL**.
4. Show the options and set:
   - **URL:** `https://<ngrok host>/api/sms-ingest?key=<SMS_INGEST_KEY from .env>`
   - **Method:** POST
   - **Headers:** `ngrok-skip-browser-warning` = `true`
   - **Request Body:** JSON, one Text field named `text`, set to **Shortcut Input** (the received message)
5. **Next**, choose **Run Immediately** (not "Ask Before Running"), turn **Notify When Run** off if offered, **Done**.

The ngrok host changes every time ngrok restarts, so edit the URL in the action when it does. If iOS only offers "Ask Before Running", the Shortcut cannot forward texts by itself. Use a fallback (section 7).

### Dry run

From Phone A's Messages app, send the iPhone the text `JT1:test` as **plain SMS** (turn RCS or chat features off for this test). In the server terminal you should see `sms_reject` with a reason that is **not** `auth`. That proves the iPhone, the tunnel, the key and the server are connected. The text is not a valid report, so it is rejected on purpose.

## 4. Check both clocks

Delay is the server's receive time minus the report's time, so a clock offset goes straight into the result. Turn on automatic time on Phone A (Settings, Date and time) and on the laptop (Settings, Time and language, then `w32tm /resync` in an administrator terminal).

The receive time comes from the database container, whose clock belongs to Docker, not Windows, and it can drift after the laptop sleeps. Compare the two:

```bash
date -u
docker exec jeeptrack-db-1 date -u
```

If they differ by more than a second, restart Docker Desktop and compare again.

## 5. R1 run: normal reporting (about 12 minutes)

1. On Phone A tap **Start** and allow location, notifications and SMS. Set the app's battery to Unrestricted. Stay near a window or outside, because indoors there may be no GPS fix.
2. The status line should read `Running | MQTT: connected`, with the last report time changing every 10 s. Jeep 202 moves on `http://localhost:8080/` (it reads "off route" if the phone is not on the Lyceum to Grand Terminal line; that is expected).
3. Leave the **Simulate dead zone** switch off for about 12 minutes.
4. Measure:

```bash
.venv/Scripts/python eval/latency.py --minutes 15
```

## 6. R2 run: dead zone with SMS (about 22 minutes)

1. Keep Phone A outside or by a window with the app running.
2. Write down the **SMS sent today** number, then switch **Simulate dead zone** on. The app shows `MQTT: not connected` and **Unsent** climbs. After about 20 s the first text goes out, then one a minute (**SMS sent today** counts up). The iPhone forwards each one, and the server logs `sms_stored` with `delay_s`. The marker reads `202 · via SMS`.
3. Leave it on for about 22 minutes, which gives roughly 20 texts.
4. Switch it off. MQTT reconnects, **Unsent** returns to 0 and the missed points arrive as `batch` rows.
5. Write down **SMS sent today** again, then measure and check for gaps:

```bash
.venv/Scripts/python eval/latency.py --minutes 40
docker exec jeeptrack-db-1 psql -U jeeptrack -d jeeptrack -c "SELECT count(*) AS rows, max(seq) - min(seq) + 1 AS span FROM positions WHERE jeep_id = 202 AND seq >= (SELECT min(seq) FROM positions WHERE jeep_id = 202 AND source = 'sms') AND received_at >= now() - interval '40 minutes'"
```

Set `--minutes` to a little more than the run plus the wait, and keep earlier runs (and the emulator) out of the window. The key `(jeep_id, seq)` makes a duplicate impossible, so the second command checks for **gaps**: `rows` equals `span` when no point is missing.

## Reading the result

`eval/latency.py` prints one line each for R1 and R2 and writes a CSV to `eval/out/latency-<time>.csv`:

```
R1 mqtt <= 5 s: n=… median=… s p90=… s share=…% -> PASS
R2 sms <= 30 s: n=… median=… s p90=… s share=…% -> PASS
```

| Verdict | Meaning |
|---------|---------|
| PASS / FAIL | at least / under 90% of rows were within the limit, with enough rows |
| TOO FEW SAMPLES | fewer than 60 `mqtt` or 20 `sms` rows. Run longer; do not pad the number |
| NOT RUN | no rows for that source in the time window |
| CLOCK SKEW | a delay below -0.3 s. A real delay is never negative, so a clock is ahead. Fix the time settings and redo the run |

Options: `--jeep 202`, `--minutes 30`, `--container jeeptrack-db-1`, `--min-mqtt 60`, `--min-sms 20`.

Report these limits with the numbers:
- R1 here is phone to server over Wi-Fi, not over LTE.
- The report time `ts` is when the app built the report, not the GPS fix, and it has 1 s resolution.
- `batch` rows are backfill and are left out.
- R2 counts texts that were **stored**. Compare it with the number the app sent (the **SMS sent today** counter before and after) and report "n stored of m sent", so a text that never arrived shows up.
- Rows from the Android emulator (earlier runs) are not phone data. Use `--minutes` to keep them out of the window.

## 7. Fallbacks for R2

1. **Phone A texts its own number**, with an Android SMS forwarder app on the same phone (`docs/sms-fallback.md`, "Gateway phone"). Some carriers do not deliver a text sent to your own number.
2. **No phone:** `.venv/Scripts/python simulator/replay.py --jeeps 1 --minutes 6 --dead-zone 300:3000 --sms direct`. This tests the server side of the SMS path only, so label it "simulated" wherever you report it.

## Troubleshooting

| Symptom | Check |
|---------|-------|
| App stays `MQTT: not connected` | The IP in the settings line, the certificate re-issued for that IP, the firewall rule, whether the Wi-Fi isolates clients. Open `http://<laptop-ip>:8080/healthz` in Phone A's browser: it should show `{"ok":true}`. |
| No reports, last report time not changing | No GPS fix. Go outside or near a window. The app ignores a location older than 2 minutes. |
| Dry-run text produces no log line | The Shortcut did not run: check Shortcuts, the ngrok host in the URL, and that it is set to run immediately. The text must be plain SMS and contain `JT1:`. |
| Log shows `sms_reject` with reason `auth` | The key in the Shortcut's URL does not match `SMS_INGEST_KEY`. |
| Log shows `sms_reject` with another reason on real texts | A forged, damaged or too old text. Phone A and the laptop clocks must agree (the window is 15 minutes old to 2 minutes ahead). |
| ngrok shows a warning page in the log or the Shortcut fails | Keep the `ngrok-skip-browser-warning` header. Free tunnels change their host on restart. |
| `latency.py` says it could not query the container | Docker Desktop is stopped, or the container name differs. Check `docker ps` and pass `--container`. |
| `smsKey must be 64 hex characters` when pasting | See section 2: the line was altered in transit. |
