# GSM SMS Fallback Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A simulated jeepney in a dead zone sends one `JT1:` SMS per minute (through a real Android sender and gateway phone, or straight to the server), and the map keeps showing it with a "via SMS" label.

**Architecture:** A new Express handler `POST /api/sms-ingest` (same shape as `owntracks.js`) decodes and verifies the SMS with the existing `smsDecode`, inserts with `source='sms'`, and emits the usual `position` event. The ETA engine gets longer stale windows for SMS points. The simulator gets an SMS sender (`direct` to the server, or `phone` through the SMS Gateway for Android cloud API on Phone B). Phone A forwards received SMS to the server with an off-the-shelf webhook app.

**Tech Stack:** Node 20+ ESM, Express 5, `node:test`; Python 3 (stdlib `urllib` only), pytest; no new dependencies.

**Spec:** `docs/superpowers/specs/2026-12-01-sms-fallback-design.md`

## Global Constraints

- SMS text is `JT1:<base64url(report)>:<base64url(hmac8)>`, 54 chars, per `protocol/SPEC.md`. Use `smsDecode` / `sms_encode`; do not re-implement the codec.
- Reject `ts` older than 15 min (900 s) or more than 2 min (120 s) ahead.
- Stored rows use `source = 'sms'` (already allowed by `001_init.sql`; no migration).
- ETA-eligible only when `accuracy_m <= 30`, like the other ingest paths.
- SMS jeeps: stale after 150 000 ms, hidden after 600 000 ms. All other sources keep today's windows.
- Secrets (`SMS_INGEST_KEY`, `SMS_GATEWAY_USER`, `SMS_GATEWAY_PASS`, `SMS_GATEWAY_NUMBER`) live only in `.env` (gitignored). Never on a command line, in a log, or in git. `.env.example` holds placeholders only.
- Only simulated positions may go through the third-party SMS cloud (`api.sms-gate.app`).
- Permanent SMS rejections answer HTTP 200 `{ok:false, reason}` and are logged. Transient DB failure answers 500. Wrong key answers 401. Malformed body answers 400.
- Python simulator: standard library only. Server: no new npm packages.

## Review Focus

1. Forwarder apps may add whitespace or a trailing newline to the text, and `smsDecode` checks the prefix before trimming. A padded but valid SMS must still be accepted (Task 1 test).
2. The forwarder retries on any non-2xx, and carriers can deliver a text twice. The same SMS twice must store one row and answer 200 both times (Task 1 test).
3. An SMS can arrive after a newer MQTT point. It must not move the marker backwards or change its stale window (Task 2 test).
4. A body that is not an object, or a `text` that is not a string or is huge, must give 400, not a crash (Task 1 test). With `SMS_INGEST_KEY` unset the route must not exist, never be open (Task 6 check).
5. A network error posting an SMS must not stop the simulator loop (Task 5 test).

---

## File Structure

| File | Change | Responsibility |
|------|--------|----------------|
| `server/src/sms.js` | create | `loadSmsKeys`, `smsIngestHandler`: auth, validate, decode, window check, insert, emit |
| `server/test/sms.test.js` | create | handler tests |
| `server/src/index.js` | modify | mount the route when `SMS_INGEST_KEY` is set |
| `.env.example` | modify | placeholders for the four SMS variables |
| `server/src/eta.js` | modify | SMS stale/hide windows, `source` in the view |
| `server/test/eta.test.js` | modify | SMS window tests |
| `web/app.js` | modify | "via SMS" label |
| `simulator/fleet.py`, `simulator/seed_fleet.py` | modify | store each jeep's `sms_key` |
| `simulator/tests/test_fleet_state.py` | modify | sms_key test |
| `simulator/sms_send.py` | create | `sms_text`, `SmsSender`, `direct_poster`, `phone_poster`, `load_env` |
| `simulator/tests/test_sms_send.py` | create | sender tests |
| `simulator/replay.py` | modify | `--sms` flags, send during dead zone |
| `docs/sms-fallback.md`, `docs/run.md` | create / modify | phone setup, run steps, checks |

---

### Task 1: `/api/sms-ingest` handler

**Files:**
- Create: `server/src/sms.js`
- Create: `server/test/sms.test.js`
- Modify: `server/src/index.js` (after the OwnTracks block, line 36)
- Modify: `.env.example`

**Interfaces:**
- Consumes: `smsDecode(text, keyFor)` and `smsEncode(report, key)` from `protocol/js/index.js`; `toRow(report, source)` from `server/src/ingest.js`; `insertPositions(pool, rows)` from `server/src/db.js`; `log` from `server/src/log.js`.
- Produces:
  - `loadSmsKeys(pool): Promise<Map<number, Buffer>>`, active jeeps only (`SELECT id, sms_key FROM jeepneys WHERE active`).
  - `smsIngestHandler({ key: string, loadKeys: () => Promise<Map<number, Buffer>>, insert: (rows) => Promise<row[]>, emit: (row) => void, now?: () => number }): (req, res) => Promise<void>`. Reads `req.query.key` and `req.body = { from, text, sentStamp }`.

- [ ] **Step 1: Write the failing tests** in `server/test/sms.test.js`, copying the `setup()` / `call()` stub style of `owntracks.test.js` (req `{ query: {key}, body }`). Fixture: `KEY = Buffer.alloc(32, 7)`, `NOW = 1_794_000_000_000`, `loadKeys` resolves `new Map([[101, KEY]])`, report `{version:1, jeep_id:101, seq:5, ts: NOW/1000 - 10, lat_e7:137633000, lon_e7:1210650000, speed_cms:500, heading_cdeg:9000, accuracy_dm:100, flags:2}`, `text = smsEncode(report, KEY)`. Tests (name → assertion):
  - `valid SMS is stored and emitted` → `{status:200, body:{ok:true, stored:1}}`; stored row has `jeep_id 101, seq 5, source 'sms'`; emitted row has `eta_eligible: true`.
  - `padded text is accepted` → text `" " + text + "\n"` gives `ok:true`, one row stored.
  - `duplicate SMS stores once` → `insert` returns `[]` on the second call; second answer is `{status:200, body:{ok:true, stored:0}}`, nothing emitted twice.
  - `wrong or missing key → 401`, nothing stored.
  - `bad prefix, bad format, bad CRC, bad HMAC, unknown jeep` → each `{status:200, body:{ok:false, reason}}` with reason `prefix`, `format`, `crc`, `hmac`, `unknown_jeep`; nothing stored. (CRC: flip a byte of the report before encoding the base64 part by hand; HMAC: encode with another key.)
  - `ts older than 900 s and ts more than 120 s ahead → reason 'window'`; `ts exactly 900 s old → accepted`.
  - `body not an object (null, array, string), text not a string, text longer than 200 chars → 400`.
  - `insert throws → 500` (so the forwarder retries).
  - `a logged reject never contains the key` (stub `log` is not needed: assert the response body does not contain the key string).

- [ ] **Step 2: Run to verify failure:** `cd server && node --test test/sms.test.js` → FAIL (`Cannot find module '../src/sms.js'`).

- [ ] **Step 3: Implement `server/src/sms.js`.** Order inside the handler: key check (`timingSafeEqual` on equal-length buffers, as in `owntracks.js`) → validate body (400) → `text.trim()` → `loadKeys()` → `smsDecode(text, (id) => keys.get(id))`, catching `ProtocolError` and answering 200 with `reason = e.code` and a `log('sms_reject', {reason})` → window check against `now()` (`reason: 'window'`) → `insert([toRow(report, 'sms')])` → if a row is new, `emit({...row, eta_eligible: row.accuracy_m <= 30})` and `log('sms_stored', {jeep_id, seq, delay_s: (now()/1000) - report.ts})`. `stored` in the response is the number of new rows. Any other exception: `log('sms_error', {message})` and 500.

- [ ] **Step 4: Run to verify pass:** `cd server && npm test` → all tests pass, including the new file.

- [ ] **Step 5: Mount the route.** In `server/src/index.js`, when `process.env.SMS_INGEST_KEY` is set, register `api.app.post('/api/sms-ingest', express.json({ limit: '10kb' }), smsIngestHandler({ key, loadKeys: () => loadSmsKeys(pool), insert: (rows) => insertPositions(pool, rows), emit: (row) => emitter.emit('position', row) }))`; otherwise `log('sms_ingest_disabled', { reason: 'SMS_INGEST_KEY not set' })`. Add to `.env.example`: `SMS_INGEST_KEY=change-me`, `SMS_GATEWAY_USER=`, `SMS_GATEWAY_PASS=`, `SMS_GATEWAY_NUMBER=`. Verify: `node --check server/src/index.js` exits 0.

- [ ] **Step 6: Commit**

```bash
git add server/src/sms.js server/test/sms.test.js server/src/index.js .env.example
git commit -m "feat(server): POST /api/sms-ingest verifies and stores SMS fallback positions"
```

---

### Task 2: SMS windows in the ETA engine

**Files:**
- Modify: `server/src/eta.js` (constructor line 10, `update` lines 37-39, `view` line 66)
- Modify: `server/test/eta.test.js`

**Interfaces:**
- Consumes: the `row` shape from Task 1 (`source: 'sms'`).
- Produces: `EtaEngine` options `smsStaleMs = 150_000`, `smsHideMs = 600_000`; every view gains `source: string`.

- [ ] **Step 1: Write the failing tests** (use the file's existing `engine()`, `row()`, `T0`):
  - `SMS jeep: stale after 150 s, hidden after 600 s` → update with `source:'sms'`; `jeeps(T0+149_000)[0].stale === false`, `jeeps(T0+151_000)[0].stale === true`, `jeeps(T0+599_000).length === 1`, `jeeps(T0+601_000).length === 0`, `jeeps(T0)[0].source === 'sms'`.
  - `an MQTT point after an SMS point goes back to the short windows` → SMS at `T0`, MQTT at `T0+60_000` (`row(600, T0+60_000)`); `jeeps(T0+60_000+61_000)[0].stale === true`.
  - `an SMS older than the live state is ignored` → MQTT at `T0+60_000`, then `update(row(300, T0, {source:'sms'}), …)` returns `null` and `jeeps()[0].source` is still `'mqtt'`.
  - `on-route SMS points still give ETAs` → `etaTo(e, 3, T0)` is defined for an SMS point at 500 m.

- [ ] **Step 2: Run to verify failure:** `cd server && node --test test/eta.test.js` → FAIL on the new tests.

- [ ] **Step 3: Implement.** Add the two options (default values above) and store them with the others. In `update`, choose `staleMs`/`hideMs` by `row.source`: `'http'` → existing http values, `'sms'` → the SMS values, else the defaults. Keep `source` in the state `base` and return it from `view`.

- [ ] **Step 4: Run to verify pass:** `cd server && npm test` → all pass (the existing http-window test must still pass).

- [ ] **Step 5: Commit**

```bash
git add server/src/eta.js server/test/eta.test.js
git commit -m "feat(eta): longer stale window for SMS fallback jeeps; expose source"
```

---

### Task 3: "via SMS" label on the map

**Files:**
- Modify: `web/app.js` (`jeepIcon`, lines 22-28)
- Modify: `web/sw.js` only if it has a cache version string

**Interfaces:**
- Consumes: `d.source` from Task 2 (it already reaches the browser: `api.js` spreads the whole view into `/api/jeeps` and the WebSocket `pos` messages).

- [ ] **Step 1: Implement.** In `jeepIcon`, add `if (d.source === 'sms') parts.push('via SMS')` before the stale entry, so the label reads e.g. `101 · via SMS · 3m ago`. The text is the cue, not a color.

- [ ] **Step 2: Bump the cache name in `web/sw.js` if it has one**, so phones don't serve the old `app.js`. Verify: `node --check web/app.js` exits 0.

- [ ] **Step 3: Commit**

```bash
git add web/app.js web/sw.js
git commit -m "feat(web): label jeeps reporting by SMS fallback"
```

---

### Task 4: Simulator keeps each jeep's SMS key

**Files:**
- Modify: `simulator/fleet.py` (`merge_seed`, line 25)
- Modify: `simulator/seed_fleet.py` (lines 19-26)
- Modify: `simulator/tests/test_fleet_state.py`

**Interfaces:**
- Produces: `merge_seed(existing: dict, tokens: dict, sms_keys: dict | None = None) -> dict`. With `sms_keys` (`{jeep_id_str: hex_str}`) each entry also gets `"sms_key"`; without it the result is exactly today's shape. A re-seed keeps `seq`.

- [ ] **Step 1: Write the failing test** `test_reseed_stores_sms_key`: `merge_seed({"101": {"token": "o", "seq": 7}}, {"101": "t"}, {"101": "ab12"}) == {"101": {"token": "t", "seq": 7, "sms_key": "ab12"}}`. The existing `test_reseed_keeps_seq_and_replaces_token` must stay unchanged and pass.

- [ ] **Step 2: Run to verify failure:** `cd simulator && python -m pytest tests/test_fleet_state.py -q` → the new test fails.

- [ ] **Step 3: Implement** `merge_seed` as specified. In `seed_fleet.py`, read `sms_key` from the same `add-jeep.js --json` output as the token, collect it into a second dict, and pass it as the third argument.

- [ ] **Step 4: Run to verify pass:** `cd simulator && python -m pytest -q` → all pass.

- [ ] **Step 5: Commit**

```bash
git add simulator/fleet.py simulator/seed_fleet.py simulator/tests/test_fleet_state.py
git commit -m "feat(simulator): keep each jeep's SMS key in .fleet.json"
```

---

### Task 5: SMS sender in the simulator

**Files:**
- Create: `simulator/sms_send.py`
- Create: `simulator/tests/test_sms_send.py`
- Modify: `simulator/replay.py` (imports; `main` args and setup; the `if in_dz:` branch, line 113)

**Interfaces:**
- Consumes: `fleet[jid]["sms_key"]` (hex) from Task 4; `jeeptrack_protocol.decode`, `sms_encode`, `sms_decode`.
- Produces in `sms_send.py`:
  - `GATEWAY_URL = "https://api.sms-gate.app/3rdparty/v1/messages"`
  - `sms_text(payload: bytes, key: bytes) -> str` — the SMS for a 28-byte report.
  - `class SmsSender(post: Callable[[str], None], interval_s: float = 60, clock=time.monotonic, spawn=None)` with `maybe_send(jeep_id: int, text: str) -> bool`. The first call per jeep sends; later calls send only when `interval_s` has passed for that jeep. `spawn(fn)` runs `fn` (default: a daemon thread). Any exception from `post` is caught and printed; `maybe_send` still returns whether it tried.
  - `direct_poster(base_url: str, key: str) -> Callable[[str], None]` — POST JSON `{"from": "+sim", "text": text, "sentStamp": <ms>}` to `<base_url>/api/sms-ingest?key=<url-quoted key>`, 5 s timeout.
  - `phone_poster(user: str, password: str, number: str, url: str = GATEWAY_URL) -> Callable[[str], None]` — POST `{"textMessage": {"text": text}, "phoneNumbers": [number]}` with HTTP Basic auth, 5 s timeout.
  - `load_env(path) -> dict` — reads `KEY=VALUE` lines, ignores blanks and `#` comments; values may be unquoted only.

- [ ] **Step 1: Write the failing tests** in `simulator/tests/test_sms_send.py`:
  - `test_sms_text_round_trips`: `sms_decode(sms_text(payload, KEY), lambda i: KEY)["jeep_id"] == 101`, and `len(text) == 54`. Build `payload` with `encode` from a fixed report dict.
  - `test_rate_limit_per_jeep`: with a fake clock and `spawn=lambda f: f()`: `maybe_send(101, t)` at 0 s is `True` and posts; at 30 s no post; at 61 s posts; jeep 102 at 30 s posts independently.
  - `test_post_failure_does_not_raise`: `post` raises `OSError`; `maybe_send` returns without raising.
  - `test_direct_poster_request`: monkeypatch `urllib.request.urlopen` to capture the `Request`; assert URL `http://x:8080/api/sms-ingest?key=a%26b` for key `a&b`, method `POST`, JSON body with `text` and an integer `sentStamp`.
  - `test_phone_poster_request`: captured request has URL `GATEWAY_URL`, an `Authorization: Basic …` header equal to base64 of `user:pass`, body `{"textMessage": {"text": …}, "phoneNumbers": ["+639170000000"]}`.
  - `test_load_env`: a `tmp_path` file with a comment, a blank line and `A=1` returns `{"A": "1"}`.

- [ ] **Step 2: Run to verify failure:** `cd simulator && python -m pytest tests/test_sms_send.py -q` → import error.

- [ ] **Step 3: Implement `simulator/sms_send.py`** per the signatures above (`urllib.request` + `json` + `base64`, no new dependencies).

- [ ] **Step 4: Run to verify pass:** `cd simulator && python -m pytest -q` → all pass.

- [ ] **Step 5: Wire into `replay.py`.** New args: `--sms {off,direct,phone}` (default `off`), `--sms-interval` (float, default 60), `--sms-url` (default `http://127.0.0.1:8080`). Values from `load_env(ROOT / ".env")` merged under `os.environ`: `SMS_INGEST_KEY` for `direct`; `SMS_GATEWAY_USER`, `SMS_GATEWAY_PASS`, `SMS_GATEWAY_NUMBER` for `phone`. Exit with a clear message if a needed value or a jeep's `sms_key` is missing (tell the user to re-run `seed_fleet.py`). Create one `SmsSender` in synthetic mode; in the `if in_dz:` branch, after `j.buffer.append(payload)`, call `sender.maybe_send(j.id, sms_text(payload, bytes.fromhex(fleet[str(j.id)]["sms_key"])))` and print `jeep {id}: SMS sent` when it returns `True`. Behavior with `--sms off` must be identical to today. Update the module docstring's usage line.

- [ ] **Step 6: Verify:** `cd simulator && python -m pytest -q` passes, and `python replay.py --help` lists the new flags.

- [ ] **Step 7: Commit**

```bash
git add simulator/sms_send.py simulator/tests/test_sms_send.py simulator/replay.py
git commit -m "feat(simulator): send SMS fallback during dead zones (direct or via phone gateway)"
```

---

### Task 6: Docs, phone setup and end-to-end checks

**Files:**
- Create: `docs/sms-fallback.md`
- Modify: `docs/run.md` (one line pointing to it, near line 4 where it says the Android apps don't exist)

**Interfaces:**
- Consumes: everything above.

- [ ] **Step 1: Write `docs/sms-fallback.md`** with these sections, using the setup text in the spec's "Phone requirements and setup" verbatim as the base: (1) what it is and the data-flow diagram; (2) `.env` variables; (3) Phone A setup; (4) Phone B setup; (5) run steps (below); (6) what to check and how to measure delay (`sms_stored` log lines carry `delay_s`); (7) known risks (endpoint path `/messages` vs `/message`; tunnel URL changes; third-party cloud sees the text and the gateway number).

- [ ] **Step 2: Direct-mode check (no phones).** After `python simulator/seed_fleet.py` and the broker bootstrap from `docs/run.md` (re-seeding re-keys the jeeps), set `SMS_INGEST_KEY` in `.env`, start the stack and `npm start`, then in another terminal run `python simulator/replay.py --jeeps 1 --minutes 6 --dead-zone 300:3000 --sms direct`. Expected, checked against the database (`docker exec -it jeeptrack-db-1 psql -U jeeptrack -c "SELECT source, count(*) FROM positions WHERE jeep_id = 101 GROUP BY source"`):
  - rows with `source = 'sms'` appear about once a minute during the dead zone;
  - after the zone, a `batch` row set appears, and the total has no duplicate `seq`;
  - on the map the jeep shows `via SMS` and does not turn gray in between.

- [ ] **Step 3: Rejection and disabled-route checks.** `curl -s -X POST "http://localhost:8080/api/sms-ingest?key=<key>" -H "Content-Type: application/json" -d "{\"from\":\"x\",\"text\":\"JT1:bad\"}"` → `{"ok":false,"reason":"format"}`; the same without `?key=` → 401. Restart the server with `SMS_INGEST_KEY` removed → the same request gives 404.

- [ ] **Step 4: Phone-mode check (needs both phones set up as documented).** Text Phone A's number from Phone B with `hello` and confirm the webhook arrives (use webhook.site first, then the ngrok URL). Then repeat Step 2 with `--sms phone`. Record the `delay_s` values from the server log for at least 10 SMS. If the cloud call returns 404, retry the singular path `/3rdparty/v1/message` (the docs disagree) and fix `GATEWAY_URL` if that works.

- [ ] **Step 5: Commit**

```bash
git add docs/sms-fallback.md docs/run.md
git commit -m "docs: SMS fallback phone setup, run steps and checks"
```

---

## Self-review

- **Spec coverage:** server route and mounting (Task 1), `.env.example` (Task 1), ETA windows and `source` (Task 2), web label (Task 3), `sms_key` storage (Task 4), `--sms` modes and secrets from `.env` (Task 5), phone setup, rejection checks, delay measurement and risks (Task 6). Deferred as the spec says: rate limit, driver app, outbox.
- **Names match across tasks:** `smsIngestHandler`, `loadSmsKeys`, `SmsSender.maybe_send`, `sms_text`, `direct_poster`, `phone_poster`, `GATEWAY_URL`, `merge_seed(..., sms_keys)`, view field `source`.
- **Not exercised by tests:** the real forwarder and capcom6 APIs (checked by hand in Task 6, Step 4), and the web label (syntax check plus the map check in Step 2).
