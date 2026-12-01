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

## Demo network

Phone A (the driver phone) and the laptop must be on the same local network, because the MQTT port is not tunnelled. The SMS uses Phone A's cellular network, never this network.

| Option | Notes |
|--------|-------|
| **A. Same Wi-Fi** (router or lab) | The simplest. Same Wi-Fi name, not a guest network, no AP/client isolation. |
| **B. Phone A's own hotspot** | The laptop joins it and uses Phone A's mobile data for ngrok. Keep Phone A plugged in. |
| **C. A classmate's hotspot** | Both phones join it. |

Checklist (the same for all options):

1. **Get on the network.** A: join the laptop and Phone A to the same Wi-Fi. B: hotspot on at Phone A, laptop joins. C: both join the classmate's hotspot.
2. **Laptop IPv4:** `ipconfig` (the Wi-Fi adapter). Set `LAN_IP` in `.env`. It can change after a router restart or a hotspot toggle: repeat steps 2, 3 and 5 then. On a router a DHCP reservation avoids it.
3. **Re-issue the broker certificate for that IP** (keeps the CA, so the app needs no rebuild; restarts Mosquitto):
   `bash infra/reissue-server-cert.sh <laptop-ip>`
4. **Windows Firewall:** allow inbound TCP 8883 (an administrator PowerShell, run once):
   `New-NetFirewallRule -DisplayName "JeepTrack MQTT 8883" -Direction Inbound -Protocol TCP -LocalPort 8883 -Action Allow`
5. **Phone A settings:** `uri` is `ssl://<laptop-ip>:8883` (paste the settings line, see above).
6. **Server and tunnel:** from `server`, `npm start` (this branch has `/api/sms-ingest`; `SMS_INGEST_KEY` is set in `.env`). In another terminal `ngrok http 8080`.
7. **Reachability check:** open `http://<laptop-ip>:8080/healthz` in Phone A's browser. It should show `{"ok":true}`. If it does not load, the app will not connect either (isolation, different network, or the firewall; allow Node.js on private networks if Windows asks).
8. **Phone B (gateway):** forwarder app with the rule pointing at the ngrok URL (`docs/sms-fallback.md`, "Gateway phone"), on its own mobile data. Its number is the `gateway` in Phone A's settings.
9. **Phone A:** open the app, tap **Start**, grant location, notifications and SMS when asked. Set the app's battery to Unrestricted. Go outside or near a window; indoors GPS may have no fix (the network provider gives a coarse one).

Not tested on a real phone: that Phone A reaches the laptop over any of these networks (the emulator test used the emulator's own route to the laptop). If the app stays **MQTT: not connected**, check in this order: the IP in the settings, the certificate re-issued for that IP, the firewall rule, then whether the network isolates its clients.

## The three demo checks

1. Phone A shows **Running | MQTT: connected**, and jeep 202 moves on the map (`http://localhost:8080/`) within about 5 s. It reads "off route" if Phone A is not on the Lyceum–Grand Terminal line; that is expected.
2. Switch **Simulate dead zone** on. The app shows `MQTT: not connected` and **Unsent** climbs. After about 20 s the first SMS leaves (**SMS sent today: 1**), Phone B forwards it, the server logs `sms_stored` with `delay_s`, and the marker reads `202 · via SMS`.
3. Switch it off. MQTT reconnects, **Unsent** returns to 0 and the missed points arrive as `batch` rows:
   `docker exec -it jeeptrack-db-1 psql -U jeeptrack -c "SELECT source, count(*), count(DISTINCT seq) FROM positions WHERE jeep_id = 202 GROUP BY source"` shows `mqtt`, `sms` and `batch` rows with no duplicate `seq`.

## What was verified, and what was not

Verified in the Android emulator (API 35, MQTT over the broker's plain local listener at `tcp://10.0.2.2:1883`): reports every 10 s as `source='mqtt'`; with the dead-zone switch on, MQTT down, reports queued and one SMS sent (the emulator accepts the text, nothing receives it); with it off, MQTT back, queue empty, 8 `batch` rows, 15 rows with 15 distinct `seq`; a kill and restart continued the `seq` without a repeat.

**Not verified:** TLS to the broker from a real phone, the real SMS to Phone B and `delay_s` over the real network, Phone A reaching the laptop over a real network, background behaviour with the screen off, and the **Paste settings** button itself (the emulator run wrote the settings directly).

## Testing in the emulator

`avdmanager` can create an AVD from the installed API 35 system image. The emulator reaches the laptop's loopback with `10.0.2.2`, so use `tcp://10.0.2.2:1883` as the `uri` (the broker's plain listener, local only). `adb emu geo fix <lon> <lat>` sets the location (repeat it; the app ignores a location older than 2 minutes). The service is not exported, so start it with the **Start** button.
