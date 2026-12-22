# Tomato Live performance patch — 22 Dec 2026

## Why
First cloud test of 300 orders and 100 riders: 300 created, 300 ready, 70 delivered, 194.8 seconds. Live database inspection after the run showed remaining READY jobs and no actor with load_count above capacity. A separate test-only dataset or approved cleanup is important before retesting, so prior queued jobs cannot take new riders' capacity.

## Changes
- Six bounded concurrent dispatch workers (configurable via DISPATCH_PARALLELISM); per-order transaction, order lock and conditional rider capacity reservation are preserved.
- Expire old offer and release capacity in one transaction before trying another rider.
- Recheck rider liveness in the conditional reservation SQL.
- Batch insert evaluation actors and locations to reduce cloud DB round-trips.
- Short bounded positive actor-role cache (30 seconds, max ~4096 actors), with independent JWT signature/expiry checks on every request; out-of-band role deletion/revocation can take up to 30 seconds to invalidate an already cached actor.
- Remove redundant order response reads after known writes.
- DB_POOL_SIZE configurable (default 24).
- Simulator: reuse per-thread HTTP(S) connections, 90s HTTP timeout, one-second offer polling; all create/payment/accept/ready/location/accept/pickup/delivery calls and safety checks still occur.

No database schema change; no required endpoint or event contract renamed. Offer timeout remains 30 seconds. No secrets included.

## Deployment
Extract contents of this archive into your existing tomato-live repo (same directory as pom.xml), replacing the listed files. Run mvn clean test, commit the actual changes and push to GitHub. Wait for Render to redeploy. Existing env config remains valid. Optionally add DISPATCH_PARALLELISM=6 and DB_POOL_SIZE=24 explicitly; defaults already apply.

## Verification
Java source and test classes compiled using ECJ Java 21. 4/4 integration tests passed in H2 compatibility mode, including concurrent creation/capacity, repeated accept, expired offer fallback, payment and SSE.
The revised cloud build has not been deployed and its 300-order cloud performance is not yet verified. Free hosting limits and cross-provider latency may still prevent the 120-second target. Verify on the actual deployment with a fresh, dedicated test dataset.

Local HTTP regression after the update: 100 riders / 300 orders; created 300, ready 300, delivered 300, 51.0 seconds. Three offer accept attempts received HTTP 409 (expired or no longer available); the simulator recovered and completed all deliveries. No observed double assignments or capacity violations. Different local environment conditions make direct comparison against the earlier local timings unreliable.
