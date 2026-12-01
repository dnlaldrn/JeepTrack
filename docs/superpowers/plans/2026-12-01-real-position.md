# Real jeepney position Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Show a real iPhone's live position (via OwnTracks) on the commuter PWA even when it is off the route, and replace the fake route and stops with a Lyceum → Grand Terminal route taken from the city jeepney line map.

**Architecture:** A new `POST /api/owntracks` endpoint maps OwnTracks JSON to the existing position row and reuses `insertPositions` plus the `position` event. `EtaEngine.update` stops discarding off-route or low-accuracy points. It keeps them as `on_route:false` jeeps that are shown but excluded from ETAs. A one-off Python script rebuilds `data/route.geojson` and `data/stops.csv`.

**Tech Stack:** Node 24 (ES modules, `node:test`), Express 5, PostGIS, plain JS web, Python 3 (stdlib only for the route script).

**Spec:** `docs/superpowers/specs/2026-12-01-real-position-design.md`

**Execution note:** do not `git commit` unless the user asks. `server/scripts/bootstrap-broker.js` and `docs/run.md` already have uncommitted changes that are not part of this work, so leave them alone.

## Global Constraints

- Jeep id for the real phone: `201`. `positions.source` value: `'http'`. `seq` = OwnTracks `tst` (unix seconds).
- Basic-auth password comes from env `OWNTRACKS_PASSWORD`. If it is unset, the endpoint is not mounted and a log line says so.
- OwnTracks always gets `200` with body `[]` for any accepted request (including ignored message types).
- On-route behaviour for existing simulator jeeps must not change. Existing tests that do not concern off-route handling stay green.
- ETA eligibility: `accuracy_m <= 30`. Route match distance: `<= 40 m` (existing constants).
- Stops and route stay `verified=false`. Grand Terminal is the last stop. Stop ids are 1..9 in route order.
- No new npm dependencies. No commits.

## Review Focus

- OwnTracks sends non-location types (`lwt`, `transition`, `waypoint`, `card`): reply `200 []`, store nothing. (Task 2)
- Missing or wrong Basic-auth password: `401`, nothing stored. (Task 2)
- Garbage coordinates (string, out of range, missing `tst`): `400`, nothing stored. (Task 2)
- OwnTracks resends the same fix (retry): `200 []`, not emitted twice. (Task 2)
- `acc`, `vel`, `cog` missing from the payload: still accepted. (Task 2)
- A jeep goes on-route → off-route → on-route: no bogus speed sample, and ETAs return when it is back on the route. (Task 1)
- A late (older `ts`) point arriving after an off-route point is still ignored. (Task 1)

---

### Task 1: Show off-route positions (engine, API, web)

**Files:**
- Modify: `server/src/eta.js:32-67` (`update`, `view`, `visible`, `etasForStop`)
- Modify: `server/test/eta.test.js:80-90` (the two "ignored" tests)
- Modify: `server/test/api.test.js:104-115` (the "ignored position (off-route) is not broadcast" test)
- Modify: `web/app.js:21-35` (`jeepIcon`)
- Modify: `web/styles.css:55` (add `.jeep-icon.off-route`)

**Interfaces:**
- Produces: `EtaEngine.update(row, nowMs)` now returns a view for every non-late row. The view is `{jeep_id, lat, lon, route_m, speed, last_seen, stale, on_route}`, where `route_m` is `null` when `on_route` is `false`. `jeeps(nowMs)` includes off-route jeeps; `etasForStop` never lists them.
- Consumes: `projectToRoute(route, lat, lon) -> {routeM, distM}` from `server/src/geo.js`.

- [ ] **Step 1: Write the failing tests** in `server/test/eta.test.js`. Replace the two "ignored" tests with:
  - `point more than 40 m off the route is shown as off-route with no ETA`: update with a row 50 m east of 500 m. Assert the view has `on_route === false`, `route_m === null`, `jeeps(T0)` contains jeep 101, and `etaTo(e, 3, T0) === undefined`.
  - `non-eta-eligible point (accuracy > 30 m) is shown as off-route`: on-route position with `eta_eligible: false, accuracy_m: 45`. Same assertions.
  - `on-route → off-route → on-route restores ETA and adds no speed sample`: updates at 500 m (T0), 50 m off (T0+10 s), 600 m (T0+20 s, `speed_mps: 5`). Assert `on_route === true` on the last view, `etaTo(e, 3, T0+20_000)` is defined, and `e.segmentSpeed(0, T0+20_000)` is within 0.01 of `DEFAULT`.
  - `late point after an off-route point is still ignored`: off-route at T0, then a row with ts T0−5 s returns `null`.
  - Existing late-point test (`:66`) stays unchanged.
- [ ] **Step 2: Update `server/test/api.test.js`**: the off-route test now expects a `pos` message with `on_route === false` over the WebSocket, and `/api/jeeps` lists it with `on_route: false`. `/api/etas?stop_id=3` still must not list it.
- [ ] **Step 3: Run** `cd server && node --test test/eta.test.js test/api.test.js`. Expected: the new/changed tests FAIL.
- [ ] **Step 4: Implement in `eta.js`.** In `update`, keep the late-point check first. Then:
  - `const m = row.eta_eligible ? projectToRoute(...) : null;`
  - `onRoute = m !== null && m.distM <= MAX_MATCH_DIST_M`.
  - If not `onRoute`, set state `{ routeM: null, onRoute: false, lastTs, lastSeen, lat, lon, speed }` and return the view.
  - The speed-sample block runs only when `prev?.onRoute`.
  - On-route state gets `onRoute: true`.
  - `view` adds `on_route: st.onRoute` and `route_m: st.routeM`.
  - `visible()` stays as is for `jeeps()`. `etasForStop` filters `st.onRoute` first.
- [ ] **Step 5: Implement the web label.** In `jeepIcon`, off-route jeeps use class `jeep-icon off-route` and label `"<id> · off route"` (stale text takes precedence only when also stale: `"<id> · off route · Nm ago"`). Style `.jeep-icon.off-route`: dashed border and a distinct background. Do not rely on color alone.
- [ ] **Step 6: Run** `cd server && npm test` and `cd web && npm test`. Expected: all PASS.

---

### Task 2: OwnTracks endpoint

**Files:**
- Create: `infra/db/migrations/003_source_http.sql`
- Create: `server/src/owntracks.js`
- Create: `server/test/owntracks.test.js`
- Modify: `server/src/index.js` (mount the route before `express.static`)
- Modify: `.env.example` (add `OWNTRACKS_PASSWORD=change-me`)

**Interfaces:**
- Produces: `ownTracksRow(msg: object, jeepId: number) -> row | null`. It returns `null` for non-location types and throws `Error` with `.status = 400` for invalid location payloads. The row is `{jeep_id, seq, ts: Date, lat, lon, speed_mps, heading_deg, accuracy_m, source: 'http'}`.
- Produces: `ownTracksHandler({ password, jeepId, insert, emit }) -> (req, res) => Promise<void>`. `insert` is `(rows) => Promise<rows>` (shape of `insertPositions` bound to a pool). `emit` receives `{...row, eta_eligible}`.
- Consumes: `insertPositions(pool, rows)` from `server/src/db.js`; the `position` event on the shared `EventEmitter` in `index.js`.

- [ ] **Step 1: Migration** `003_source_http.sql`: drop `positions_source_check` if it exists and re-add it as `CHECK (source IN ('mqtt','batch','sms','http'))`.
- [ ] **Step 2: Write failing tests** in `server/test/owntracks.test.js`, with a fake `insert` and `emit` and a minimal `req`/`res` (`headers.authorization`, `body`; `res.status(n).json(x)`), covering:
  - `valid location is stored, emitted and answers 200 []`: body `{_type:'location', lat:13.7633, lon:121.065, tst:1794000000, acc:12, vel:36, cog:90}`. Assert row `jeep_id 201`, `seq 1794000000`, `speed_mps 10`, `heading_deg 90`, `accuracy_m 12`, `source 'http'`; emitted `eta_eligible === true`.
  - `acc 45 is emitted with eta_eligible false`.
  - `missing acc, vel, cog still accepted` (defaults 0).
  - `non-location types (lwt, transition, waypoint, card) answer 200 [] and store nothing`.
  - `wrong password and missing header answer 401 and store nothing`.
  - `lat 91, lon "x", and missing tst answer 400 and store nothing`.
  - `duplicate (insert returns []) answers 200 [] and does not emit`.
  - `insert throws → 500` (so OwnTracks queues and retries).
- [ ] **Step 3: Run** `cd server && node --test test/owntracks.test.js`. Expected: FAIL (module missing).
- [ ] **Step 4: Implement `owntracks.js`.** Basic auth: decode the header, compare the password with `crypto.timingSafeEqual` (compare equal-length buffers; length mismatch is a failure). Validate: `Number.isFinite(lat) && |lat| ≤ 90`, same for lon with 180, and `Number.isInteger(tst) && tst > 0`. `vel` is km/h, so `speed_mps = vel / 3.6`. Respond `res.status(200).json([])`.
- [ ] **Step 5: Wire in `index.js`.** If `process.env.OWNTRACKS_PASSWORD`, then `api.app.post('/api/owntracks', express.json({ limit: '10kb' }), ownTracksHandler({ password, jeepId: 201, insert: (rows) => insertPositions(pool, rows), emit: (row) => emitter.emit('position', row) }))`, placed before the static middleware. Otherwise `log('owntracks_disabled', …)`. Import `insertPositions` from `./db.js`.
- [ ] **Step 6: Run** `cd server && npm test`. Expected: all PASS.

---

### Task 3: Real route and stops (Lyceum → Grand Terminal)

**Files:**
- Create: `data/build_route_from_map.py`
- Modify (generated): `data/route.geojson`, `data/stops.csv`
- Modify: `docs/open-questions.md` §1 (point it at the new source)

**Interfaces:**
- Produces: `data/stops.csv` with columns `stop_id,name,lat,lon,order,verified` and 9 rows, in this order: Lyceum, Batangas Medical, Don Ramos, SSS Batangas, De Joya Compound, Water District Alangilan, SM Hypermarket, Balagtas Rotonda, Batangas City Grand Terminal. All `verified=false`.
- Produces: `data/route.geojson`, a `FeatureCollection` with one `LineString` feature (same shape as today), whose `properties.source` says it was derived from the schematic line map.

- [ ] **Step 1: Write `build_route_from_map.py`** using stdlib only, reusing the `get`, `geocode`-style helpers' pattern from `data/fetch_route.py`:
  - Geocode (Nominatim, 1.1 s apart, UA `jeeptrack-dev (CS312 student project)`):
    - `Lyceum of the Philippines University Batangas`
    - `Batangas Medical Center Batangas City`
    - `Don Ramos Batangas City`
    - `De Joya Compound Batangas City`
    - `SM Hypermarket Batangas City`
    - `Balagtas Rotonda Batangas City`
    - `Batangas City Grand Terminal`
  - Hard-code Water District Alangilan at `13.7880832, 121.0693242`.
  - OSRM driving route through the 8 geocoded points in order (not SSS).
  - Place **SSS Batangas** at the route point midway (by route distance) between the De Joya and Don Ramos projections onto the route.
  - Write both files. Print each stop with its distance along the route. Exit non-zero if distances along the route are not strictly increasing, or if the route is longer than 2.5× the straight-line sum between consecutive waypoints (a sign of a detour).
- [ ] **Step 2: Run** `python data/build_route_from_map.py`. Expected: 9 stops printed, strictly increasing, route length plausible (about 4–6 km).
- [ ] **Step 3: Load into the DB:** `docker compose -f infra/docker-compose.yml --env-file .env up -d --wait`, then `cd server && node --env-file=../.env scripts/load-route.js`. Expected: `loaded route … and 9 stops`.
- [ ] **Step 4: Check simulator and kiosk assumptions.** Grep `simulator/`, `web/kiosk.js`, `eval/` for hard-coded stop counts (`15`), stop ids, or the name "Alangilan". Fix anything that would break with 9 stops. Run `(cd simulator && ../.venv/Scripts/python -m pytest)`. Expected: PASS.
- [ ] **Step 5: Map check.** Start the server, open `http://localhost:8080/`, and confirm the route and nine stops render and follow roads. Screenshot for the user if a browser tool is available. Otherwise print the coordinates.

---

### Task 4: Run it end to end and write the demo notes

**Files:**
- Create: `docs/real-phone.md`

- [ ] **Step 1: Migrate and register:** `cd server && npm run migrate`, then `node --env-file=../.env scripts/add-jeep.js --id 201 --plate REAL-PHONE`. Expected: `applied 003_source_http.sql`; jeep 201 registered. Set a real `OWNTRACKS_PASSWORD` in `.env`.
- [ ] **Step 2: Smoke-test with curl** while `npm start` is running. POST an OwnTracks-shaped JSON (a point on the route, then a point far off the route) with Basic auth. Expected: `[]` both times; `/api/jeeps` lists jeep 201 with `on_route` true then false; the PWA shows an "off route" marker; a wrong password returns 401.
- [ ] **Step 3: Run all suites:** `cd server && npm test`, `cd web && npm test`, `(cd simulator && ../.venv/Scripts/python -m pytest)`, and `cd server && npm run test:integration`. Expected: all PASS. Report any failures verbatim.
- [ ] **Step 4: Write `docs/real-phone.md`:** how to start the tunnel (`cloudflared tunnel --url http://localhost:8080`), the exact OwnTracks iOS settings (Mode HTTP, URL `<tunnel>/api/owntracks`, user any, password from `.env`, Move mode, short interval, location permission "Always"), tonight's checklist (marker stays live while stationary, gray after 60 s?), and the fallbacks (run the simulator, curl a fix).
- [ ] **Step 5: Report** what was verified and what was not (the real iPhone and the tunnel cannot be tested from here).
