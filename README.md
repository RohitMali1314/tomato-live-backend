# Tomato Live — Order dispatch & real-time tracking
Java 21 / Spring Boot / PostgreSQL backend with an optional integrated demo workspace with a durable SQL dispatch queue, geospatial bounding-box search, JWT roles, SSE and tool-grounded support.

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

No live hosting, GitHub upload, or uptime guarantee is provided by this archive. Choose a plan that stays up until the required date. Do not submit links before verifying them.

## Authentication and test logins
JWT HS256 tokens expire after 24 hours. Every protected request requires `Authorization: Bearer <token>` (use Swagger's Authorize button). No shared passwords or hard-coded test accounts. Generate test logins through the exact evaluator hook:
```bash
curl -X POST http://localhost:8080/api/eval/actors \
 -H 'Content-Type: application/json' \
 -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":19.076,"lng":72.8777},"rider_capacity":2}'
```
Pick IDs and JWTs from the response. Riders start online. The hook is disabled unless EVAL_ENABLED=true. It is intentionally public on the evaluation instance: do not expose it for real customers. With eval off, provision actors as admin: POST /api/auth/admin with X-Admin-Key, then POST /api/admin/actors with admin JWT and JSON `{"role":"CUSTOMER","near":{"lat":19.076,"lng":72.8777}}`. Roles are CUSTOMER, RESTAURANT, RIDER, ADMIN. Rider provision may supply capacity 1–10. Admin bootstrapping is gated by a high-entropy 24+ character key. This is a provisioning demo, not a password-based consumer registration system.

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
Tool names: get_order_tracking and classify_delay. The first reads authorized order and latest actual rider data; the second maps observable facts to delay categories. Default offline deterministic tool router supports order status and why late without hallucination. Optional OpenAI-compatible model selects the get_order_tracking function: configure AI_URL (complete chat/completions URL), AI_API_KEY and AI_MODEL. Only allowlisted tool calls for previously authorized order ID are accepted; final answer is always rendered from current facts, never from free-form model output. If provider unavailable, fallback remains usable. Optional model integration needs your provider key and independent live verification.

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
Run `python scripts/security_test.py --base YOUR_DEPLOYED_URL` with the configured WEBHOOK_SECRET in the environment and evaluation mode enabled. See SECURITY_BENCHMARK.md for measured clean-run performance, invariant checks, and security-test scope.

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

## AI usage log
- ChatGPT assisted generating the initial Java backend, database schema, deployment setup, simulator, documentation and tests on 22 Dec 2026.
- Additional AI-assisted performance update on 22 Dec 2026: bounded concurrent dispatch, batched seed, short auth cache and HTTPS simulator reuse.
- Further AI-assisted performance update: PostgreSQL CTE, offer-cache, restaurant origin cache, and cache regression test.
- AI-assisted original optional browser demo, eval-only payment provider, and frontend integration test; reviewed and tested locally against the Java backend.
- AI-assisted SSE disconnect cleanup and regression test on 22 Dec 2026 (see SSE_FIX.md).
- AI-assisted live security smoke-test script and documentation of owner-run clean benchmark on 22 Dec 2026 (see SECURITY_BENCHMARK.md).
- AI-assisted token-bucket rate limiter, bounded storage, tests and live smoke-test script on 22 Dec 2026 (see RATE_LIMITING.md).
- AI-assisted compatible-route dispatch ranking, route planner, zone-based surge signal and bonus smoke tests on 22 Dec 2026 (see BONUS_FEATURES.md).
- Repository owner must review, run, validate and modify the code, and add their actual work and test/deployment results here. Do not claim independent authorship of AI-generated portions; follow the competition rules for AI use and the walkthrough declaration.
- Review walkthrough topics in ARCHITECTURE.md before submission.
