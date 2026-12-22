#!/usr/bin/env python3
"""Verify rate limiting using only a new synthetic rider pair on your own eval service."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import json
import time
import urllib.error
import urllib.request

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--base", default="http://localhost:8080")
args = parser.parse_args()
base = args.base.rstrip("/")
coords = {"lat": 18.69, "lng": 74.01}


def call(method, path, body=None, actor=None):
    headers = {"Accept": "application/json"}
    if actor:
        headers["Authorization"] = "Bearer " + actor["token"]
    raw = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        raw = json.dumps(body).encode()
    req = urllib.request.Request(base + path, data=raw, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=90) as r:
            code, hdr, payload = r.status, r.headers, r.read()
    except urllib.error.HTTPError as r:
        code, hdr, payload = r.code, r.headers, r.read()
    try:
        data = json.loads(payload)
    except ValueError:
        data = {}
    return code, hdr, data


code, _, health = call("GET", "/health")
if code != 200 or health.get("status") != "UP":
    raise SystemExit("Service health check failed")
code, _, data = call("POST", "/api/eval/actors", {
    "riders": 2, "customers": 0, "restaurants": 0, "near": coords, "rider_capacity": 2
})
if code != 200:
    raise SystemExit(f"Cannot provision isolated riders: HTTP {code}")
first, second = data["riders"]


def ping(rider):
    return call("POST", f"/api/riders/{rider['id']}/location", coords, rider)


start = time.monotonic()
with ThreadPoolExecutor(max_workers=20) as pool:
    results = list(pool.map(lambda _: ping(first), range(30)))
counts = Counter(code for code, _, _ in results)
print("Synthetic rider burst:", dict(counts), f"in {time.monotonic()-start:.1f}s")
limited = [(headers, body) for code, headers, body in results if code == 429]
if set(counts) - {200, 429}:
    raise SystemExit("FAIL: unexpected response status during burst")
if not limited:
    raise SystemExit("INCONCLUSIVE: no 429 observed. Check RATE_LIMIT_ENABLED and the deployed location budget.")
if not counts[200]:
    raise SystemExit("FAIL: normal requests were not accepted")
if not all(body.get("error", {}).get("code") == "RATE_LIMITED" and
           headers.get("Retry-After", "").isdigit() and int(headers["Retry-After"]) > 0
           for headers, body in limited):
    raise SystemExit("FAIL: missing RATE_LIMITED error or positive Retry-After header")
code, _, _ = ping(second)
print("Other rider:", code)
if code != 200:
    raise SystemExit("FAIL: a different rider was throttled")
retry = max(int(headers["Retry-After"]) for headers, _ in limited)
if retry > 60:
    raise SystemExit("INCONCLUSIVE: customized refill time exceeds smoke test limit")
time.sleep(retry + 0.5)
code, _, _ = ping(first)
print("First rider after refill:", code)
if code != 200:
    raise SystemExit("FAIL: first rider quota did not refill in advertised time")
print("PASS: burst throttled, Retry-After correct, other rider unaffected, quota refilled.")
