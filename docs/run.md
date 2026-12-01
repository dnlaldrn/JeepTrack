# Running JeepTrack locally

This guide covers what is built so far (stages 0–5): broker + database, server (ingest, ETA, API), fleet simulator, commuter PWA and kiosk.
A minimal Android driver app (stages 6–8, jeep 202) exists: build, install and the hotspot demo setup are in `docs/driver-app.md`, and the SMS fallback is in `docs/sms-fallback.md`. The simulator still stands in for the 10-jeep fleet.

Commands are for **Git Bash on Windows** (that's what the repo is developed on). On macOS/Linux, replace `.venv/Scripts/` with `.venv/bin/`.
**Windows PowerShell 5.1** doesn't support `&&`, `( … )` subshells or `touch`. Use Git Bash for the setup and test sections. The "Run the app" and "Day-to-day" commands work in PowerShell as written.

## Prerequisites

- Docker Desktop (running)
- Node.js 20+
- Python 3.11+
- Git Bash (provides `bash` and `openssl` for the cert script)
- JDK 21: only for the Kotlin protocol tests

## First-time setup

Run from the repo root.

```bash
# 1. Config. Edit .env: set LAN_IP to this PC's LAN IP and replace both "change-me" passwords
#    (POSTGRES_PASSWORD must match the password inside DATABASE_URL).
[ -f .env ] || cp .env.example .env              # never overwrite an existing .env

# 2. Dev TLS certs for the broker (written to infra/certs/, gitignored). On a new network (e.g. a phone hotspot) use
#    `bash infra/reissue-server-cert.sh <laptop-ip>` instead: it keeps the CA, so a CA bundled in the driver app stays valid.
#    Re-running makes a NEW CA, so phones that trusted the old one stop connecting.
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

# 6. Register simulator jeeps 101–110 (writes simulator/.fleet.json)
.venv/Scripts/python simulator/seed_fleet.py
```

Optional check: `bash infra/smoke.sh` should print `3 passed, 0 failed`.

## Run the app

Terminal 1, the server (ingest + ETA engine + API + static web app):

```bash
cd server
npm start
```

Terminal 2, the simulated fleet:

```bash
.venv/Scripts/python simulator/replay.py --jeeps 10 --interval 10 --minutes 30
```

Then open:

| Page | URL |
|------|-----|
| Commuter app | http://localhost:8080/ |
| Terminal kiosk | http://localhost:8080/kiosk.html |
| Health | http://localhost:8080/healthz |
| API | `/api/stops`, `/api/route`, `/api/jeeps`, `/api/etas?stop_id=15` |

Jeep markers should start moving within ~10 s.

### Useful simulator options

```bash
--dead-zone 500:1500                      # stop publishing between 500 m and 1500 m, send a batch on exit
--mode trace --trace my.csv --speedup 10  # replay a recorded CSV (ts,lat,lon,speed,heading,accuracy)
--jeep-id 104                             # trace mode: which fleet jeep to replay as
```

## Day-to-day

After the first-time setup you only need:

```bash
docker compose -f infra/docker-compose.yml --env-file .env up -d --wait
cd server
npm start
# in another terminal, from the repo root:
.venv/Scripts/python simulator/replay.py --jeeps 10 --minutes 30
```

Stop the containers with `docker compose -f infra/docker-compose.yml down` (data is kept in Docker volumes; add `-v` to wipe it).

## Tests

```bash
(cd server && npm test)                                  # unit
(cd server && npm run test:integration)                  # needs the containers up
(cd web && npm test)
(cd protocol/js && npm test)
.venv/Scripts/python -m pytest protocol/python
(cd simulator && ../.venv/Scripts/python -m pytest)
(cd protocol/kotlin && ./gradlew test)                   # needs JDK 21
```

ETA accuracy against simulator ground truth (server running, simulator started ~90 s earlier with `--minutes 35`):

```bash
.venv/Scripts/python eval/eta_accuracy.py --minutes 30
```

## Registering a real device

```bash
cd server
node --env-file=../.env scripts/add-jeep.js --id 201 --plate ABC-123
```

This prints the MQTT user, token and SMS key **once**. Phones connect to `mqtts://<LAN_IP>:8883` and must trust `infra/certs/ca.crt`.

## Troubleshooting

- **Port 5434 or 8883 already in use:** another project is using it. Stop that project, or change the host port in `infra/docker-compose.yml` and `DATABASE_URL`.
- **`password authentication failed for user "jeeptrack"`:** Postgres keeps the password it was first created with, so editing `POSTGRES_PASSWORD` later has no effect. To make the database match `.env`, run `docker exec -it jeeptrack-db-1 psql -U jeeptrack -c "ALTER USER jeeptrack PASSWORD '<value from .env>'"`. Then re-run `bootstrap-broker.js`.
- **Server can't connect to MQTT:** run `bootstrap-broker.js` again (step 4). Also check that `infra/certs/ca.crt` exists.
- **Phones get TLS errors:** `LAN_IP` changed. Update `.env`, re-run `bash infra/gen-certs.sh`, then `docker compose -f infra/docker-compose.yml restart mosquitto`.
- **Map is blank on first load:** Leaflet and the OSM tiles come from the internet, so the first visit needs a connection.

More detail per component: `stage-0.md` … `stage-5.md`, the ETA algorithm in `eta.md`, and known data gaps in `open-questions.md`.
