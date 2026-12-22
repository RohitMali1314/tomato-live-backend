#!/usr/bin/env python3
"""Stdlib-only evaluator harness. Requires a dedicated test deployment with EVAL_ENABLED.
Creates real orders, pays/accepts/readies them, pings riders and accepts/completes offers.
Never use against a production city that contains actual customer data.
"""
import argparse
import concurrent.futures as cf
import hashlib
import hmac
import json
import os
import random
import threading
import time
import http.client
from urllib.parse import urlsplit
import uuid
from collections import Counter

p=argparse.ArgumentParser()
p.add_argument("--base",default="http://localhost:8080")
p.add_argument("--orders",type=int,default=200)
p.add_argument("--riders",type=int,default=100)
p.add_argument("--duration",type=int,default=120)
args=p.parse_args()
secret=os.environ.get("WEBHOOK_SECRET")
if not secret: raise SystemExit("Set WEBHOOK_SECRET in the environment")
base=args.base.rstrip("/")
target=urlsplit(base)
if target.scheme not in ("http","https") or not target.hostname or target.query or target.fragment:
    raise SystemExit("Provide a valid HTTP(S) base URL")
http_local=threading.local()
stop=threading.Event()
lock=threading.Lock()
stats=Counter()
created=set()
assignments={}
active=Counter()

def request(path,method="GET",data=None,actor=None,headers=None):
    raw=json.dumps(data,separators=(",",":")).encode() if data is not None else None
    h={"Content-Type":"application/json",**(headers or {})}
    if actor:h["Authorization"]="Bearer "+actor["token"]
    # Reuse TCP/TLS connections per thread rather than negotiating HTTPS per request.
    connection=getattr(http_local,"connection",None)
    if connection is None:
        factory=http.client.HTTPSConnection if target.scheme=="https" else http.client.HTTPConnection
        connection=factory(target.hostname,target.port,timeout=90)
        http_local.connection=connection
    try:
        connection.request(method,target.path.rstrip("/")+path,body=raw,headers=h)
        response=connection.getresponse()
        payload=response.read()
    except Exception:
        connection.close()
        http_local.connection=None
        raise
    if response.status>=400:
        with lock:stats[f"http_{response.status}"]+=1
        raise RuntimeError(f"{method} {path}: {response.status} {payload.decode()[:200]}")
    return json.loads(payload)

def payment(order_id,total):
    data={"id":str(uuid.uuid4()),"type":"payment.succeeded","data":{"order_id":order_id,"amount":total}}
    raw=json.dumps(data,separators=(",",":")).encode()
    t=str(int(time.time()))
    sig=hmac.new(secret.encode(),t.encode()+b"."+raw,hashlib.sha256).hexdigest()
    return request("/api/payments/webhook","POST",data,headers={"X-Signature":f"t={t},v1={sig}"})

def status(oid,actor,value):
    return request(f"/api/orders/{oid}/status","POST",{"status":value},actor)

def make(i):
    c=customers[i%len(customers)];r=restaurants[i%len(restaurants)]
    try:
        o=request("/api/orders","POST",{"restaurant_id":r["id"],"total":150,"dropoff":{"lat":19.08,"lng":72.88}},c,{"Idempotency-Key":str(uuid.uuid4())})
        oid=o["id"]
        with lock:created.add(oid);stats["created"]+=1
        payment(oid,o["total"]);status(oid,r,"ACCEPTED");status(oid,r,"READY")
        with lock:stats["ready"]+=1
    except Exception as e:
        with lock:stats["create_errors"]+=1
        print(e)

def rider_loop(rider):
    rid=rider["id"];last=0
    while not stop.is_set():
        try:
            if time.monotonic()-last>=5:
                request(f"/api/riders/{rid}/location","POST",{"lat":19.076+random.uniform(-.005,.005),"lng":72.8777+random.uniform(-.005,.005)},rider);last=time.monotonic()
            offers=request(f"/api/riders/{rid}/offers",actor=rider)["offers"]
            for offer in offers:
                oid=offer["order_id"]
                if oid not in created:continue
                request(f"/api/riders/{rid}/offers/{offer['offer_id']}/accept","POST",actor=rider)
                with lock:
                    if oid in assignments and assignments[oid]!=rid:stats["double_assignment"]+=1
                    assignments[oid]=rid;active[rid]+=1
                    if active[rid]>rider["capacity"]:stats["capacity_violation"]+=1
                status(oid,rider,"PICKED_UP")
                time.sleep(.15)
                status(oid,rider,"DELIVERED")
                with lock:active[rid]-=1;stats["delivered"]+=1
        except Exception as e:
            with lock:stats["rider_errors"]+=1
            if not stop.is_set(): print(e)
        stop.wait(1.0)

actors=request("/api/eval/actors","POST",{"riders":args.riders,"restaurants":5,"customers":20,"near":{"lat":19.076,"lng":72.8777},"rider_capacity":2})
riders=actors["riders"];restaurants=actors["restaurants"];customers=actors["customers"]
threads=[threading.Thread(target=rider_loop,args=(r,),daemon=True) for r in riders]
start=time.monotonic()
for thread in threads:thread.start()
with cf.ThreadPoolExecutor(max_workers=24) as pool:list(pool.map(make,range(args.orders)))
while time.monotonic()-start<args.duration and stats["delivered"]<args.orders:time.sleep(1)
stop.set()
for thread in threads:thread.join(timeout=2)
print(json.dumps(dict(stats),indent=2));print(f"Elapsed: {time.monotonic()-start:.1f}s")
if stats["double_assignment"] or stats["capacity_violation"] or stats["delivered"]!=args.orders:raise SystemExit(1)
