# Showing a real phone as a jeepney

A real iPhone running **OwnTracks** posts its GPS to the server. It shows on the map as jeep **201**. It does not need to be on the route or moving.

- On the route: normal marker, and it gets ETAs.
- Off the route, or GPS accuracy worse than 30 m: orange marker labelled "201 · off route", no ETAs.

## Option B: use the laptop itself (no phone, no tunnel)

If OwnTracks can't be installed, the laptop sends its own location as jeep 201.

1. Windows Settings → Privacy & security → **Location**: turn location services on, and allow desktop apps / your browser.
2. Restart the server (`cd server; npm start`), then open **http://localhost:8080/laptop.html** in Chrome or Edge.
3. Paste the `OWNTRACKS_PASSWORD` value from `.env`, click **Start sending**, and **Allow** the browser's location prompt.
4. The page shows your coordinates and accuracy and resends every 10 s. Keep the tab open and visible (background tabs get throttled). Open `http://localhost:8080/` in another window to watch the marker.

A laptop usually locates itself from Wi-Fi, so accuracy is often 20–500 m. Anything worse than 30 m, or more than 40 m from the route, shows as the orange "off route" marker. That is the honest position of the laptop, not a fault. Use a different laptop browser tab for the map, and use the phone (option A) if you need an on-route marker.

## One-time setup (already done on this PC)

- Migration `003_source_http.sql` applied (`npm run migrate`).
- Jeep 201 registered (`add-jeep.js --id 201 --plate REAL-PHONE`).
- `OWNTRACKS_PASSWORD` is set in `.env` (the password for the phone; `.env` is gitignored).
- Route and stops rebuilt by `python data/build_route_from_map.py` and loaded with `node --env-file=../.env scripts/load-route.js`.

## Demo day

1. **Restart the server** so it has the new code (it is not hot-reloaded): stop the old `npm start`, then
   `docker compose -f infra/docker-compose.yml --env-file .env up -d --wait`, `cd server`, `npm start`.
2. **Make the server reachable from the phone's mobile data.** In another terminal:
   `ngrok http 8080`. It prints an `https://….ngrok-free.app` URL. (If you use `cloudflared` instead: `cloudflared tunnel --url http://localhost:8080`.) The URL changes every time the tunnel restarts.
   If the phone is on the same Wi-Fi as the laptop, you can try `http://<LAN_IP>:8080` instead, but iOS may refuse plain HTTP, so use the tunnel.
3. **OwnTracks (iOS) → Settings:**
   - Connection → Mode: **HTTP**.
   - URL: `https://<tunnel host>/api/owntracks`
   - Authentication on. User: anything (e.g. `phone`). Password: the `OWNTRACKS_PASSWORD` value from `.env`.
   - Location permission: **Always** (iOS Settings → OwnTracks → Location).
   - Monitoring: **Move** mode, with the shortest interval and displacement you can set.
4. Open `http://localhost:8080/` and the kiosk at `/kiosk.html`. Tap OwnTracks' **report location** (upload arrow) once. The marker should appear within a few seconds.

## Check tonight (these were not tested with a real iPhone)

- Does the marker keep updating while the phone is **stationary**? The real phone (jeep 201) turns gray ("Nm ago") only after 30 min without a fix, and disappears after 2 h. Simulator jeeps keep 60 s and 10 min. A parked phone should therefore stay live; tap **report location** before presenting to be sure.
- Does the phone reach the tunnel URL from mobile data? Open `https://<tunnel host>/healthz` in the phone's browser first. It should show `{"ok":true}`.

## Fallbacks

- No phone or no network: the simulator still works.
  `.venv/Scripts/python simulator/replay.py --jeeps 10 --interval 10 --minutes 30` (jeeps start at Lyceum).
- Fake the phone with curl (replace the password, URL and timestamp):
  ```bash
  curl -u phone:<password> -H 'Content-Type: application/json' \
    -d '{"_type":"location","lat":13.7747763,"lon":121.0663088,"tst":'$(date +%s)',"acc":8,"vel":0}' \
    https://<tunnel host>/api/owntracks
  ```

## Route and stops

`data/route.geojson` and `data/stops.csv` come from the unofficial Batangas City jeepney line map in `data/`, not from a survey, so every stop is `verified=false`.
Lyceum → Batangas Medical → Don Ramos → SSS Batangas → De Joya Compound → Water District Alangilan → SM Hypermarket → Balagtas Rotonda → Grand Terminal.

- The road path is OSRM's driving route through four anchor stops (Lyceum, SM Hypermarket, Balagtas Rotonda, Grand Terminal). The other five are snapped onto it.
- Batangas Medical and De Joya Compound sit 183 m and 246 m from the highway in OpenStreetMap, so their markers are shown at the highway point beside them.
- SSS Batangas was not found in OpenStreetMap. It is placed midway between De Joya and Don Ramos.
- The map doesn't show direction of travel. Grand Terminal is the last stop.
- To change a stop, edit `data/stops.csv` (same columns) and re-run `load-route.js`.
