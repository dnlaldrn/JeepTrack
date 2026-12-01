# Real jeepney position for the demo — Design (short)

Date: 2026-12-01. Demo: 2026-12-02. Size: small change (about one evening).

## Intent
The demo should show the position of a real phone acting as a jeepney, live on the commuter PWA and kiosk, instead of only simulator jeeps. The jeep may be stationary. It does not have to be on the route.

## Goals
- A real iPhone sends its GPS position every few seconds. It appears on the map within seconds and keeps updating.
- The marker is visible when the phone is off the route. It is labelled "off route, no ETA".
- Simulator jeeps keep working. The demo can show both.

## Non-goals
- Android driver app, SMS fallback, offline buffer (stages 6–8).
- Verified route or stop coordinates. The route and stops come from the schematic map in `data/` (see Design), so they stay `verified=false`. The stretch beyond Lyceum (the loop through Hilltop, Lawas, BatSU, Cuta, Bago, CitiMart) is not modelled.
- ETAs for off-route or stationary real jeeps.
- Authenticating other clients, or hardening beyond one shared secret.

## Constraints
- The server, broker and DB run on the presenter's laptop. A phone on mobile data cannot reach a LAN address, so the server needs a public HTTPS URL (Cloudflare quick tunnel, no account).
- iOS gives a background app GPS only with "Always" location permission. A browser page on iOS is unreliable with the screen off.

## Approaches considered
1. **Browser page on the phone** (`navigator.geolocation` to an endpoint). No install, but iOS throttles it when the screen locks or the tab is in the background. Rejected.
2. **OwnTracks iOS app, HTTP mode, posting to a new endpoint. Chosen.** It is a maintained app that keeps reporting in the background, and it needs no new client code. The server gets one endpoint and some changes to how the ETA engine treats off-route points.
3. **Record a real ride and replay it.** The most reliable, but not live. Kept as an optional backup, not the plan.

## Design
**Route and stops (Lyceum → Batangas City Grand Terminal)**
- Source: `data/505112931_…_n.jpg`, the unofficial Batangas City jeepney line map (schematic, no coordinates, no exact roads). Your choice: Lyceum to Grand Terminal.
- Stops, in order, read off the blue "Alangilan" line: Lyceum, Batangas Medical, Don Ramos, SSS Batangas, De Joya Compound, Water District Alangilan, SM Hypermarket, Balagtas Rotonda, Batangas City Grand Terminal (9 stops, Grand Terminal last, as today).
- Coordinates come from OpenStreetMap (Nominatim). A lookup on 2026-12-01 found 8 of 9, with latitudes in the expected order. My calls: SSS Batangas was not found, so it is placed on the route between De Joya and Don Ramos. Water District Alangilan has two matches, so I use the one on National Highway 4.
- Route geometry: the OSRM road path through those points in order, replacing today's two-endpoint path. `data/fetch_route.py` gets `--waypoints` (or a stop list) instead of "15 evenly spaced stops".
- Output replaces `data/route.geojson` and `data/stops.csv` (same columns, `verified=false`). Re-run `server/scripts/load-route.js`.
- The simulator needs no change: it reads the route and stops from the same files. The jeeps will start at Lyceum.
- I'll show you the route and stops on a map before you present, so you can move any pin that is wrong.

**Server**
- `POST /api/owntracks` accepts OwnTracks `{_type:"location", lat, lon, tst, acc, vel, cog}`.
  - Auth is HTTP Basic, with the password taken from `OWNTRACKS_PASSWORD` in `.env`. The request is rejected with 401 otherwise.
  - Non-location types are ignored. It always replies `200 []`, which is what OwnTracks expects.
  - Maps to the same row shape as `toRow`: `jeep_id` is a fixed registered id (201), `seq` is `tst`, `speed_mps` is `vel / 3.6`, and `source` is `'http'`.
  - Reuses `insertPositions`, then emits `position`, the same path MQTT takes.
- Migration `003` adds `'http'` to the `positions.source` check.
- Register jeep 201 once (`add-jeep.js` already exists).

**ETA engine (`server/src/eta.js`)**
- A point more than 40 m off the route, or with accuracy over 30 m, no longer returns `null`. It returns a view with `on_route: false`, with `route_m` null. It is stored in state and shown, but never feeds segment speeds or ETAs.
- `etasForStop` skips jeeps that are not on the route.
- On-route points behave exactly as today.

**Web (`web/app.js`)**
- `on_route: false` markers get an "off route" label, in addition to the existing stale styling. Color is not the only cue.
- The stop's ETA list is unchanged, and the real jeep is simply absent from it.

**Run on demo day**
- `cloudflared tunnel --url http://localhost:8080` prints an `https://…trycloudflare.com` URL.
- In OwnTracks: Mode = HTTP, URL = `<tunnel>/api/owntracks`, user = any, password = `OWNTRACKS_PASSWORD`. Set Move mode and a short interval.
- Add a short section to `docs/run.md`.

## Calls I made (not yours)
- jeep id 201, `source='http'`, Basic auth with a shared secret, `seq = tst`.
- Off-route points and points with accuracy over 30 m are shown but give no ETA, rather than being hidden.

## Risks to check tonight on the real phone
- The OwnTracks iOS interval when stationary. If it sends too rarely, the marker turns gray after 60 s, and it is hidden after 10 min. Mitigation is Move mode with a short interval. If that isn't enough, I'll raise the stale threshold for `http` jeeps.
- Tunnel URL changes on each restart, so the phone must be re-pointed.
- Venue Wi-Fi may block the tunnel. Keep the phone on mobile data, and keep the simulator as the fallback.

## Left open (builder's call, or yours)
- Whether to later replace the map-derived route and stops with a recorded ride. Optional, not part of this change.
- The map doesn't show direction of travel. I keep the current convention (Grand Terminal last). The kiosk's "outbound" column stays "not tracked yet".
- Tests: unit tests for the endpoint (auth, mapping, ignored types) and for off-route handling in the engine. Existing ETA tests that expect `null` for off-route points will be updated.
