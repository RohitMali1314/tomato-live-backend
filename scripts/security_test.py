#!/usr/bin/env python3
"""Small live API contract/security smoke test. Run only against your evaluation app.

Creates synthetic actors and one mock-paid order. Does not mutate existing orders.
Uses only the Python standard library. Never prints bearer tokens or the webhook secret.
"""
import argparse
import base64
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("--base", default="http://localhost:8080")
args = p.parse_args()
base = args.base.rstrip("/")
secret = os.environ.get("WEBHOOK_SECRET")
if not secret:
    sys.exit("Set WEBHOOK_SECRET in the terminal environment first.")
checks = 0
order = None
owner = None
assigned = None
unique = str(uuid.uuid4())
near = {"lat": 18.52, "lng": 73.85}


def encode(data):
    return json.dumps(data, separators=(",", ":")).encode()


def request(method, path, actor=None, body=None, raw=None, headers=None):
    hdr = {"Accept": "application/json", **(headers or {})}
    if actor:
        hdr["Authorization"] = "Bearer " + actor["token"]
    if body is not None or raw is not None:
        hdr["Content-Type"] = "application/json"
    req = urllib.request.Request(
        base + path, data=raw if raw is not None else encode(body) if body is not None else None,
        headers=hdr, method=method
    )
    try:
        with urllib.request.urlopen(req, timeout=90) as response:
            code, data = response.status, response.read()
    except urllib.error.HTTPError as response:
        code, data = response.code, response.read()
    try:
        parsed = json.loads(data)
    except (ValueError, UnicodeError):
        parsed = None
    return code, parsed


def expect(label, response, expected, verify=None):
    global checks
    code, data = response
    valid = code == expected
    if valid and expected >= 400:
        error = data.get("error") if isinstance(data, dict) else None
        valid = isinstance(error, dict) and bool(error.get("code")) and bool(error.get("message"))
    if valid and verify:
        valid = bool(verify(data))
    if not valid:
        raise AssertionError(f"{label}: expected HTTP {expected} and required response fields; got HTTP {code}")
    checks += 1
    print(f"PASS {checks:02d}  {label} (HTTP {code})", flush=True)
    return data


def sign(raw, timestamp=None, key=None):
    t = int(time.time()) if timestamp is None else timestamp
    digest = hmac.new((secret if key is None else key).encode(), str(t).encode() + b"." + raw,
                      hashlib.sha256).hexdigest()
    return f"t={t},v1={digest}"


def payment_body(amount):
    return encode({"id": str(uuid.uuid4()), "type": "payment.succeeded",
                   "data": {"order_id": order, "amount": amount}})


def webhook(raw, signature):
    return request("POST", "/api/payments/webhook", raw=raw, headers={"X-Signature": signature})


def transition(actor, status):
    return request("POST", f"/api/orders/{order}/status", actor, {"status": status})


try:
    expect("Health endpoint", request("GET", "/health"), 200, lambda x: x.get("status") == "UP")
    actors = expect("Provision synthetic test actors", request("POST", "/api/eval/actors", body={
        "riders": 2, "restaurants": 1, "customers": 2, "near": near, "rider_capacity": 2
    }), 200, lambda x: len(x["riders"]) == 2 and len(x["customers"]) == 2)
    owner, stranger = actors["customers"]
    restaurant = actors["restaurants"][0]
    riders = actors["riders"]
    body = {"restaurant_id": restaurant["id"], "total": 150,
            "dropoff": {"lat": near["lat"] + .003, "lng": near["lng"] + .003}}
    idem = {"Idempotency-Key": unique}

    expect("Missing JWT rejected", request("POST", "/api/orders", body=body, headers=idem), 401)
    expect("Wrong-role order creation rejected", request("POST", "/api/orders", restaurant, body, headers=idem), 403)
    expect("Missing idempotency key rejected", request("POST", "/api/orders", owner, body), 400)
    order = expect("Create authorized order", request("POST", "/api/orders", owner, body, headers=idem),
                   201, lambda x: x.get("id") and x["status"] == "PLACED" and not x["paid"])["id"]
    expect("Same idempotency key returns same order", request("POST", "/api/orders", owner, body, headers=idem),
           201, lambda x: x["id"] == order)
    expect("Changed payload with same key rejected",
           request("POST", "/api/orders", owner, {**body, "total": 151}, headers=idem), 409)

    # Modify signed JWT payload without changing its signature.
    parts = owner["token"].split(".")
    payload = json.loads(base64.urlsafe_b64decode(parts[1] + "=" * (-len(parts[1]) % 4)))
    payload["role"] = "ADMIN"
    parts[1] = base64.urlsafe_b64encode(encode(payload)).decode().rstrip("=")
    tampered = {"token": ".".join(parts)}
    expect("Tampered JWT role rejected", request("GET", f"/api/orders/{order}", tampered), 401)
    expect("Other customer cannot view order", request("GET", f"/api/orders/{order}", stranger), 403)
    expect("Unsupported tracking response type rejected", request("GET", f"/api/orders/{order}/track", stranger), 406)
    expect("Other customer cannot subscribe to tracking",
           request("GET", f"/api/orders/{order}/track", stranger, headers={"Accept": "text/event-stream"}), 403)
    expect("Other customer cannot ask support about order",
           request("POST", "/api/support/ask", stranger, {"order_id": order, "question": "Where is my order?"}), 403)
    expect("Customer cannot query admin operations", request("GET", "/api/admin/delays", owner), 403)
    expect("Customer cannot modify rider location",
           request("POST", f"/api/riders/{riders[0]['id']}/location", owner, near), 403)
    expect("Rider cannot access another rider offers",
           request("GET", f"/api/riders/{riders[0]['id']}/offers", riders[1]), 403)
    expect("Invalid coordinates rejected",
           request("POST", f"/api/riders/{riders[0]['id']}/location", riders[0], {"lat": 100, "lng": 73.85}), 400)

    expect("Unpaid order cannot be accepted", transition(restaurant, "ACCEPTED"), 409)
    expect("Illegal PLACED to READY rejected", transition(restaurant, "READY"), 409)
    raw = payment_body(150)
    expect("Forged webhook HMAC rejected", webhook(raw, sign(raw, key=unique)), 401)
    expect("Stale correctly signed webhook rejected", webhook(raw, sign(raw, int(time.time()) - 600)), 401)
    wrong = payment_body(149)
    expect("Correctly signed wrong amount rejected", webhook(wrong, sign(wrong)), 400)
    expect("Rejected webhooks did not mark paid", request("GET", f"/api/orders/{order}", owner),
           200, lambda x: not x["paid"] and x["status"] == "PLACED")
    signature = sign(raw)
    expect("Valid signed webhook accepted", webhook(raw, signature), 200, lambda x: x["paid"])
    expect("Identical webhook replay rejected", webhook(raw, signature), 409)
    expect("Order paid exactly once", request("GET", f"/api/orders/{order}", owner),
           200, lambda x: x["paid"] and float(x["total"]) == 150.0)
    expect("Customer cannot accept as restaurant", transition(owner, "ACCEPTED"), 409)
    expect("Restaurant accepts paid order", transition(restaurant, "ACCEPTED"), 200,
           lambda x: x["status"] == "ACCEPTED")
    # Refresh test riders before dispatch; keep this short since the offer expires in 30s.
    for rider in riders:
        request("POST", f"/api/riders/{rider['id']}/location", rider, near)
    expect("Restaurant marks order ready", transition(restaurant, "READY"), 200,
           lambda x: x["status"] == "READY")

    picked_offer = None
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline and not picked_offer:
        for rider in riders:
            code, offers = request("GET", f"/api/riders/{rider['id']}/offers", rider)
            if code == 200:
                match = next((o for o in offers["offers"] if o["order_id"] == order), None)
                if match:
                    picked_offer = (rider, match["offer_id"])
                    break
        if not picked_offer:
            time.sleep(1)
    if not picked_offer:
        raise AssertionError("No offer received by the isolated synthetic riders within 45 seconds.")
    valid_rider, offer_id = picked_offer
    other_rider = next(r for r in riders if r["id"] != valid_rider["id"])
    path = f"/api/riders/{valid_rider['id']}/offers/{offer_id}/accept"
    expect("Wrong rider cannot claim offered rider identity", request("POST", path, other_rider), 403)
    expect("Rider cannot accept another rider's offer",
           request("POST", f"/api/riders/{other_rider['id']}/offers/{offer_id}/accept", other_rider), 403)
    expect("Actual offered rider can accept", request("POST", path, valid_rider), 200,
           lambda x: x["order_id"] == order)
    assigned = valid_rider
    expect("Repeated offer accept remains idempotent", request("POST", path, valid_rider), 200,
           lambda x: x["order_id"] == order)
    expect("Order belongs to only acknowledged rider", request("GET", f"/api/orders/{order}", owner), 200,
           lambda x: x["rider_id"] == valid_rider["id"])
    expect("Unassigned rider cannot collect order", transition(other_rider, "PICKED_UP"), 403)
    expect("Delivery before pickup rejected", transition(valid_rider, "DELIVERED"), 409)
    expect("Assigned rider can pick up", transition(valid_rider, "PICKED_UP"), 200,
           lambda x: x["status"] == "PICKED_UP")
    expect("Customer cannot cancel after pickup", transition(owner, "CANCELLED"), 409)
    expect("Assigned rider can deliver", transition(valid_rider, "DELIVERED"), 200,
           lambda x: x["status"] == "DELIVERED")
    expect("Repeat terminal transition rejected", transition(valid_rider, "DELIVERED"), 409)
    expect("Final persisted order status", request("GET", f"/api/orders/{order}", owner), 200,
           lambda x: x["status"] == "DELIVERED")
    print(f"RESULT: {checks}/{checks} checks passed.", flush=True)
except Exception as exc:
    # Keep token-bearing or raw request details out of logs.
    print(f"FAIL after {checks} checks: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
    if order and owner:
        try:
            code, current = request("GET", f"/api/orders/{order}", owner)
            if code == 200 and current["status"] in ("PLACED", "ACCEPTED", "READY"):
                code, _ = transition(owner, "CANCELLED")
                print(f"Cleanup: cancel test order HTTP {code}", flush=True)
            elif code == 200 and current["status"] == "PICKED_UP" and assigned:
                code, _ = transition(assigned, "DELIVERED")
                print(f"Cleanup: finish picked-up test order HTTP {code}", flush=True)
        except Exception:
            print("Cleanup could not be verified; inspect the synthetic order.", file=sys.stderr)
    sys.exit(1)
