import base64
import json
import urllib.request

import pytest
from jeeptrack_protocol import encode, sms_decode

from sms_send import GATEWAY_URL, SmsSender, direct_poster, load_env, phone_poster, sms_text

KEY = bytes([7]) * 32
REPORT = {"version": 1, "jeep_id": 101, "seq": 5, "ts": 1_794_000_000, "lat_e7": 137633000, "lon_e7": 1210650000,
          "speed_cms": 500, "heading_cdeg": 9000, "accuracy_dm": 50, "flags": 2}


class FakeResponse:
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False

    def read(self):
        return b"{}"


@pytest.fixture
def captured(monkeypatch):
    seen = []
    monkeypatch.setattr(urllib.request, "urlopen", lambda req, timeout=None: seen.append((req, timeout)) or FakeResponse())
    return seen


def test_sms_text_round_trips():
    text = sms_text(encode(REPORT), KEY)
    assert len(text) == 54
    assert sms_decode(text, lambda i: KEY)["jeep_id"] == 101


def test_rate_limit_is_per_jeep():
    t = [0.0]
    sent = []
    s = SmsSender(sent.append, interval_s=60, clock=lambda: t[0], spawn=lambda f: f())
    assert s.maybe_send(101, "a") is True
    t[0] = 30
    assert s.maybe_send(101, "b") is False
    assert s.maybe_send(102, "c") is True
    t[0] = 61
    assert s.maybe_send(101, "d") is True
    assert sent == ["a", "c", "d"]


def test_post_failure_does_not_raise():
    def boom(text):
        raise OSError("network down")

    s = SmsSender(boom, clock=lambda: 0.0, spawn=lambda f: f())
    assert s.maybe_send(101, "x") is True


def test_direct_poster_request(captured):
    direct_poster("http://x:8080", "a&b")("JT1:abc")
    (req, timeout), = captured
    assert req.full_url == "http://x:8080/api/sms-ingest?key=a%26b"
    assert req.get_method() == "POST"
    assert timeout == 5
    body = json.loads(req.data)
    assert body["text"] == "JT1:abc"
    assert isinstance(body["sentStamp"], int)


def test_phone_poster_request(captured):
    phone_poster("user", "pass", "+639170000000")("JT1:abc")
    (req, _), = captured
    assert req.full_url == GATEWAY_URL
    assert req.get_header("Authorization") == "Basic " + base64.b64encode(b"user:pass").decode()
    assert json.loads(req.data) == {"textMessage": {"text": "JT1:abc"}, "phoneNumbers": ["+639170000000"]}


def test_load_env(tmp_path):
    p = tmp_path / ".env"
    p.write_text("# comment\n\nA=1\nB=two=2\n")
    assert load_env(p) == {"A": "1", "B": "two=2"}
    assert load_env(tmp_path / "missing.env") == {}


def test_requests_do_not_use_the_default_python_user_agent(captured):
    direct_poster("http://x:8080", "k")("JT1:abc")
    phone_poster("u", "p", "+639170000000")("JT1:abc")
    for req, _ in captured:
        assert req.get_header("User-agent", "").startswith("jeeptrack-simulator")
