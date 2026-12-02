"""SMS fallback sender for the simulator: turns a report into a JT1 text and delivers it either straight to the
server (direct) or by making a real Android phone send it (phone, via the SMS Gateway for Android cloud API)."""
import base64
import json
import threading
import time
import urllib.parse
import urllib.request

from jeeptrack_protocol import decode, sms_encode

GATEWAY_URL = "https://api.sms-gate.app/3rdparty/v1/messages"
TIMEOUT_S = 5


def sms_text(payload: bytes, key: bytes) -> str:
    return sms_encode(decode(payload), key)


def _post_json(url: str, body: dict, headers: dict | None = None) -> None:
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                 # Services behind bot filters often 403 urllib's default "Python-urllib/x" User-Agent.
                                 headers={"Content-Type": "application/json", "User-Agent": "jeeptrack-simulator/1.0", **(headers or {})})
    with urllib.request.urlopen(req, timeout=TIMEOUT_S) as r:
        r.read()


def direct_poster(base_url: str, key: str):
    url = f"{base_url}/api/sms-ingest?key={urllib.parse.quote(key, safe='')}"
    return lambda text: _post_json(url, {"from": "+sim", "text": text, "sentStamp": int(time.time() * 1000)})


def phone_poster(user: str, password: str, number: str, url: str = GATEWAY_URL):
    auth = "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()
    return lambda text: _post_json(url, {"textMessage": {"text": text}, "phoneNumbers": [number]}, {"Authorization": auth})


def _thread(fn):
    threading.Thread(target=fn, daemon=True).start()


class SmsSender:
    """Sends at most one SMS per interval per jeep, off the caller's thread so the 1 s simulator loop never waits."""

    def __init__(self, post, interval_s: float = 60, clock=time.monotonic, spawn=_thread):
        self.post, self.interval_s, self.clock, self.spawn = post, interval_s, clock, spawn
        self.last = {}

    def maybe_send(self, jeep_id: int, text: str) -> bool:
        now = self.clock()
        if jeep_id in self.last and now - self.last[jeep_id] < self.interval_s:
            return False
        self.last[jeep_id] = now

        def run():
            try:
                self.post(text)
            except Exception as e:  # a network error must never stop the simulator
                print(f"jeep {jeep_id}: SMS send failed: {e}", flush=True)

        self.spawn(run)
        return True


def load_env(path) -> dict:
    """KEY=VALUE lines of a .env file (unquoted values only). A missing file is an empty env."""
    try:
        lines = open(path, encoding="utf-8").read().splitlines()
    except FileNotFoundError:
        return {}
    pairs = (line.split("=", 1) for line in lines if line.strip() and not line.lstrip().startswith("#") and "=" in line)
    return {k.strip(): v.strip() for k, v in pairs}
