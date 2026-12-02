# Measuring R1 and R2 with Phone A and an iPhone gateway (short design)

Date: 2026-12-02. Demo: today. Size: a small change.

## Intent
The final documentation marks two results as Not run, and they matter most for the demo:
- **R1:** a location update reaches the server within 5 s in at least 90% of reports.
- **R2:** a fallback SMS reaches the server within 30 s in at least 90% of trials.

The goal is real numbers from real phones, labelled honestly, so the testing section can replace Not run with measured values.

## Goals
- Phone A (Android, driver app, jeep 202) sends reports over MQTT and, in a dead zone, fallback SMS.
- An iPhone with a SIM receives the SMS and posts each one to the server's `/api/sms-ingest` (the gateway role, "Phone B").
- One script reports the share of R1 and R2 samples that meet their targets.

## Non-goals
Page-side latency logging, handoff (R3), battery, the automated security test (R4), changes to the driver app or the server.

## Constraints
- Phone A and the laptop share a local network, because the MQTT port is not tunnelled. R1 is therefore not measured over LTE.
- The report timestamp `ts` is the moment the app builds the report, not the GPS fix.
- Phone A needs a fresh location (under 2 minutes old, and under 10 minutes for a text), so keep it by a window or outside.
- Both phones' clocks must be on automatic time, because any clock offset goes straight into the numbers. `ts` has 1 s resolution.
- The exact iOS Shortcuts settings were not confirmed. The Message automation, its "contains" filter and "run without asking" are expected to exist, so test before relying on it.

## Approaches considered
1. **Measure in the commuter page** (page logs its receive time). Matches the wording of R1 best. Rejected for today: new code in the page and server hours before the demo.
2. **Measure from the database. Chosen.** Every stored position has `received_at`, so `received_at - ts` for jeep 202, split by `source` (`mqtt` for R1, `sms` for R2), needs no change to the running system.
3. **Second Android as the gateway.** Fully supported by the existing forwarder app, but no second Android is available. The iPhone replaces it.
4. **Fallbacks for R2, in order:** Phone A texting its own number, then `--sms direct` from the simulator, labelled simulated.

## Design
- **Script:** `eval/latency.py` reads positions for jeep 202 from PostgreSQL (the `DATABASE_URL` in `.env`) within a time window. It prints, per source, the sample count, median, 90th percentile, and the share within 5 s (mqtt) and 30 s (sms), with Pass or Fail against 90%. It writes a CSV to `eval/out/`. It excludes `batch` rows, which are backfill, not live delivery.
- **iPhone gateway:** a Shortcuts personal automation triggered by a message containing `JT1:`, which runs a "Get Contents of URL" POST with JSON `{"text": <message>}` to `https://<tunnel>/api/sms-ingest?key=<SMS_INGEST_KEY>`. Phone A's `gateway` setting is the iPhone's number. Test it first with a faked text via curl, then with a real one.
- **R2 run:** one dead-zone stretch of about 20 minutes with Simulate dead zone on, giving roughly 20 texts at 60 s spacing.
- **R1 run:** about 10 minutes of normal reporting, 60 or more MQTT rows.

## Calls made by me (not the user)
The database approach, the iPhone Shortcut as the gateway, the fallback order, the 20-minute run, and excluding batch rows.

## Left to the builder
The script's exact output format, and the wording of the new rows in the testing section.
