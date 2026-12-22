# Architecture and walkthrough

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] --> A[REST API + JWT]
    A --> O[Order/payment services]
    O --> D[(PostgreSQL)]
    O --> Q[Dispatch jobs table]
    Q --> W[Scheduled async worker]
    W --> D
    C --> L[Location ingestion]
    L --> G[(Indexed rider locations)]
    G --> W
    C --> T[SSE Tracking]
    D --> T
    G --> T
    C --> S[Support tools]
    S --> T
```

## Data model
```mermaid
erDiagram
 ACTORS ||--o{ ORDERS : customer_restaurant_rider
 ACTORS ||--o| RIDER_LOCATIONS : sends
 ORDERS ||--o{ OFFERS : receives
 ACTORS ||--o{ OFFERS : assigned_to
 ORDERS ||--o| DISPATCH_JOBS : queued
 ORDERS ||--o{ PAYMENT_EVENTS : paid_by
```
- actors: role, capacity, load_count, origin coordinates. CHECK 0 <= load_count <= capacity.
- rider_locations: one row per rider, latest coordinates and server receipt timestamp; lat/lng and timestamp indexes. No accumulating location history.
- orders: authoritative status, paid, participants, pickup/dropoff, unique (customer_id, idem_key), normalized JSON request hash.
- offers: pending, accepted, expired or cancelled; expiry timestamp and rider/order index.
- dispatch_jobs: one durable row per ready unassigned order, due time indexed.
- payment_events: unique provider event IDs, receipt time, order FK.

## Assignment concurrency invariant
All order-changing transactions acquire the order row first via SELECT ... FOR UPDATE. Queue worker rechecks due time, status and assignment after locking. An offer consumes capacity immediately with a conditional UPDATE actors SET load_count=load_count+1 WHERE load_count<capacity. PostgreSQL write locks serialize concurrent reservations on a rider. If no row is updated the candidate is skipped. Reservation and offer insert commit together, or both roll back. A successful accept holds that reservation, assigns rider_id on the locked order and removes the job. A repeated accept by the same rider is idempotent. Delivery or cancellation releases once, under that same order lock. Duplicate READY or terminal transition is rejected by the state machine.

Only one PENDING offer is created per order while the order is locked. Distinct orders may compete for the same rider but cannot exceed capacity. Concurrent workers may block or encounter a database deadlock; transaction rollback maintains invariants and the durable due job gets retried. Scheduler polls every 250 ms after each batch completes, selecting up to 4 jobs per worker (24 at default 6 workers). A bounded worker pool processes distinct orders concurrently, with one transaction per order. Expired offers are released in a separate transaction before reserving another rider. Multiple app instances still recheck order/job state under the order lock. For PostgreSQL, an atomic CTE uses FOR UPDATE OF actors SKIP LOCKED on the nearest available rider, reserves capacity, inserts the offer and updates the durable job in one database statement inside the locked order transaction. H2 uses the portable equivalent. Independently, GET offers has a five-second bounded cache, invalidated after successful offer creation, acceptance and cancellation/expiry commits. Acceptance always re-reads and locks authoritative DB rows. A read racing invalidation or another app instance may see a stale list for up to the TTL; it cannot accept an expired or reassigned offer. When no live capacity exists the scheduler only processes jobs with pending offers and avoids repeated useless work.

## Timeout and failures
Offer expires at server time +30s. Accept checks expiry inside the locked transaction; late acceptance returns 409 even if the worker has not yet swept it. Worker expires pending offer, releases reservation and advances to nearest live candidate, excluding riders whose offer expired within last two minutes. No candidate => retry after one second. An expired offer can be retried later if no new candidate is available. Queue persists across restart. Offline riders are excluded after 60s; already assigned offline riders remain assigned intentionally (manual ops intervention would be needed to reassign active deliveries).

## Location scaling
A city-scale location workload is high-write, so coordinates are stored separately from transactional rider capacity rows. Update in place, with indexed latitude range and longitude bounding predicate followed by exact Haversine distance, filtering seen_at > now-60s. Writes do not contend with reservation row locks. For 100 riders pinging every 5s, ~20 location writes/s. At 50k orders/day average ~0.58 orders/s; peak rates require measuring. Larger cities benefit from PostGIS GiST KNN or Redis GEO with coalesced writes, but PostgreSQL avoids coordinating existence and capacity across databases for this scope. Search is exact within radius after the bounding filter. Server receipt time sets liveness; out-of-order device timestamps are not used.

## Security and payments
JWT signed with per-deployment secret, exp validated, actor role rechecked in DB with a bounded 30-second positive cache to reduce repeat query cost, resource ownership enforced. Eval hook explicitly env gated. Raw webhook bytes verified with constant-time HMAC comparison, 5-minute timestamp window, unique provider ID and locked order. No duplicate payment state change, no acceptance before paid. First valid event wins; amount mismatch rejects. Price/catalog and real refund reconciliation are out of scope.

## Route-aware dispatch and surge (bonus)
The existing locked reservation transaction stays unchanged; optional ranking only subtracts a bounded score bonus for a rider holding exactly one compatible READY order (accepted or unexpired pending offer) and at least two total slots. Pickup separation <=0.6 km and dropoff separation <=1.4 km use Haversine distance. Without a compatible candidate, the original distance ranking applies. Concurrent changes can invalidate compatibility hints, but cannot invalidate the authoritative capacity check, order lock, radius filter, or offer timeout.

The authenticated rider route endpoint reads only that rider's assigned READY/PICKED_UP orders. For up to two orders it enumerates feasible pickup/dropoff sequences and picks the shortest straight-line route; above two orders a nearest feasible stop heuristic is used. It advises the route and does not enforce a shared route ID or simulate road traffic. Each order must still independently be accepted and transition legally.

Every four seconds an aggregate snapshot counts ready/unassigned dispatch jobs and unreserved slots of online riders per 0.025-degree cell. Tier NORMAL/BUSY/SURGE controls a bounded due-time priority boost (0/1.5/3 seconds) within a limited oldest-first window, and compatible batching bonus (0.35/0.55/0.75 km). A stale snapshot falls back to normal; price, payment amount, capacity and search radius never change. Grid boundaries and straight-line distances are approximations; a production route solver, hysteresis/calibration, and road/travel-time information would improve the policy.

## API rate limiting (bonus)
Protected calls are budgeted by validated actor ID; rider location writes have a separate token bucket. Evaluation actor creation, admin bootstrap and webhook handlers use separate shared instance budgets. Token refill uses a monotonic clock and atomic map updates per key. The limiter is bounded in memory and returns 429 with Retry-After when exhausted. It is local to an app instance, not a distributed gateway; see RATE_LIMITING.md for limits and production tradeoffs. Dispatch processing does not pass through HTTP rate limiting.

## Realtime and AI
SSE sessions send immediate and changed snapshots; polling is once/sec per distinct subscribed order, so no sticky event loss after reconnect. Approx ETA uses Haversine, 22 km/h average speed, detour factor 1.25 and 90s pickup handling. Omits ETA for offline/unassigned customers; no invented traffic estimates. Support uses a tool interface for authorized order facts then deterministic delay classifier. Optional model can select tool; never allowed to supply final factual content or change ownership scope. At scale, replace polling with broker fan-out and dedicated gateway.

## Limitations and next steps
- The optional static browser demo is served by Spring Boot; it is a test harness rather than a production customer application. Swagger remains available. The demo calls the same API and reads authenticated SSE, while generating synthetic location pings. The eval-only mock-payment endpoint signs an event server-side and delegates to the existing verifier; real webhook contract and secrets remain unchanged. External map assets have an approximate coordinate fallback. Tokens are kept only in browser memory.
- Single app instance recommended; SSE snapshots work across instances against DB but scheduler/queue throughput and failover need more load testing.
- PostgreSQL schema SQL is initial schema, not versioned migrations.
- No full production signup/password recovery, catalog pricing/refunds, routing engine, road-network routing, calibrated production surge policy, distributed abuse protection, metrics dashboards or reassignment of already assigned offline deliveries.
- H2 integration tests are useful but not equivalent to PostgreSQL transaction isolation; run real deployment simulator and inspect logs before claiming scale.
- No invented test results or uptime claims. See BUILD_STATUS.md if present.

## AI walkthrough practice
1. Why lock order before rider? To serialize all offer/accept/status paths for same order; conditional capacity update handles distinct orders safely.
2. What if two calls accept one offer? First commits, repeat returns same accepted result; no duplicate load increments.
3. What if accepted after timeout? Expiry checked inside transaction before assignment, returns 409; worker releases reservation.
4. Why store location outside actor row? Avoid lock contention with dispatch; bounded current data volume.
5. Why use SQL queue? Atomic READY + job insert in one transaction, durable restart recovery, no external broker dependency.
6. What is missing for real 50k/day production? Actual peak profiling, PostGIS/Redis approach if needed, broker SSE, real maps, menus, abuse controls, ops tools.
