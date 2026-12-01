# SMS fallback

When a jeepney has no mobile data, its phone texts its position once a minute. A gateway phone receives the SMS and forwards it to the server, so the map keeps showing the jeepney (labelled "via SMS"). Design: `docs/superpowers/specs/2026-12-01-sms-fallback-design.md`.

A real driver app now exists (`docs/driver-app.md`); with it, Phone A sends the SMS itself and Phone B only needs the forwarder. Until that is set up, the sender can be **simulated**: `simulator/replay.py` in a dead zone sends the SMS text, either straight to the server (`--sms direct`) or by making a real Android phone send it (`--sms phone`).

```
replay.py (jeep inside --dead-zone)
  --sms phone  -> api.sms-gate.app -> Phone B sends SMS -> carrier -> Phone A (gateway)
                  Phone A app -> POST https://<tunnel>/api/sms-ingest?key=<SMS_INGEST_KEY>
  --sms direct -> POST http://127.0.0.1:8080/api/sms-ingest?key=<SMS_INGEST_KEY>
server: decode + CRC + HMAC + 15 min window -> positions (source='sms') -> map
```

## `.env`

Add to the gitignored `.env` (placeholders are in `.env.example`). Never put these on a command line or commit them.

| Variable | Used by | Meaning |
|----------|---------|---------|
| `SMS_INGEST_KEY` | server, `--sms direct` | secret in the webhook URL. Without it `/api/sms-ingest` does not exist (404) |
| `SMS_GATEWAY_USER`, `SMS_GATEWAY_PASS` | `--sms phone` | login shown in Phone B's app (Cloud Server section) |
| `SMS_GATEWAY_NUMBER` | `--sms phone` | Phone A's number, with country code (`+63…`) |

Re-run `.venv/Scripts/python simulator/seed_fleet.py` once so `simulator/.fleet.json` holds each jeep's `sms_key`. Re-seeding re-keys the simulator jeeps, so restart anything using their old tokens.

## Phone A: gateway (receives SMS, forwards to the server)

- Android with a SIM that can receive texts (note its number), mobile data, and power.
- Install **SMS Received Webhook** (`tech.bogomolov.incomingsmsgateway`) from F-Droid, or the APK from <https://github.com/bogkonstantin/android_income_sms_gateway_webhook/releases> (allow unknown apps; Play Protect may warn).
- Grant the SMS permission (and notifications on Android 13+). Set battery to **Unrestricted** for the app.
- Add a forwarding rule: sender `*`, POST, JSON,
  - URL: `https://<tunnel host>/api/sms-ingest?key=<SMS_INGEST_KEY>`
  - body: `{"from":"%from%","text":"%text%","sentStamp":%sentStamp%}`
  - leave the retries at the default.
- The tunnel is the same one as `docs/real-phone.md`: `ngrok http 8080`. Its URL changes on every restart, so edit the rule each time. Keep the phone on mobile data (venue Wi-Fi can block tunnels).
- Test the phone first against a throwaway <https://webhook.site> URL by texting it `hello`. Don't send real data there.

## Phone B: sender (sends the SMS the simulator asks for)

- Android 5.0+, a SIM with texting load that can text Phone A's number, mobile data, power, Google Play Services.
- Install **SMS Gateway for Android** from <https://github.com/capcom6/android-sms-gateway/releases> (allow unknown apps). Grant SEND_SMS. Set battery to Unrestricted.
- Turn on **Cloud Server**, tap **Start Service**, use **Sign Up**. Copy the username and password it shows into `.env` as `SMS_GATEWAY_USER` / `SMS_GATEWAY_PASS`.
- Check the app's send-rate limit allows at least one SMS a minute.
- Test with one text before any simulator run (PowerShell 5.1 mangles quotes passed to `curl.exe`, so the JSON goes through a file):
  ```powershell
  '{"textMessage":{"text":"hello"},"phoneNumbers":["+63…"]}' | Set-Content -Encoding ascii "$env:TEMP\sms.json"
  curl.exe -u "<user>:<pass>" -H "Content-Type: application/json" --data-binary "@$env:TEMP\sms.json" https://api.sms-gate.app/3rdparty/v1/messages
  ```
  If this returns 404, try `/3rdparty/v1/message` (the project's docs disagree) and change `GATEWAY_URL` in `simulator/sms_send.py`.

## Run it

1. Server with `SMS_INGEST_KEY` set (`cd server && npm start`), simulator seeded.
2. Dead zone with one jeep, no phones (`direct`):
   `.venv/Scripts/python simulator/replay.py --jeeps 1 --minutes 6 --dead-zone 300:3000 --sms direct`
3. Same with real phones: `--sms phone` (Phone A and B set up as above, tunnel running).

## What to check

- Rows arrive about once a minute during the dead zone:
  `docker exec -it jeeptrack-db-1 psql -U jeeptrack -c "SELECT source, count(*) FROM positions WHERE jeep_id = 101 GROUP BY source"`
  shows `sms` rows, then `batch` rows after the zone, and no duplicate `(jeep_id, seq)`.
- The marker reads `101 · via SMS` and does not turn gray between texts (stale after 150 s).
- Delay: the server logs `sms_stored` with `delay_s` (store time minus the fix time). The target is 30 s in 90% of trials (README R2).
- Forged text is refused: a wrong key gives 401, a bad HMAC / old timestamp / unknown jeep gives `200 {"ok":false,"reason":…}` and a `sms_reject` log line.

## Known limits

- The Phone B cloud (`api.sms-gate.app`) sees the text and Phone A's number. Only simulated positions go through it.
- The gateway phone needs data to forward; if it is offline, the forwarder app retries up to 10 times.
- A text is only accepted for 15 minutes; the full track arrives later by MQTT batch.
- No rate limit on `/api/sms-ingest` yet (README Stage 9).
