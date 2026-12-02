# R1 and R2 Measurement Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace "Not run" for R1 (update latency) and R2 (SMS fallback delay) in the final documentation with numbers measured from Phone A (Android driver app) and an iPhone acting as the SMS gateway.

**Architecture:** One stdlib-only Python script, `eval/latency.py`, reads `received_at - ts` for jeep 202 from the running PostgreSQL container and splits it by `source` (`mqtt` is R1, `sms` is R2). The iPhone forwards received texts to `/api/sms-ingest` with an iOS Shortcuts automation. No change to the driver app, server or web page.

**Tech Stack:** Python 3.13 (`.venv`), pytest, `docker exec ... psql`, iOS Shortcuts, the existing Node server and Android driver app.

**Spec:** `docs/superpowers/specs/2026-12-02-r1-r2-measurement-design.md`

## Global Constraints

- R1 target: ≤ 5 s in ≥ 90% of reports. R2 target: ≤ 30 s in ≥ 90% of trials.
- Device is jeep 202. Count only `source` values `mqtt` (R1) and `sms` (R2). `batch` rows are backfill and are excluded.
- Delay is `positions.received_at - positions.ts`. `ts` is the moment the app builds the report, not the GPS fix, and has 1 s resolution.
- Samples: at least 60 `mqtt` rows for R1 and about 20 `sms` rows for R2.
- R1 is measured over the Wi-Fi or hotspot shared by Phone A and the laptop, not over LTE. The document must say so.
- Database container `jeeptrack-db-1`, user `jeeptrack`, database `jeeptrack`. Python deps: standard library only (the `.venv` has no Postgres driver).
- No secrets in files or chat: never print `SMS_INGEST_KEY`, the jeep 202 token or SMS key.
- Do not commit or push unless the user asks.
- The demo is on 2026-12-02: keep each manual step short and always keep the fallback (`--sms direct`, labelled simulated) available.

## Review Focus

- **Phone clock ahead of the laptop** gives negative delays. The script must flag this and refuse a PASS (verdict `CLOCK SKEW`), not average it away. Pinned in Task 1.
- **No rows for a source** (for example no SMS yet) must print `NOT RUN`, not crash or divide by zero. Pinned in Task 1.
- **Exactly 90%** counts as a pass. Pinned in Task 1.
- **Database container down** must give one clear error and a non-zero exit, not a traceback. Pinned in Task 1.
- **iPhone Shortcut does not fire or is rejected** (iOS prompt, wrong key, tunnel URL changed). Caught by the dry run in Task 2 before any trial counts.

---

### Task 1: `eval/latency.py` with tests

**Files:**
- Create: `eval/latency.py`
- Test: `eval/test_latency.py`

**Interfaces:**
- Produces:
  - `parse_rows(text: str) -> list[tuple[str, int, float]]`: one `(source, seq, delay_s)` per non-blank `source,seq,delay` line.
  - `summarize(delays: list[float], limit_s: float) -> dict` with keys `n`, `median`, `p90` (nearest rank), `share` (fraction with `delay <= limit_s`), `passed` (`True` when `share >= 0.9`, `False` otherwise, `None` when `n == 0`), `skew` (`True` when any delay `< -1.0`).
  - `verdict(summary: dict, min_samples: int) -> str`: `NOT RUN` if `n == 0`, else `CLOCK SKEW` if `skew`, else `TOO FEW SAMPLES` if `n < min_samples`, else `PASS` or `FAIL`.
  - `fetch(jeep_id: int, minutes: int, container: str) -> str`: runs `docker exec <container> psql -U jeeptrack -d jeeptrack -At -F , -c <sql>` and returns stdout. The SQL selects `source`, `seq` and `round(EXTRACT(EPOCH FROM (received_at - ts))::numeric, 3)` for that jeep, `source IN ('mqtt','sms')`, `received_at >= now() - interval '<minutes> minutes'`, ordered by `seq`. On a non-zero exit it raises `SystemExit` with a message that names the container.
  - `main(argv: list[str] | None = None) -> int`: flags `--jeep` (int, default 202), `--minutes` (int, default 30), `--container` (default `jeeptrack-db-1`), `--min-mqtt` (default 60), `--min-sms` (default 20). Writes `eval/out/latency-<unix>.csv` (`source,seq,delay_s`) and prints one line per requirement: `R1 mqtt <= 5 s: n=… median=… p90=… share=…% -> <verdict>` and the same for `R2 sms <= 30 s`. Returns 0 normally and 2 when either verdict is `CLOCK SKEW`.

- [ ] **Step 1: Write the failing tests in `eval/test_latency.py`**

```python
import subprocess
import pytest
import latency

def test_parse_rows_splits_source_seq_delay():
    assert latency.parse_rows("mqtt,12,1.5\nsms,13,22.0\n") == [("mqtt", 12, 1.5), ("sms", 13, 22.0)]

def test_parse_rows_ignores_blank_lines():
    assert latency.parse_rows("\n\n") == []

def test_summarize_share_median_and_p90():
    s = latency.summarize([1, 2, 3, 4, 5, 6, 7, 8, 9, 10], limit_s=5)
    assert (s["n"], s["share"], s["median"], s["p90"], s["passed"]) == (10, 0.5, 5.5, 9, False)

def test_summarize_exactly_90_percent_passes():
    assert latency.summarize([1] * 9 + [99], limit_s=5)["passed"] is True

def test_summarize_empty_is_not_run():
    assert latency.summarize([], limit_s=5)["passed"] is None

def test_summarize_flags_clock_skew_only_below_minus_one_second():
    assert latency.summarize([-2.0, 1.0], limit_s=5)["skew"] is True
    assert latency.summarize([-0.5, 1.0], limit_s=5)["skew"] is False

def test_verdict_order():
    assert latency.verdict(latency.summarize([], 5), 20) == "NOT RUN"
    assert latency.verdict(latency.summarize([-3.0] * 30, 5), 20) == "CLOCK SKEW"
    assert latency.verdict(latency.summarize([1.0] * 5, 5), 20) == "TOO FEW SAMPLES"
    assert latency.verdict(latency.summarize([1.0] * 30, 5), 20) == "PASS"
    assert latency.verdict(latency.summarize([9.0] * 30, 5), 20) == "FAIL"

def test_fetch_failure_names_the_container(monkeypatch):
    monkeypatch.setattr(subprocess, "run", lambda *a, **k: subprocess.CompletedProcess(a, 1, "", "no such container"))
    with pytest.raises(SystemExit) as e:
        latency.fetch(202, 30, "jeeptrack-db-1")
    assert "jeeptrack-db-1" in str(e.value)

def test_main_prints_not_run_when_there_are_no_rows(monkeypatch, capsys):
    monkeypatch.setattr(latency, "fetch", lambda *a, **k: "")
    assert latency.main(["--minutes", "5"]) == 0
    out = capsys.readouterr().out
    assert "R1" in out and "R2" in out and out.count("NOT RUN") == 2
```

- [ ] **Step 2: Run the tests and confirm they fail**

Run: `.venv/Scripts/python -m pytest eval/test_latency.py -q`
Expected: collection error `ModuleNotFoundError: No module named 'latency'`.

- [ ] **Step 3: Implement `eval/latency.py`**

Standard library only (`argparse`, `csv`, `math`, `statistics`, `subprocess`, `time`, `pathlib`). Follow the style of `eval/eta_accuracy.py` (module docstring with the run command, `OUT = Path(__file__).resolve().parent / "out"`). `p90` is nearest rank: `sorted(delays)[ceil(0.9 * n) - 1]`. `jeep_id` and `minutes` arrive as ints, so they go into the SQL with f-string formatting. `main` writes the CSV even when it is empty and creates `OUT` if missing.

- [ ] **Step 4: Run the tests and confirm they pass**

Run: `.venv/Scripts/python -m pytest eval/test_latency.py -q`
Expected: 9 passed.

- [ ] **Step 5: Run the existing suites to confirm nothing else moved**

Run: `(cd simulator && ../.venv/Scripts/python -m pytest -q)`
Expected: 13 passed.

---

### Task 2: Bring up the stack and dry-run the iPhone gateway

Manual task. Nothing here counts as a trial.

**Files:** none changed. Reads `docs/driver-app.md`, `docs/sms-fallback.md` and `docs/run.md` section 5.

**Interfaces:**
- Consumes: Task 1 is not needed yet.
- Produces: a running stack, jeep 202 registered, Phone A configured, and an iPhone automation proven to reach `/api/sms-ingest`.

- [ ] **Step 1: Start Docker Desktop, then the containers**

Run: `docker compose -f infra/docker-compose.yml --env-file .env up -d --wait`
Expected: Mosquitto and the database report `healthy`. (Docker Desktop was not running at the start of this plan.)

- [ ] **Step 2: Put Phone A and the laptop on one network and re-issue the broker certificate**

Follow `docs/driver-app.md` "Demo network" steps 1 to 5: set `LAN_IP` in `.env`, run `bash infra/reissue-server-cert.sh <laptop-ip>`, allow inbound TCP 8883 once.
Expected: opening `http://<laptop-ip>:8080/healthz` in Phone A's browser shows `{"ok":true}` (after Step 3).

- [ ] **Step 3: Start the server and the tunnel**

Run `cd server && npm start`, then `ngrok http 8080` in a second terminal. Check `.env` has `SMS_INGEST_KEY`.
Expected: the server logs `server_started`; ngrok prints an `https://….ngrok-free.app` host. Keep the host for Step 5.

- [ ] **Step 4: Register jeep 202 and paste its settings into Phone A**

Run `cd server && node --env-file=../.env scripts/add-jeep.js --id 202 --plate DRIVER-APP --json` (this re-keys jeep 202). Build the one-line settings JSON with the iPhone's number as `gateway` (`+63…`), then tap **Paste settings from clipboard** in the app.
Expected: the app shows `Jeep 202 -> ssl://<laptop-ip>:8883` and the gateway number.

- [ ] **Step 5: Create the iPhone automation**

In Shortcuts on the iPhone: Automation, New, Message, "Message Contains" `JT1:`. Choose the option to run without asking if offered. Add the action Get Contents of URL with URL `https://<ngrok host>/api/sms-ingest?key=<SMS_INGEST_KEY>`, Method POST, Request Body JSON, one text field `text` set to the received message's content. Turn off "Notify When Run" if offered. The exact menu names were not confirmed; adjust to what the app shows.
Expected: the automation is saved and enabled.

- [ ] **Step 6: Dry run with a text that cannot be valid**

From any phone (Phone A is fine), text the iPhone's number the message `JT1:test`.
Expected: within a minute the server terminal logs `sms_reject` with a `reason` that is **not** `auth`. That proves iPhone, tunnel, key and server are connected. If nothing is logged, check in this order: the automation ran (Shortcuts shows it), the tunnel host in the URL, the key. If the iPhone cannot run it without a prompt, switch to the fallback in Step 7 for R2.

- [ ] **Step 7: Fallback choices if Step 6 cannot be made to work in about 15 minutes**

First try Phone A texting its own number with the Android SMS forwarder app on the same phone. Otherwise run `.venv/Scripts/python simulator/replay.py --jeeps 1 --minutes 6 --dead-zone 300:3000 --sms direct` and label every R2 number "simulated, server side only" in Task 5.

---

### Task 3: R1 run (normal reporting)

Manual task.

**Files:** none changed.

**Interfaces:**
- Consumes: the stack and Phone A from Task 2; `eval/latency.py` from Task 1.
- Produces: `eval/out/latency-<unix>.csv` and a printed R1 line.

- [ ] **Step 1: Check both clocks are on automatic time**

On Phone A: Settings, Date and time, "Set time automatically" on. On the laptop: Settings, Time and language, "Set time automatically" on, then `w32tm /resync`.
Expected: both show the same minute and second to within about 1 s.

- [ ] **Step 2: Start reporting near a window or outdoors, with the Simulate dead zone switch off**

On Phone A tap **Start** and wait until the screen shows `MQTT: connected` and the last report time keeps changing.
Expected: a new `mqtt` row for jeep 202 about every 10 s.

- [ ] **Step 3: Let it run for about 12 minutes, then measure**

Run: `.venv/Scripts/python eval/latency.py --minutes 15`
Expected: an R1 line with n of at least 60. A verdict of `PASS` needs at least 90% within 5 s. `CLOCK SKEW` means redo Step 1 and rerun. Keep the printed line for Task 5.

---

### Task 4: R2 run (dead zone, SMS through the iPhone)

Manual task.

**Files:** none changed.

**Interfaces:**
- Consumes: the working iPhone automation from Task 2 Step 6 (or the chosen fallback); clocks checked in Task 3 Step 1.
- Produces: an R2 line and the CSV.

- [ ] **Step 1: Confirm Phone A has a fresh location**

The location must be under 2 minutes old for a report and the report under 10 minutes old for a text. Stay near a window or outside.
Expected: the app's last report time keeps updating while MQTT is connected.

- [ ] **Step 2: Switch Simulate dead zone on and leave it on for about 22 minutes**

Expected: `MQTT: not connected`, Unsent climbing, the first text after about 20 s, then one text a minute (**SMS sent today** counts up). On the laptop the server logs `sms_stored` with `delay_s` for each text the iPhone forwards.

- [ ] **Step 3: Switch it off, wait for Unsent to reach 0, then measure**

Run: `.venv/Scripts/python eval/latency.py --minutes 30`
Expected: an R2 line with n of about 20. Also run the duplicate check from `docs/driver-app.md` (the `SELECT source, count(*), count(DISTINCT seq) ... jeep_id = 202` query): no duplicate `seq`, and `batch` rows appear. If n is far below 20, record the real n; do not pad it.

---

### Task 5: Put the results in the documentation

**Files:**
- Modify: `C:\Users\danie\AppData\Local\Temp\jt_src\build_doc.py` (the generator of `C:\Users\danie\Downloads\final\JeepTrack_Final_Documentation.docx`). If the temp folder is gone, edit the `.docx` text directly with the docx skill.

**Interfaces:**
- Consumes: the R1 and R2 lines and CSV from Tasks 3 and 4, and the phone models and Android and iOS versions.
- Produces: an updated `.docx` and `.pdf` in `Downloads\final`.

- [ ] **Step 1: Replace the two "Not run" rows in section 4.1**

Rows to change: "LTE latency from a real phone (Objective 1)" and "SMS delivery time between real phones (Objective 2)". Write the measured n, median, 90th percentile, share within the limit and Pass or Fail. Title the R1 row so it says "phone to server over the shared Wi-Fi or hotspot, not LTE", and say that `ts` is the report-build time. If the iPhone gateway was not used, say which fallback was and mark the R2 result "simulated".

- [ ] **Step 2: Update the statements that depend on those rows**

"Results and corrections" (Objectives 1 and 2), the Conclusion (keep it between 100 and 150 words), "Limitations" in 1.3, the "Not run" mention in "Test environment", and Future Work priority 1. Fill the red placeholders for Phone A, the iPhone and the test environment with the real models and versions.

- [ ] **Step 3: Rebuild, export and check**

Run: `python build_doc.py tmpl.docx system-diagram.png "C:/Users/danie/Downloads/final/JeepTrack_Final_Documentation.docx"` from `C:\Users\danie\AppData\Local\Temp\jt_src`, then export the PDF with Word and read the page numbers of sections I to V.
Expected: the contents page matches the real section pages; no em dashes except the page range in the references; conclusion between 100 and 150 words.
