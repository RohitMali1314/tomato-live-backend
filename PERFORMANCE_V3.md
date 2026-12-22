# Tomato Live — cloud performance patch V3

## Previous live results (user-run)
- Original: created 300, ready 300, delivered 70, total elapsed 194.8s.
- V2: created 300, ready 300, delivered 181, total elapsed 160.1s.
- A read-only Neon inspection after V2 reported 182 delivered, 118 ready/unassigned, 86 expired offers, zero actors above capacity. These were snapshots at slightly different times from the simulator result.

## V3 changes
- PostgreSQL-native atomic CTE for selecting the nearest live/radius-filtered rider using exact Haversine ordering and SKIP LOCKED, conditionally reserving capacity, inserting the offer, and advancing the dispatch job in one round trip. Runs after acquiring the order row lock. H2 portable path retained for tests.
- Skip polling unassignable jobs when all riders are offline or at capacity. Still process pending offers so expiry releases reservations.
- Cached offer reads for at most five seconds, bounded approximately to 4096 riders, invalidated after offer-changing transaction commits. Stale reads cannot authorize accepts: the acceptance path checks authoritative rows, assignment and expiry inside the order lock. Stale cache is possible up to TTL when read races invalidation or across multiple app instances.
- Cached restaurant coordinates for at most 30 seconds (immutable in this API).
- Simulator polls every 1.5s instead of every 1s to reduce redundant polling traffic. Location pings still target five seconds. All real order/payment/offer/accept/pickup/delivery calls and success checks remain. Simulator workload/timings should not be presented as identical across versions because poll implementation changed.

## Tests actually performed
- Java 21 source/test compilation succeeded (ECJ).
- All five H2 integration tests passed, including a new cache invalidation test.
- Actual PostgreSQL accepted EXPLAIN for the CTE.
- Executed the exact CTE on the user's Neon server with transaction-scoped TEMP tables (ON COMMIT DROP), isolated from public and neon_auth schemas. Nearest online rider selected, offline/full candidates excluded, reservation 0→1, pending offer inserted and queue due time updated. Temporary rows automatically dropped. Existing public records untouched. This was a query-level smoke test, not a PostgreSQL concurrency/load test.

## Next
Apply this patch on top of V2, run mvn clean test, push actual commit and redeploy. Preserve your environment variables. Retest on a freshly cleared dedicated test dataset only after authorizing cleanup; do not delete real customer data. The V3 cloud benchmark is not yet measured, and free instance/DB limits may still prevent completing within 120 seconds. Do not claim a pass until verified.
