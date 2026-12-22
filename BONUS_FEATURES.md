# Combined bonus release — rate limiting, route-aware batching and surge

Apply this one patch with the existing security/SSE updates. It contains the complete
previous rate-limit patch plus both new dispatch bonuses. If the rate-limit patch was
already applied, the combined patch updates the same files. No new migrations,
external services, API key, or mandatory environment variables are required.

## 1. Route-aware batching
When a candidate rider has exactly one existing reservation/assignment for a READY
order and capacity for a second, compare the pickup separation (<=0.6 km) and
dropoff separation (<=1.4 km). An existing assignment or unexpired pending offer
can qualify. A compatible candidate gets a 0.35 km score bonus in NORMAL demand
(up to 0.75 km in SURGE). Candidates remain within the configured radius, online,
and capacity eligible. If no matching candidate qualifies, nearest-distance
selection remains the fallback, including other riders with free capacity.
These are bounded preference hints, not an absolute requirement that all orders
must geographically match; concurrent updates may make a hint stale.

For PostgreSQL, the added ranking is inside the existing atomic CTE's candidate
selection. It queries indexed assigned orders and pending offers. The original
FOR UPDATE SKIP LOCKED, conditional rider-capacity increment, unique order job,
single pending offer, and offer expiration behavior are unchanged. An H2-compatible
equivalent is used locally.

GET /api/riders/{id}/route (own rider or admin JWT) returns actual active assigned
orders, whether two compatible orders are present, and planned stops. With up to
two orders the planner tries all feasible sequences, minimizes Haversine distance,
and always respects pickup before dropoff per order. Already collected orders
only get dropoff stops. The route is advisory, not a navigation solution, and
does not change the mandatory order or offer contract. At larger rider capacities
the planner uses a nearest-feasible-stop heuristic.

## 2. Surge-aware assignment
Every 4 seconds, derive demand from unassigned READY jobs (including outstanding
offers) and supply from remaining capacity for riders seen within 60 seconds in
each 0.025-degree coordinate grid cell. Pressure = demand/max(1, available slots).
Demand <3 is NORMAL; otherwise pressure >=2 is SURGE, >=1 is BUSY, otherwise NORMAL.
This is a local pressure heuristic, not citywide pricing or road-aware demand prediction.

| Zone | Due-time priority boost | Compatible route bonus |
|---|---:|---:|
| NORMAL | 0 ms | 0.35 km |
| BUSY | 1500 ms | 0.55 km |
| SURGE | 3000 ms | 0.75 km |

The worker sorts a bounded oldest-first candidate window by effective due time.
Higher-pressure jobs get a limited boost; the same pressure also raises preference
for compatible batching, preserving available riders for other orders. If the
snapshot is unavailable or older than 15 seconds, use NORMAL. This is measured
from the actual database and does not depend on user-entered surge pricing.
Order totals, webhook verification, rider capacity, geographic radius, and legal
state transitions stay unchanged.

GET /api/dispatch/surge?lat=...&lng=... (restaurant, rider or admin JWT)
reports demand/slots, pressure tier, effective boosts, freshness and sample timestamp.

Optional toggles (both default true): BATCHING_ENABLED and SURGE_ENABLED.
When disabled, route reads remain available but dispatch uses the original
nearest-distance score and/or normal queue-order priority. RATE_LIMIT_ENABLED is
also true by default; documented in RATE_LIMITING.md.

## 3. Token-bucket rate limiting
The prior rate limiter is included unchanged. See RATE_LIMITING.md for quotas,
HTTP 429 Retry-After, local rate tests and global-budget limitations.

## Install and live verification
Use the combined ZIP extracted into the existing repository root. Run `mvn clean test`,
commit the changes, push and redeploy once. After the new commit is live:

```powershell
python scripts/rate_limit_test.py --base "https://tomato-live-backend-9xbo.onrender.com"
python scripts/dispatch_bonus_test.py --base "https://tomato-live-backend-9xbo.onrender.com"
```
For the dispatch bonus test, set WEBHOOK_SECRET to the configured evaluator secret in
your terminal first. The test creates two synthetic riders and real synthetic orders,
verifies that a compatible second order is deliberately offered to the first rider
even though an idle rider is closer, verifies pickup/dropoff ordering, creates six
extra READY orders to trigger surge, then cancels the extra synthetic test orders
and completes the pair. Do not run concurrently with other demos or benchmarks;
wait at least 60 seconds between repeated runs. Check the actual output.

Next run the existing security script and the 300-order benchmark separately.
Cloud execution time and correctness on the newly deployed PostgreSQL build remain
to be verified; the earlier 99.3-second benchmark was obtained before these bonuses.
Do not overwrite or misrepresent that result.

## Engineering tradeoffs
Straight-line route distance, fixed grid cells, bounded queue boosts and refreshed
demand snapshots are intentionally simple. This is not GPS road routing, an
independent production benchmark, or a guarantee of 50,000 orders/day throughput.
The route preference may choose a rider who is slightly farther than the nearest
idle one; the bounded bonus is the explicit trade-off for sharing a route.
No additional database locks or cross-order atomic batch transaction are introduced.
The same rider accepts each offer independently, so either can expire or cancel.
Production improvements: route travel-time estimates, detour/time-window checks,
surge smoothing, bounded fairness measurements, and multi-instance limiter storage.

## Pre-deployment verification
The combined source passed all 15 local Java tests. The PostgreSQL candidate query
also passed a read-only EXPLAIN on Neon (planning only, not execution). The new
end-to-end HTTP run's output could not be recovered after a workspace restart,
so its result is unverified. Run the supplied live checks after redeployment.
