"""R1 and R2 delay from the database: received_at - ts for one jeep, split by source (README Stage 10).

    python eval/latency.py --minutes 30 [--jeep 202] [--container jeeptrack-db-1]

R1: source 'mqtt' must be <= 5 s for >= 90% of rows. R2: source 'sms' must be <= 30 s for >= 90% of rows.
'batch' rows are backfill after a dead zone, not live delivery, so they are left out.
ts is the moment the app built the report, with 1 s resolution. Both phones and the laptop need automatic time:
a clock offset goes straight into the delay, so a delay below -0.3 s is reported as CLOCK SKEW instead of a result.
Standard library only; the query runs inside the database container with docker exec.
"""
import argparse
import csv
import math
import statistics
import subprocess
import time
from pathlib import Path

OUT = Path(__file__).resolve().parent / "out"
MIN_SHARE = 0.9
SKEW_S = -0.3  # ts is floored to a whole second, so an honest delay is never negative; this leaves a little jitter margin


def parse_rows(text):
    rows = []
    for line in text.splitlines():
        if line.strip():
            source, seq, delay = line.split(",")
            rows.append((source, int(seq), float(delay)))
    return rows


def summarize(delays, limit_s):
    n = len(delays)
    if n == 0:
        return {"n": 0, "median": None, "p90": None, "share": None, "passed": None, "skew": False}
    ordered = sorted(delays)
    share = sum(1 for d in delays if d <= limit_s) / n
    return {
        "n": n,
        "median": statistics.median(ordered),
        "p90": ordered[math.ceil(0.9 * n) - 1],  # nearest rank
        "share": share,
        "passed": share >= MIN_SHARE,
        "skew": ordered[0] < SKEW_S,
    }


def verdict(summary, min_samples):
    if summary["n"] == 0:
        return "NOT RUN"
    if summary["skew"]:
        return "CLOCK SKEW"
    if summary["n"] < min_samples:
        return "TOO FEW SAMPLES"
    return "PASS" if summary["passed"] else "FAIL"


def fetch(jeep_id, minutes, container):
    sql = (
        "SELECT source, seq, round(EXTRACT(EPOCH FROM (received_at - ts))::numeric, 3) FROM positions "
        f"WHERE jeep_id = {jeep_id} AND source IN ('mqtt','sms') "
        f"AND received_at >= now() - interval '{minutes} minutes' ORDER BY seq"
    )
    cmd = ["docker", "exec", container, "psql", "-U", "jeeptrack", "-d", "jeeptrack", "-At", "-F", ",", "-c", sql]
    try:
        r = subprocess.run(cmd, capture_output=True, text=True)
    except FileNotFoundError:
        raise SystemExit("docker was not found on PATH")
    if r.returncode != 0:
        raise SystemExit(f"could not query container {container}: {r.stderr.strip()}")
    return r.stdout


def line(label, source, limit_s, delays, min_samples):
    s = summarize(delays, limit_s)
    f = lambda v, spec: "-" if v is None else format(v, spec)
    return (
        f"{label} {source} <= {limit_s:g} s: n={s['n']} median={f(s['median'], '.2f')} s p90={f(s['p90'], '.2f')} s "
        f"share={f(None if s['share'] is None else s['share'] * 100, '.1f')}% -> {verdict(s, min_samples)}"
    ), verdict(s, min_samples)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--jeep", type=int, default=202)
    p.add_argument("--minutes", type=int, default=30)
    p.add_argument("--container", default="jeeptrack-db-1")
    p.add_argument("--min-mqtt", type=int, default=60)
    p.add_argument("--min-sms", type=int, default=20)
    a = p.parse_args(argv)

    rows = parse_rows(fetch(a.jeep, a.minutes, a.container))
    OUT.mkdir(exist_ok=True)
    path = OUT / f"latency-{int(time.time())}.csv"
    with open(path, "w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(["source", "seq", "delay_s"])
        w.writerows(rows)

    r1, v1 = line("R1", "mqtt", 5, [d for s, _, d in rows if s == "mqtt"], a.min_mqtt)
    r2, v2 = line("R2", "sms", 30, [d for s, _, d in rows if s == "sms"], a.min_sms)
    print(r1)
    print(r2)
    print(f"rows written to {path}")
    return 2 if "CLOCK SKEW" in (v1, v2) else 0


if __name__ == "__main__":
    raise SystemExit(main())
