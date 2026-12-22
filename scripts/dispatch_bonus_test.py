#!/usr/bin/env python3
"""Prove compatible two-order batching and sampled surge pressure on your own evaluation app.

Uses actual orders, signed mock webhooks, rider offers and route endpoints. Cancels
the extra synthetic surge orders and completes the two assigned orders afterwards.
Do not run concurrently with the normal benchmark.
"""
import argparse
import hashlib
import hmac
import json
import os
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
    raise SystemExit("Set WEBHOOK_SECRET first.")
# Separate from the performance simulator (Mumbai), dashboard (Pune), and rate test.
# Wait at least 60 seconds between repeated runs so previous synthetic riders go offline.
near = {"lat": 20.003, "lng": 73.791}
orders = []
assigned = {}
customer = None
restaurant = None


def request(method, path, actor=None, body=None, raw=None, headers=None):
    hdr = {"Accept": "application/json", **(headers or {})}
    if actor:
        hdr["Authorization"] = "Bearer " + actor["token"]
    if body is not None or raw is not None:
        hdr["Content-Type"] = "application/json"
    req = urllib.request.Request(base + path, method=method, headers=hdr,
        data=raw if raw is not None else json.dumps(body, separators=(",", ":")).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req, timeout=90) as response:
            return json.loads(response.read())
    except urllib.error.HTTPError as response:
        raise RuntimeError(f"{method} {path}: HTTP {response.code}") from None


def change(oid, actor, state):
    return request("POST", f"/api/orders/{oid}/status", actor, {"status": state})


def ready(index):
    data = request("POST", "/api/orders", customer, {
        "restaurant_id": restaurant["id"], "total": 150,
        "dropoff": {"lat": near["lat"] + .009 + index*.00005, "lng": near["lng"] + .007}
    }, headers={"Idempotency-Key": str(uuid.uuid4())})
    oid = data["id"]
    orders.append(oid)
    raw = json.dumps({"id": str(uuid.uuid4()), "type": "payment.succeeded",
                      "data": {"order_id": oid, "amount": 150}}, separators=(",", ":")).encode()
    t = str(int(time.time()))
    signature = hmac.new(secret.encode(), t.encode()+b"."+raw, hashlib.sha256).hexdigest()
    request("POST", "/api/payments/webhook", raw=raw, headers={"X-Signature":f"t={t},v1={signature}"})
    change(oid, restaurant, "ACCEPTED")
    change(oid, restaurant, "READY")
    return oid


def wait_offer(rider, oid, timeout=20):
    end = time.monotonic()+timeout
    while time.monotonic()<end:
        for offer in request("GET", f"/api/riders/{rider['id']}/offers", rider)["offers"]:
            if offer["order_id"]==oid:
                return offer["offer_id"]
        time.sleep(.7)
    raise AssertionError("Expected compatible rider did not receive offer; verify fresh isolated actors and enabled batching")


def accept(rider, oid):
    offer = wait_offer(rider, oid)
    request("POST", f"/api/riders/{rider['id']}/offers/{offer}/accept", rider)
    assigned[oid]=rider
    state=request("GET", f"/api/orders/{oid}", customer)
    if state.get("rider_id")!=rider["id"]:
        raise AssertionError("Order assignment mismatch")


def ping(rider, point):
    request("POST", f"/api/riders/{rider['id']}/location", rider, point)


failed = False
try:
    actors = request("POST", "/api/eval/actors", body={
        "riders":2,"restaurants":1,"customers":1,"near":near,"rider_capacity":2})
    first, second=actors["riders"]
    customer=actors["customers"][0];restaurant=actors["restaurants"][0]

    # First rider is closest. After order A is accepted, make idle rider B closer
    # by ~110 metres, so preference for the compatible route must decide order B.
    first_order=ready(0)
    accept(first,first_order)
    ping(first,{"lat":near["lat"]+.001,"lng":near["lng"]})
    ping(second,near)
    second_order=ready(1)
    accept(first,second_order)
    route=request("GET",f"/api/riders/{first['id']}/route",first)
    stops=route["stops"]
    assert route["active_orders"]==2 and route["batched"] and len(stops)==4, "Expected compatible two-order route"
    assert {s["order_id"] for s in stops}=={first_order,second_order}, "Route did not contain both orders"
    assert [s["type"] for s in stops[:2]]==["PICKUP","PICKUP"], "Expected shared pickups before drops"
    for oid in (first_order,second_order):
        pickup=next(i for i,s in enumerate(stops) if s["order_id"]==oid and s["type"]=="PICKUP")
        drop=next(i for i,s in enumerate(stops) if s["order_id"]==oid and s["type"]=="DROPOFF")
        assert pickup<drop, "Pickup must precede dropoff"
    print("PASS: compatible orders assigned to same rider even though idle rider was closer.")
    print("Route:", " -> ".join(s["type"]+" "+s["order_id"][:8] for s in stops))
    print("Approximate km:",route["distance_km"])

    # Keep the two assigned orders at READY and generate real measured demand.
    # Second rider has at most two slots; six extra READY orders create pressure.
    extras=[ready(i+2) for i in range(6)]
    deadline=time.monotonic()+20
    while True:
        surge=request("GET",f"/api/dispatch/surge?lat={near['lat']}&lng={near['lng']}",restaurant)
        if surge.get("fresh") and surge["tier"]=="SURGE" and surge["demand"]>=3:
            break
        if time.monotonic()>=deadline:
            raise AssertionError("Surge tier did not reach SURGE; check enabled configuration and snapshot logs")
        time.sleep(1)
    assert surge["priority_boost_ms"]>0 and surge["batch_bonus_km"]>.35, "Surge did not activate assignment policy"
    print("PASS: surge triggered from actual queue and rider availability.")
    print(json.dumps(surge,indent=2))

    for oid in extras:
        change(oid,customer,"CANCELLED")
    for stop in stops:
        change(stop["order_id"],first,"PICKED_UP" if stop["type"]=="PICKUP" else "DELIVERED")
    for oid in (first_order,second_order):
        assert request("GET",f"/api/orders/{oid}",customer)["status"]=="DELIVERED"
    print("PASS: planned two-order route completed; surge test orders cancelled.")
except Exception as exc:
    failed=True
    print("FAIL:",type(exc).__name__,str(exc))
finally:
    # Never leave this test's READY orders competing with later workloads.
    if customer:
        for oid in orders:
            try:
                current=request("GET",f"/api/orders/{oid}",customer)
                if current["status"] in ("PLACED","ACCEPTED","READY"):
                    change(oid,customer,"CANCELLED")
                elif current["status"]=="PICKED_UP" and oid in assigned:
                    change(oid,assigned[oid],"DELIVERED")
            except Exception as exc:
                print("Cleanup needs review for synthetic order",oid[:8],type(exc).__name__)
                failed=True
if failed:
    raise SystemExit(1)
