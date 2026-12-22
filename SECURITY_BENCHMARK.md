# Cloud benchmark and security smoke test

## Observed load test (22 Dec 2026)
The repository owner ran the existing simulator against the deployed Render service with Neon PostgreSQL. Before this run, the owner explicitly confirmed that all existing records were synthetic and authorized a reset to an empty test database. All six application tables were verified empty before the run. Earlier runs with accumulated test data were slower; this is the clean-run result, not a claim of guaranteed throughput.

Command: `python scripts/simulate.py --base "https://tomato-live-backend-9xbo.onrender.com" --orders 300 --riders 100 --duration 120`

| Metric | Observed |
| --- | ---: |
| Created | 300 |
| READY | 300 |
| Delivered | 300 |
| Simulator elapsed (starts after actor creation) | 99.3 seconds |
| Reported HTTP/rider errors | 0 |

A subsequent independent read-only SQL query of the deployed data verified 300 orders, 300 delivered, 100 riders, 300 payment events, zero dispatch jobs, zero pending offers, zero rider capacity violations, zero riders with remaining load, and zero orders with accepted offers belonging to multiple distinct riders. This confirms stored invariants for that particular run, not a proof of all possible production interleavings or 50,000-order/day throughput. The prior benchmark returned 298 deliveries in 125.2 seconds; backlog and environment variability matter.

## Run the security smoke test
Run only against a deployment you own and have enabled for evaluation. This script creates one synthetic order and five synthetic actors, exercises the normal APIs, and finishes the order. It does not delete or modify existing unrelated records. If a check fails before pickup, it attempts to cancel its own test order.

Windows PowerShell:
```powershell
$env:WEBHOOK_SECRET = "your configured evaluation secret"
python scripts/security_test.py --base "https://tomato-live-backend-9xbo.onrender.com"
```

Set the actual challenge webhook secret in the terminal environment; do not commit it. No new dependencies or backend configuration are needed. Do not run this script at the same time as a performance benchmark.

Coverage: health, evaluation actor hook, missing/wrong-role/tampered JWT, idempotency, cross-customer order/tracking/support access, admin access, cross-rider access, location validation, unpaid/illegal order transitions, forged/stale/mismatched/replayed HMAC webhook, rider offer ownership, idempotent offer acceptance, and legal/illegal pickup/delivery/cancellation transitions. This is a targeted API smoke test, not a comprehensive penetration test or an independent evaluator result.

The eval actor hook and eval mock-payment endpoint are intentionally available only when enabled. They are meant for this challenge and should be disabled in production with real customers. It is important to explain that design in the walkthrough.

AI assistance: ChatGPT helped write the smoke test and document the observed benchmark. Run and review it independently before submission.

## Local verification of the security patch
The first local HTTP run found that a request asking for JSON on the SSE-only endpoint returned HTTP 500 rather than HTTP 406. It did not receive tracking data. Added a narrow media-type exception mapping to the consistent JSON error format. A correct SSE Accept header was then used for the separate unauthorized-tracking check. The second run passed all 41 HTTP checks against a local Java 21/H2 server. Production deployment and live execution of this script remain to be verified; the existing 99.3-second benchmark predates this small error-handling change.

No dispatch, payment, tracking success-path, database, or frontend algorithm changes were made in this patch.

All seven existing JUnit tests also passed after this error-mapping change.
