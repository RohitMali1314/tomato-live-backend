# Tomato Live | Capacity-safe order dispatch & real-time tracking

A backend-first food delivery dispatch system for the India AI Open 2026 Software Engineer (Backend) build challenge. It coordinates paid orders, nearby rider offers, capacity-safe assignment, live tracking, and grounded customer support. An integrated browser dashboard demonstrates the actual APIs using synthetic actors and a mock payment provider.

**Repository:** [RohitMali1314/tomato-live-backend](https://github.com/RohitMali1314/tomato-live-backend)

**Live deployment (Render + Neon PostgreSQL):** [Tomato Live](https://tomato-live-backend-9xbo.onrender.com/) · [OpenAPI / Swagger UI](https://tomato-live-backend-9xbo.onrender.com/docs) · [Health](https://tomato-live-backend-9xbo.onrender.com/health)

## Dashboard preview

![Tomato Live dashboard showing a paid READY order, the SSE tracking stream, and the synthetic delivery map](docs/dashboard.webp)

*Actual evaluation dashboard showing the READY stage before a rider has been assigned. The ETA is intentionally unavailable until assignment; the stream is active.*

**Observed final benchmark (22 Dec 2026):** 300/300 synthetic orders delivered with 100 riders in **116.4 seconds**. All three bonus features were exercised successfully against the deployment. See [measured results](#measured-results-and-verification) for the scope and limitations.

## Technology and architecture

| Layer | Technology |
|---|---|
| API and background worker | Java 21, Spring Boot 3.5.8, Spring Web MVC, scheduled bounded executor |
| Persistence and transactions | Neon PostgreSQL, Spring JDBC / JdbcTemplate, HikariCP |
| Local development and tests | H2 in PostgreSQL compatibility mode, JUnit 5, Spring Boot Test |
| Authentication and payment | HS256 JWT, HMAC-SHA256 signed webhooks, role and ownership checks |
| Realtime | Server-Sent Events (SSE), approximate Haversine-based ETA |
| Support | Grounded Java tool router; optional OpenAI-compatible function-call planner |
| Frontend and simulator | HTML/CSS/JavaScript demo, Python standard library load and smoke scripts |
| Build and hosting | Maven, Docker, GitHub, Render |

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] --> A[REST API + JWT]
    A --> O[Order and payment services]
    A --> L[Location ingestion]
    O --> D[(PostgreSQL)]
    L --> D
    D --> Q[Durable dispatch jobs]
    Q --> W[Async dispatch worker]
    W --> D
    D --> T[SSE tracking and ETA]
    T --> C
    D --> S[Grounded support tools]
    S --> C
```

A modular monolith keeps the authoritative order, payment, reservation and queue changes in database transactions. It does not perform dispatch inside the READY HTTP request. See [ARCHITECTURE.md](ARCHITECTURE.md) for the data model, locking invariant, timeout handling, scaling decisions and trade-offs.

## Measured results and verification

These are project-run results from a synthetic test deployment, not official competition scores or a guarantee of production throughput.

| Scenario | Observed result |
|---|---|
| Clean benchmark before bonus changes | 300/300 delivered, 100 riders, 99.3 s |
| Final combined bonus build | 300 created, 300 READY, 300 delivered, 100 riders, 116.4 s |
| Latest 300 orders checked in Neon | 300 delivered, 0 missing rider, 0 unpaid, 0 pending dispatch jobs |
| Stored assignment invariants checked in Neon | 0 orders accepted by multiple distinct riders, 0 orders with multiple pending offers, 0 rider capacity violations, 0 riders with more active assigned orders than capacity |
| Bonus: compatible two-order batching | Both offers accepted by one rider, despite a slightly nearer idle candidate; planned route 1.356 km; both completed |
| Bonus: surge-aware dispatch | SURGE tier, demand 7, available slots 0, pressure 7.0, priority boost 3000 ms, compatibility bonus 0.75 km |
| Bonus: token-bucket rate limiting | 30-request burst: 11 HTTP 200, 19 HTTP 429 in 2.2 s; correct Retry-After, separate rider unaffected, quota refilled |
| Java tests, combined source | 15/15 local tests passed in H2 test environment |
| Security smoke suite, earlier local patch | 41 HTTP checks passed locally; rerun against the final deployed commit before submission |

The final benchmark timer starts **after test actor provisioning** and delivery transitions are simulated, not physical travel. It does not measure individual order assignment latencies, peak p95 response time, or sustained 50,000-orders/day production traffic. The database audit was read-only: the latest 300 orders had no pending dispatch jobs; two older pending jobs remained elsewhere in the test database. No data was deleted for this audit.

Previous tests and their conditions are documented in [SECURITY_BENCHMARK.md](SECURITY_BENCHMARK.md), [PERFORMANCE_V3.md](PERFORMANCE_V3.md), [BONUS_FEATURES.md](BONUS_FEATURES.md), and [RATE_LIMITING.md](RATE_LIMITING.md). The 99.3-second result predates the final bonus changes; it is not a result for the combined build.

## Quick demo

1. Open the live dashboard from the link above.
2. Select **New test session**, then **Run end-to-end demo**.
3. Watch payment verification, READY state, rider offer, accepted assignment, SSE location/ETA, pickup and delivery.
4. Ask support about the same order. Use Swagger UI to explore the actual API contract.

The test workspace provisions synthetic actors and sends real API requests to the deployed backend. It does not take real payments or use actual customer/rider GPS data. Avoid running it alongside a load benchmark.

## Run locally with Docker (recommended)
1. Install Docker and Docker Compose.
2. Copy `.env.example` to `.env` and replace every placeholder. Generate independent secrets (e.g. `openssl rand -hex 32`).
3. **Evaluation deployment:** set `EVAL_ENABLED=true` and `WEBHOOK_SECRET` to the exact special value in your challenge brief. Do not commit the secret or your .env. Keep the JWT and admin keys private.
4. Run `docker compose up --build -d`.
5. Open http://localhost:8080/ for the demo workspace, http://localhost:8080/docs for OpenAPI and http://localhost:8080/health for health.

Alternative: install JDK 21 and Maven 3.9+, run `mvn test`, then `mvn spring-boot:run`. Without JDBC_DATABASE_URL, this uses a persistent local H2 database for development only; specify PostgreSQL for deployment. Environment variables must be exported before launching Maven. No separate Redis service is required.

## Cloud deployment
Create a **new public** GitHub repository after the brief's unlock date. Upload the contents of this directory, not the parent folder. Do not upload .env, database files or build outputs. Use a Docker-based Java hosting service with an external managed PostgreSQL database:
- Build using the supplied Dockerfile and expose `PORT` (default 8080).
- Configure `JDBC_DATABASE_URL=jdbc:postgresql://<host>:5432/<database>` (include provider-required SSL options), `DB_USER`, `DB_PASSWORD`, `JWT_SECRET`, `ADMIN_KEY`, `EVAL_ENABLED=true`, and the challenge webhook secret.
- Keep OFFER_SECONDS=30 and DISPATCH_RADIUS_KM=8 for the evaluator.
- Deploy one app instance; set health check to `/health`. Use a persistent non-sleeping plan and database through the deadline, verify uptime and SSE. A serverless/short-lived-function host is not suitable for the continuous worker.
- Public URL (root) opens the optional demo workspace; /api/info returns the service information. Test the live /docs, /health and API from a separate incognito browser, and run the simulator against the live URL before submission.

The project was deployed on Render with a Neon PostgreSQL database and exercised on 22 Dec 2026. Hosting through the required 31 Jan date must still be monitored; free instances can sleep or reach usage limits. No guarantee of continuous uptime is implied. Verify the actual public URLs in an incognito window before submission.

### Environment configuration

Copy [.env.example](.env.example) for local use. Docker Compose supplies its internal JDBC URL; on Render set the actual Neon JDBC URL in the service environment, not in source control.

| Variable | Purpose |
|---|---|
| `JDBC_DATABASE_URL` | `jdbc:postgresql://<host>:5432/<database>?sslmode=require`; use the actual database host and required SSL configuration |
| `DB_USER`, `DB_PASSWORD` | Database credentials |
| `JWT_SECRET` | Independent high-entropy secret, at least 32 characters; keep stable across restarts |
| `ADMIN_KEY` | High-entropy admin bootstrap key, at least 24 characters; configure only as needed |
| `WEBHOOK_SECRET` | Match the evaluator's specified test secret on the evaluation instance; set in environment |
| `EVAL_ENABLED` | `true` on evaluation deployment; `false` for normal production |
| `DISPATCH_RADIUS_KM`, `OFFER_SECONDS` | Default 8 km, 30 seconds |
| `DISPATCH_PARALLELISM`, `DB_POOL_SIZE` | Default 6 workers, 24 pooled connections |
| `BATCHING_ENABLED`, `SURGE_ENABLED`, `RATE_LIMIT_ENABLED` | Default true |
| `AI_URL`, `AI_API_KEY`, `AI_MODEL` | Optional provider configuration; local grounded fallback available |

Do not commit the actual database password, webhooks/JWT/admin secrets or provider credentials. The checked-in `.env.example` contains placeholders. Render builds the supplied multi-stage Dockerfile and launches one Java service; the Docker build skips tests, so run Maven tests separately.

## Authentication and test logins
JWT HS256 tokens expire after 24 hours. Every protected request requires `Authorization: Bearer <token>` (use Swagger's Authorize button). No shared passwords or hard-coded test accounts. Generate test logins through the exact evaluator hook:
```bash
curl -X POST http://localhost:8080/api/eval/actors \
 -H 'Content-Type: application/json' \
 -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":19.076,"lng":72.8777},"rider_capacity":2}'
```
The exact response contract is:

```json
{
  "riders": [{"id":"RIDER_ID","token":"RIDER_JWT","capacity":2}],
  "restaurants": [{"id":"RESTAURANT_ID","token":"RESTAURANT_JWT"}],
  "customers": [{"id":"CUSTOMER_ID","token":"CUSTOMER_JWT"}]
}
```

The IDs and tokens shown are placeholders. Generate fresh test logins and use the returned JWTs. Riders start online. The hook is disabled unless EVAL_ENABLED=true. It is intentionally public on the evaluation instance: do not expose it for real customers. With eval off, provision actors as admin: POST /api/auth/admin with X-Admin-Key, then POST /api/admin/actors with admin JWT and JSON `{"role":"CUSTOMER","near":{"lat":19.076,"lng":72.8777}}`. Roles are CUSTOMER, RESTAURANT, RIDER, ADMIN. Rider provision may supply capacity 1–10. Admin bootstrapping is gated by a high-entropy 24+ character key. This is a provisioning demo, not a password-based consumer registration system.

## API contract
All errors use `{"error":{"code":"CONFLICT","message":"..."}}`. IDs are UUID strings. Money uses two decimal places (same units in order and webhook). Status values uppercase.

| Method | Endpoint | Authentication and body |
|---|---|---|
| POST | /api/eval/actors | Eval flag; exact test hook above |
| POST | /api/orders | Customer JWT + Idempotency-Key; body below |
| POST | /api/orders/{id}/status | Restaurant ACCEPTED/READY; assigned rider PICKED_UP/DELIVERED; customer/restaurant cancellation before pickup; admin legal transitions |
| POST | /api/riders/{id}/location | Own rider JWT; {"lat":19.076,"lng":72.8777} |
| GET | /api/riders/{id}/offers | Own rider JWT; returns {"offers":[{"offer_id":"...","order_id":"..."}]} |
| GET | /api/riders/{id}/route | Own rider/admin JWT; planned stops for assigned active orders |
| GET | /api/dispatch/surge?lat=...&lng=... | Restaurant, rider or admin JWT; sampled zone pressure |
| POST | /api/riders/{id}/offers/{offerId}/accept | Own rider JWT; no body |
| GET | /api/orders/{id} | Owner, restaurant, assigned rider, admin |
| GET | /api/orders/{id}/track | Same ownership; SSE event tracking |
| POST | /api/payments/webhook | X-Signature; raw JSON signed with shared secret |
| GET | /api/admin/delays | Admin JWT; current operational reason per active order (up to 200) |
| POST | /api/support/ask | Customer/admin JWT; {"order_id":"...","question":"Where is my order?"} |

### Integrated demo workspace
Open the app root, then select **Run end-to-end demo**. This creates synthetic actors near Pune, places an order, generates a signed mock payment, sends the restaurant state transitions, polls the actual rider offers, accepts one, sends simulated rider coordinates to the actual location endpoint, then records pickup and delivery. Manual controls are also available. Tracking is an authenticated fetch-based SSE stream; the backend supplies status and ETA. The map draws approximate straight lines (not road navigation). If external map tiles or Leaflet cannot load, a schematic coordinate view remains available.

The demo is enabled only with EVAL_ENABLED=true. GET /api/demo/config reports the flag; POST /api/eval/orders/{id}/mock-payment requires the owning customer JWT and calls the same signed-payment verification service as the required public webhook. It generates signatures server-side; the secret is not sent to the browser. No real payment is collected. The demo uses persistent synthetic records, not a mock database or hardcoded tracking. Avoid running demos during load benchmarks.

### Full order lifecycle
Create with customer credentials:
```json
{"restaurant_id":"RESTAURANT_ID","total":250,"dropoff":{"lat":19.079,"lng":72.88}}
```
Use a fresh Idempotency-Key for a new order; same key + same request returns the existing order. Reusing with different input returns 409. May supply items [{price,quantity}] instead of total. Pickup defaults to the restaurant actor's location; dropoff defaults to the customer actor's location. Supports restaurantId and common coordinate aliases. Demo accepts client-provided price; real checkout must price against server-side menu data.

Order starts PLACED with paid=false. The signed payment sets paid=true, then restaurant posts {"status":"ACCEPTED"}, then {"status":"READY"}. READY inserts dispatch job atomically; the HTTP request never assigns riders. Poll offers as rider, accept one within 30 seconds, then post {"status":"PICKED_UP"} and {"status":"DELIVERED"} as that rider. Customer/restaurant/admin can cancel before pickup. Payment/refund settlement is mocked, not a real money service.

### Payment signature
Use the exact bytes sent (no pretty-printing after signing), HMAC-SHA256 hex:
```python
import time, json, hmac, hashlib, os
body = json.dumps({"id":"evt_unique_1","type":"payment.succeeded","data":{"order_id":"ORDER_ID","amount":250}}, separators=(",",":")).encode()
t = str(int(time.time()))
signature = "t="+t+",v1="+hmac.new(os.environ["WEBHOOK_SECRET"].encode(), t.encode()+b"."+body, hashlib.sha256).hexdigest()
# POST body bytes to /api/payments/webhook with X-Signature and Content-Type: application/json
```
Invalid/stale signatures -> 401. Duplicate success/event -> 409, no new side effects. Payment amount must match total. Restaurant cannot accept unpaid order.

### SSE tracking
```bash
curl -N -H "Authorization: Bearer CUSTOMER_TOKEN" http://localhost:8080/api/orders/ORDER_ID/track
```
Event name: tracking. Initial snapshot, then updates on changes checked each second. JSON has order_id, status, rider_id, rider_online, location {lat,lng,seen_at}, eta_seconds (null if unknown). Heartbeats periodically. When connecting from JS, use fetch streaming with bearer header (native EventSource cannot set arbitrary headers). Reconnect after timeout. ETA is approximate distance/speed with pickup handling, not road-route prediction.

### AI support
Tool names: get_order_tracking and classify_delay. The first reads authorized order and latest actual rider data; the second maps observable facts to delay categories. The default deterministic grounded tool router answers the supported order status and delay questions from observed database facts, rather than generating free-form status. Optional OpenAI-compatible model selects the get_order_tracking function: configure AI_URL (complete chat/completions URL), AI_API_KEY and AI_MODEL. Only allowlisted tool calls for previously authorized order ID are accepted; final answer is always rendered from current facts, never from free-form model output. If provider unavailable, fallback remains usable. Optional model integration needs your provider key and live verification; it has not been independently verified in the current deployment. The default local tool router is not a verified external LLM integration.

### Tests / simulator
```bash
mvn test
# Run app with eval enabled and export your WEBHOOK_SECRET before running:
python3 scripts/simulate.py --orders 200 --riders 100 --duration 120
# Evaluator-like load:
python3 scripts/simulate.py --orders 300 --riders 100 --duration 120
```
Tests cover payment/forgery/replay, legal transitions, JWT ownership, concurrent idempotency and accept, reserved capacity, timeout retry and offline filtering. Tests use H2 PostgreSQL compatibility mode; verify the simulator on actual PostgreSQL before submission. Simulator only use on dedicated evaluation instances; it creates persistent test data. Script exits nonzero on observed invariant violations or incomplete deliveries.

## Live security smoke test
Use the following commands in PowerShell, from the repository root. Set the real configured evaluation webhook secret in your terminal; do not commit it.

```powershell
mvn clean test
$base = "https://tomato-live-backend-9xbo.onrender.com"
$env:WEBHOOK_SECRET = "<configured evaluation secret>"
python scripts/security_test.py --base $base
python scripts/rate_limit_test.py --base $base
python scripts/dispatch_bonus_test.py --base $base
# Run separately, after test riders have gone offline:
python scripts/simulate.py --base $base --orders 300 --riders 100 --duration 120
```

Wait at least 60 seconds before repeated bonus test runs and before the load benchmark. These scripts create synthetic database records; use only a dedicated evaluation deployment, not a real city production system. The security script covers ownership, invalid JWTs, illegal transitions, invalid location input, forged/stale/mismatched/replayed webhooks, offer ownership and idempotent accept. It is a targeted smoke test, not a penetration test. See [SECURITY_BENCHMARK.md](SECURITY_BENCHMARK.md).

## Feature status
| Requirement | Implementation |
|---|---|
| M1 | JWT roles, ownership, validation, consistent errors, OpenAPI |
| M2 | Order state machine, idempotency unique constraint and body hash |
| M3 | Separate indexed location table, Haversine nearest search, 60s liveness |
| M4 | Durable due-time queue, atomic reservations, offer expiry/retry |
| M5 | Authenticated SSE and approximate ETA |
| M6 | Raw HMAC signature, timestamp skew window, payment event deduplication |
| M7 | Grounded tool router, operational delay reason, optional LLM tool selection |
| G1 | Integration race tests supplied |
| G2 | Python 200-order/100-rider simulator supplied |
| Optional UI | Same-origin test order dashboard, rider offers, tracking map and support |
| Bonus | Configurable token-bucket rate limiting, compatible two-order route preference and route planning, bounded surge-aware dispatch priority/assignment. |

## Bonus: Dispatch planning
Compatible two-order batching, authenticated rider route planning, and demand/supply-based surge priority are enabled by default. Test with `python scripts/dispatch_bonus_test.py --base YOUR_DEPLOYED_URL` (set WEBHOOK_SECRET). See BONUS_FEATURES.md for algorithm, limits and verification.

## Bonus: Rate limiting
Default enabled, independent actor/location budgets and shared budgets on public eval/admin/webhook routes. See RATE_LIMITING.md for HTTP 429 behavior, settings and the live smoke test.

## Cloud performance tuning

The performance update uses a bounded six-worker dispatch pool by default (DISPATCH_PARALLELISM=6), a configurable JDBC pool (DB_POOL_SIZE=24), batch actor provisioning, a bounded 30-second actor validation cache, and fewer response queries. The simulator reuses HTTPS connections and uses a 90-second network timeout. JWT signatures and expiry are still checked on every request. The positive actor cache may retain a revoked actor for up to 30 seconds; restart or explicitly invalidate the cache if operational deletion is introduced. The V3 update uses PostgreSQL-specific SKIP LOCKED nearest-rider reservation in an atomic CTE, five-second bounded offer-cache with post-commit invalidation, and cached immutable restaurant origins (30 seconds). Accept always checks authoritative rows and timestamps. See PERFORMANCE_V3.md for verification and limitations. Before benchmarking, use a clean, dedicated test database; previous READY orders compete for newly provisioned riders. Never delete actual data to improve a test score. See PERFORMANCE_PATCH.md for results and remaining verification.

## Correctness and walkthrough

- **Prevent double assignment:** order-changing transactions lock the order row using `SELECT ... FOR UPDATE`, then recheck order status, assignment and current offer. PostgreSQL candidate selection uses `FOR UPDATE ... SKIP LOCKED`; an atomic conditional rider update reserves a capacity slot. The database constraint `0 <= load_count <= capacity` protects the stored invariant. Offer creation, reservation and reschedule are transactional; the rider accept path never increments the reservation a second time.
- **Expired acceptance:** acceptance checks expiry and ownership under the order lock. After 30 seconds a late accept returns HTTP 409, even if the sweep has not yet run. The worker expires the offer, releases the slot, and reschedules. A repeat of a successful accept by the same rider is idempotent.
- **Location scaling:** one indexed latest-location row per rider, updated in place every five seconds. Location writes are separated from capacity rows, and 60-second liveness is derived from server receipt time. Bounding-box filtering narrows candidates before exact Haversine distance. At 100 riders, a five-second ping cadence is about 20 location writes/s.
- **Payment correctness:** verify HMAC over exact raw body plus timestamp, reject stale signatures, lock order, check amount, and persist unique payment event and paid flag in one transaction.
- **Restart recovery:** due dispatch jobs and pending offers are persisted in PostgreSQL rather than only process memory.

## Limitations and next steps

- The benchmark represents synthetic API traffic and stored invariants at the time of observation; actual production peak throughput, outage recovery, and multi-instance concurrency require further measurement.
- Dispatch uses geographic distance and a bounded batching preference; locked candidates can be skipped. Route planning is advisory and does not use real road networks. Per-order ETA does not model other batched stops or traffic.
- Surge uses a sampled grid heuristic and changes assignment priority, not prices. Rate limiting is local to one instance, not a distributed abuse gateway.
- SSE uses and compares database snapshots, not a durable event history. Reconnect gives current state. Larger deployments should use broker fan-out and a dedicated realtime gateway.
- Already-assigned offline riders are not automatically reassigned. Production ops escalation, menu/catalog pricing, refunds, production account registration/revocation, road-aware routing and versioned migrations are future work.
- The optional LLM planner requires a configured provider and live verification. The local grounded support mode and delay classifier are implemented without inventing order status.
- Evaluation provisioning and mock payment are intentionally test-only. Never enable them for real customers. Monitor hosting availability and quotas until the required date.

## AI usage log
- ChatGPT assisted generating the initial Java backend, database schema, deployment setup, simulator, documentation and tests on 22 Dec 2026.
- Additional AI-assisted performance update on 22 Dec 2026: bounded concurrent dispatch, batched seed, short auth cache and HTTPS simulator reuse.
- Further AI-assisted performance update: PostgreSQL CTE, offer-cache, restaurant origin cache, and cache regression test.
- AI-assisted original optional browser demo, eval-only payment provider, and frontend integration test; reviewed and tested locally against the Java backend.
- AI-assisted SSE disconnect cleanup and regression test on 22 Dec 2026 (see SSE_FIX.md).
- AI-assisted live security smoke-test script and documentation of owner-run clean benchmark on 22 Dec 2026 (see SECURITY_BENCHMARK.md).
- AI-assisted token-bucket rate limiter, bounded storage, tests and live smoke-test script on 22 Dec 2026 (see RATE_LIMITING.md).
- AI-assisted compatible-route dispatch ranking, route planner, zone-based surge signal and bonus smoke tests on 22 Dec 2026 (see BONUS_FEATURES.md).
- Repository owner Rohit Mali ran local Maven tests, configured Java/Maven on Windows, created and pushed the repository, resolved Git credentials, configured Render and Neon environment variables, redeployed the changes, and ran live simulator and bonus tests. The final 116.4-second benchmark and bonus outputs were reported by the owner; subsequent aggregate database checks were performed read-only with AI assistance.
- ChatGPT also assisted producing this final documentation and a project study handbook. This record discloses AI-assisted code and documentation; it is not a claim of independent authorship. The owner should verify the actual competition AI-use rules, review all implementation details and accurately report personal contributions before attesting to submission requirements.
- Review walkthrough topics in ARCHITECTURE.md before submission.
