# SMS fallback

When a jeepney has no mobile data, its phone texts its position once a minute. A **gateway phone** receives the SMS and forwards it to the server, so the map keeps showing the jeepney (labelled "via SMS"). Design: `docs/superpowers/specs/2026-12-01-sms-fallback-design.md`.

Two ways to send the SMS:

- **Real driver app** (`docs/driver-app.md`): the driver phone (Phone A) texts the gateway phone (Phone B) from its own SIM. Phone B only needs the forwarder app (section "Gateway phone" below). This is the demo setup.
- **Simulator** (`simulator/replay.py --dead-zone … --sms direct|phone`): no driver app needed. `direct` posts the text straight to the server. `phone` makes a real Android phone send it through a cloud API (section "Cloud sender phone", only for this mode).

```
real app:   Phone A (driver app, dead zone) --SMS--> Phone B (gateway) --HTTPS--> https://<tunnel>/api/sms-ingest?key=<SMS_INGEST_KEY>
simulator:  --sms phone  -> api.sms-gate.app -> a sender phone sends the SMS -> gateway phone -> same POST
            --sms direct -> POST http://127.0.0.1:8080/api/sms-ingest?key=<SMS_INGEST_KEY>
server: decode + CRC + HMAC + 15 min window -> positions (source='sms') -> map
```

## `.env`

Add to the gitignored `.env` (placeholders are in `.env.example`). Never put these on a command line or commit them, and keep real values out of `.env.example`.

| Variable | Used by | Meaning |
|----------|---------|---------|
| `SMS_INGEST_KEY` | server, `--sms direct` | secret in the webhook URL. Without it `/api/sms-ingest` does not exist (404) |
| `SMS_GATEWAY_USER`, `SMS_GATEWAY_PASS` | `--sms phone` only | login shown in the cloud sender phone's app (Cloud Server section) |
| `SMS_GATEWAY_NUMBER` | `--sms phone` only | the **gateway phone's** number, with country code (`+63…`) |

Re-run `.venv/Scripts/python simulator/seed_fleet.py` once so `simulator/.fleet.json` holds each jeep's `sms_key` (only needed for the simulator). Re-seeding re-keys the simulator jeeps, so restart anything using their old tokens.

## Gateway phone (receives SMS, forwards to the server)

In the demo this is **Phone B**.

- Android with a SIM that can receive texts (note its number: it is the `gateway` in the driver app's settings), mobile data, and power. It can be anywhere with internet.
- Install **SMS Received Webhook** (`tech.bogomolov.incomingsmsgateway`) from F-Droid, or the APK from <https://github.com/bogkonstantin/android_income_sms_gateway_webhook/releases> (allow unknown apps; Play Protect may warn).
- Grant the SMS permission (and notifications on Android 13+). Set battery to **Unrestricted** for the app.
- Add a forwarding rule: sender `*`, POST, JSON,
  - URL: `https://<tunnel host>/api/sms-ingest?key=<SMS_INGEST_KEY>`
  - body: `{"from":"%from%","text":"%text%","sentStamp":%sentStamp%}`
  - leave the retries at the default.
- The tunnel is the same one as `docs/real-phone.md`: `ngrok http 8080` on the laptop. Its URL changes on every restart, so edit the rule each time. Keep the gateway phone on mobile data (venue Wi-Fi can block tunnels).
- Test it first against a throwaway <https://webhook.site> URL by texting it `hello`. Don't send real data there.

## Cloud sender phone (only for `--sms phone`)

Not needed with the real driver app. It lets the simulator send a real SMS.

- Android 5.0+, a SIM with texting load that can text the gateway phone's number, mobile data, power, Google Play Services.
- Install **SMS Gateway for Android** from <https://github.com/capcom6/android-sms-gateway/releases> (allow unknown apps). Grant SEND_SMS. Set battery to Unrestricted.
- Turn on **Cloud Server**, tap **Start Service**, use **Sign Up**. Copy the username and password it shows into `.env` as `SMS_GATEWAY_USER` / `SMS_GATEWAY_PASS`.
- Check the app's send-rate limit allows at least one SMS a minute.
- Test with one text before any simulator run (PowerShell 5.1 mangles quotes passed to `curl.exe`, so the JSON goes through a file):
  ```powershell
  '{"textMessage":{"text":"hello"},"phoneNumbers":["+63…"]}' | Set-Content -Encoding ascii "$env:TEMP\sms.json"
  curl.exe -u "<user>:<pass>" -H "Content-Type: application/json" --data-binary "@$env:TEMP\sms.json" https://api.sms-gate.app/3rdparty/v1/messages
  ```
  The endpoint `/3rdparty/v1/messages` returned HTTP 202 in a test on 2026-12-01. If it ever returns 404, try `/3rdparty/v1/message` and change `GATEWAY_URL` in `simulator/sms_send.py`.

## Run it

1. Server with `SMS_INGEST_KEY` set (`cd server && npm start`).
2. **Real app:** follow `docs/driver-app.md` (settings, hotspot, checklist, the three demo checks).
3. **Simulator, no phones** (`direct`), after seeding:
   `.venv/Scripts/python simulator/replay.py --jeeps 1 --minutes 6 --dead-zone 300:3000 --sms direct`
4. **Simulator with real phones:** the same with `--sms phone` (gateway phone and cloud sender phone set up as above, tunnel running).

## What to check

- Rows arrive about once a minute during the dead zone:
  `docker exec -it jeeptrack-db-1 psql -U jeeptrack -c "SELECT source, count(*) FROM positions WHERE jeep_id = 202 GROUP BY source"` (use 101 for the simulator)
  shows `sms` rows, then `batch` rows after the zone, and no duplicate `(jeep_id, seq)`.
- The marker reads `202 · via SMS` and does not turn gray between texts (stale after 150 s).
- Delay: the server logs `sms_stored` with `delay_s` (store time minus the fix time). The target is 30 s in 90% of trials (README R2).
- Forged text is refused: a wrong key gives 401, a bad HMAC / old timestamp / unknown jeep gives `200 {"ok":false,"reason":…}` and a `sms_reject` log line.

## Known limits

- With `--sms phone`, the cloud (`api.sms-gate.app`) sees the text and the gateway phone's number. Only simulated positions should go through it. The real driver app does not use it.
- The gateway phone needs data to forward; if it is offline, the forwarder app retries up to 10 times.
- A text is only accepted for 15 minutes; the full track arrives later by MQTT batch.
- No rate limit on `/api/sms-ingest` yet (README Stage 9).
