# Bonus: API rate limiting

The app now applies token-bucket budgets in memory. Each bucket begins full,
consumes one token per request, and refills continuously according to its configured
per-minute rate. A denied request returns HTTP 429, a positive Retry-After header
(seconds), and the same JSON error shape:
```json
{"error":{"code":"RATE_LIMITED","message":"Too many requests; retry later"}}
```

## Default limits

| Scope | Refill/minute | Burst |
| --- | ---: | ---: |
| Validated actor, general protected operations | 600 | 300 |
| Validated actor, rider location POST | 60 | 10 |
| Evaluation actor creation, shared instance budget | 60 | 30 |
| Admin bootstrap, shared instance budget | 30 | 10 |
| Signed payment webhook route, shared instance budget | 1200 | 600 |

At 5-second rider location intervals the expected traffic is 12 pings per rider/minute,
well below the location refill rate. The general budget and webhook budget are
intentionally generous for the challenge's 300-order workload. No required route/body
or success response changed. The dispatch worker does not consume an HTTP budget.
The mock payment demo belongs to its authenticated customer's general budget.

Defaults work without adding any environment variables. Optional settings:
`RATE_LIMIT_ENABLED` (true), `RATE_GENERAL_PER_MINUTE` (600),
`RATE_GENERAL_BURST` (300), `RATE_LOCATION_PER_MINUTE` (60),
`RATE_LOCATION_BURST` (10). Positive integer budgets required; the public endpoint
budgets are fixed constants. No database changes or external dependencies.

## Implementation and tradeoffs

Authenticated buckets are keyed by verified actor identity, not by an untrusted
IP header, so one rider's burst does not throttle another. The two authenticated
budget categories are separate. A concurrent map serializes updates per key; a
monotonic clock calculates refill. A fixed 50,000-entry bound limits memory growth,
with fully refilled idle buckets evicted after ten minutes. If the map is full, new
keys receive 429 until capacity becomes available.

This is an instance-local control suitable for the one-deployable challenge. It
does not attempt to stop volumetric denial of service, malformed traffic before
controller binding, or invalid JWTs before verification; public endpoint budgets
are shared and can throttle legitimate traffic during attacks. In a multi-instance
production deployment use an edge gateway and a shared/atomic limiter (e.g. Redis)
alongside distributed abuse controls. Restart resets buckets. Health and OpenAPI
are not rate-limited. Keep eval mode disabled for real customers.

## Verify
Run `mvn clean test`. The unit tests check per-key concurrency, refill, bounded
storage and separate actors. The Spring HTTP test verifies HTTP 429, Retry-After
and a separate rider's healthy location request.

With the demo instance live and evaluation mode enabled:
```powershell
python scripts/rate_limit_test.py --base "https://tomato-live-backend-9xbo.onrender.com"
```
The script creates two synthetic riders and sends 30 parallel location requests
for only one. It must observe both 200 and 429, correct error/header, a 200 for
the other rider, and a 200 after quota refill. It does not place any order or
delete existing data. If network delays make all requests fit the refill rate,
the smoke test reports INCONCLUSIVE rather than falsely claiming a pass.

Also rerun the existing security test and normal 300-order simulator sequentially.
Do not run the rate test or demo during the benchmark.

AI assistance: ChatGPT helped implement the limiter, regression tests and documentation.

## Observed local verification
- Java 21 compilation succeeded; 11/11 JUnit tests passed.
- Real local HTTP rate-limit smoke test (with default quotas): 10 accepted, 20 returned 429; the second rider received 200, and the first rider received 200 after refill.
- A first combined rate/security test used identical coordinates, so previously provisioned riders competed for the security test's offer; the latter stopped after 29 checks and cancelled its test order. Changed the rate smoke-test location to a separate synthetic area, reran both on a new local instance, and observed the rate test pass and all 41/41 security checks pass.
- Normal 300-order simulator on local Java/H2 with rate limiting enabled: 300 created, 300 ready, 300 delivered, elapsed 14.7s, no reported errors. This is a local functional result, not comparable to the 99.3s deployed PostgreSQL result from before this patch.
- Render deployment, live rate-limit proof and cloud benchmark for this patch remain pending.
