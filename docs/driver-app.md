# Driver Android app (jeep 202)

A minimal real driver app (`android/driver/`): it reports GPS every 10 s over MQTT, stores every fix in a local outbox, uploads the missed ones in one batch after an outage, and after 20 s without MQTT texts its latest fix once a minute (`JT1:` SMS, see `docs/sms-fallback.md`). Design: `docs/superpowers/specs/2026-12-01-driver-app-design.md`.

Not in this app (cut on purpose): QR setup, encrypted storage, battery-optimization screens, MQTT over mobile data (the phone must reach the laptop's broker over Wi-Fi), the 30-minute screen-off and 20-toggle tests.

## Build and install

PowerShell, from the repo root. Needs internet the first time (Gradle downloads the Android plugin and Paho). `infra/certs/ca.crt` must exist: it is bundled into the app as the broker's trusted CA.

```powershell
cd android\driver
$env:JAVA_HOME = "C:\Program Files\Java\jdk-25"
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```

`adb install` needs USB debugging on Phone A. Without it, copy `app\build\outputs\apk\debug\app-debug.apk` to the phone and open it (allow "install unknown apps"). If you ever regenerate the CA with `infra/gen-certs.sh`, rebuild the app, because the old CA is baked in.

## Settings (one pasted line)

Register the device. This **re-keys jeep 202** (a new token and SMS key each time) and prints them once:

```powershell
cd server
node --env-file=../.env scripts/add-jeep.js --id 202 --plate DRIVER-APP --json
```

Build one JSON line from the output and copy it onto Phone A (for example message it to yourself, then copy it on the phone):

```json
{"uri":"ssl://<LAPTOP_IP>:8883","jeepId":202,"token":"<token>","smsKey":"<sms_key>","gateway":"+63<Phone B number>"}
```

In the app tap **Paste settings from clipboard**. It shows `Jeep 202 -> ssl://…` when accepted, or the reason when not (a SMS key must be 64 hex characters, the gateway needs a leading `+`). Treat the line as a secret.

## Demo network: Phone A's own hotspot (main setup)

Phone A (the driver phone) turns on its **mobile hotspot** using its own mobile data, and the laptop joins it. The app reaches the laptop over Phone A's own hotspot network, so the MQTT leg uses no mobile data. The laptop's internet (for ngrok, so the gateway phone can reach the server) comes through Phone A's data. The SMS goes over Phone A's cellular network and does not depend on the hotspot.

1. **Phone A:** hotspot on (Settings, Hotspot). Keep it plugged in: hotspot, GPS and SMS drain the battery and warm the phone. Mobile data on, with an allowance for the laptop.
2. **Laptop:** join Phone A's hotspot. Find its IPv4 with `ipconfig` (the Wi-Fi adapter). The IP can change if the hotspot is switched off and on, so repeat steps 2, 3 and 5 when it does. Set `LAN_IP` in `.env` to it.
3. **Re-issue the broker certificate for that IP** (keeps the CA, so the app needs no rebuild; restarts Mosquitto):
   `bash infra/reissue-server-cert.sh <laptop-ip>`
4. **Windows Firewall:** allow inbound TCP 8883 (an administrator PowerShell, run once):
   `New-NetFirewallRule -DisplayName "JeepTrack MQTT 8883" -Direction Inbound -Protocol TCP -LocalPort 8883 -Action Allow`
5. **Phone A settings:** `uri` is `ssl://<laptop-ip>:8883` (paste the settings line, see above).
6. **Server and tunnel:** from `server`, `npm start` (this branch has `/api/sms-ingest`; `SMS_INGEST_KEY` is set in `.env`). In another terminal `ngrok http 8080`.
7. **Phone B (gateway):** forwarder app with the rule pointing at the ngrok URL (`docs/sms-fallback.md`, "Gateway phone"), on its own mobile data. Its number is the `gateway` in Phone A's settings.
8. **Phone A:** open the app, tap **Start**, grant location, notifications and SMS when asked. Set the app's battery to Unrestricted. Go outside or near a window; indoors GPS may have no fix (the network provider gives a coarse one).

Not tested on a real phone: that Phone A can reach the laptop over its own hotspot. Most phones allow it. If the app stays **MQTT: not connected**, check in this order: the IP in the settings, the certificate re-issued for that IP, the firewall rule, then whether the hotspot isolates its clients.

## Other networks

The steps are the same with another network. Only where the laptop and Phone A meet differs:

- **A classmate's phone hotspot** (both join it): the laptop IP comes from that hotspot. Phone A's own mobile data stays off or unused.
- **Shared Wi-Fi** (router or venue): works if the Wi-Fi lets devices reach each other. Many venue networks block that. Use the laptop's LAN IP.

A phone on mobile data alone cannot reach the broker, because the MQTT port is not tunnelled.

## The three demo checks

1. Phone A shows **Running | MQTT: connected**, and jeep 202 moves on the map (`http://localhost:8080/`) within about 5 s. It reads "off route" if Phone A is not on the Lyceum–Grand Terminal line; that is expected.
2. Switch **Simulate dead zone** on. The app shows `MQTT: not connected` and **Unsent** climbs. After about 20 s the first SMS leaves (**SMS sent today: 1**), Phone B forwards it, the server logs `sms_stored` with `delay_s`, and the marker reads `202 · via SMS`.
3. Switch it off. MQTT reconnects, **Unsent** returns to 0 and the missed points arrive as `batch` rows:
   `docker exec -it jeeptrack-db-1 psql -U jeeptrack -c "SELECT source, count(*), count(DISTINCT seq) FROM positions WHERE jeep_id = 202 GROUP BY source"` shows `mqtt`, `sms` and `batch` rows with no duplicate `seq`.

## What was verified, and what was not

Verified in the Android emulator (API 35, MQTT over the broker's plain local listener at `tcp://10.0.2.2:1883`): reports every 10 s as `source='mqtt'`; with the dead-zone switch on, MQTT down, reports queued and one SMS sent (the emulator accepts the text, nothing receives it); with it off, MQTT back, queue empty, 8 `batch` rows, 15 rows with 15 distinct `seq`; a kill and restart continued the `seq` without a repeat.

**Not verified:** TLS to the broker from a real phone, the real SMS to Phone B and `delay_s` over the real network, Phone A reaching the laptop over its own hotspot, background behaviour with the screen off, and the **Paste settings** button itself (the emulator run wrote the settings directly).

## Testing in the emulator

`avdmanager` can create an AVD from the installed API 35 system image. The emulator reaches the laptop's loopback with `10.0.2.2`, so use `tcp://10.0.2.2:1883` as the `uri` (the broker's plain listener, local only). `adb emu geo fix <lon> <lat>` sets the location (repeat it; the app ignores a location older than 2 minutes). The service is not exported, so start it with the **Start** button.
