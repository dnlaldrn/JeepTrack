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

def test_summarize_flags_clock_skew_below_minus_0_3_seconds():
    # ts is rounded down to a whole second and received_at is stamped after arrival, so an honest delay is never negative.
    assert latency.summarize([-0.5, 1.0], limit_s=5)["skew"] is True
    assert latency.summarize([-0.2, 1.0], limit_s=5)["skew"] is False

def test_main_exits_2_on_clock_skew(monkeypatch):
    monkeypatch.setattr(latency, "fetch", lambda *a, **k: "mqtt,1,-3.0\nmqtt,2,-3.1\n")
    assert latency.main(["--minutes", "5"]) == 2

def test_fetch_reports_missing_docker(monkeypatch):
    def boom(*a, **k):
        raise FileNotFoundError("docker")
    monkeypatch.setattr(subprocess, "run", boom)
    with pytest.raises(SystemExit) as e:
        latency.fetch(202, 30, "jeeptrack-db-1")
    assert "docker was not found" in str(e.value)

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
