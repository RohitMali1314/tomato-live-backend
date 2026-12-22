# Build / verification status — 22 December 2026

## Observed results
- Java 21 source and test classes compiled with Eclipse ECJ 3.40.0.
- Spring Boot 3.5.8 application initialized on Java 21 with H2 (PostgreSQL compatibility mode).
- JUnit Platform execution: **4 tests found, 4 passed, 0 failed**.
  - statePaymentAuthAndIdempotency
  - concurrentCreationAndCapacity
  - healthAndTracking
  - expiredOfferMovesToNextAndOfflineExcluded
- HTTP GET /health: {"status":"UP"}
- HTTP GET /v3/api-docs: returned 15 API paths; all mandatory route names present.
- Standalone simulator against local HTTP app: 100 moving riders, 200 orders created, 200 ready, 200 delivered; no double_assignment/capacity_violation reported; process exited 0 (elapsed reported 6.0 seconds, excludes startup). This is a local H2 smoke/load result, not a PostgreSQL/cloud benchmark.
- Python simulator syntax checked.

## Remaining verification
- This environment provided a Java runtime but no JDK javac or Docker. Maven fetched dependencies but its standard compiler failed because the installed compiler did not support release 21. Alternate compiler + JUnit execution verified the Java source; build the standard Maven/Docker package with a full JDK 21.
- PostgreSQL, container image, cloud hosting, external LLM provider, and the evaluator's 300-order run were not verified in this environment.
- CI workflow includes H2 tests, Docker build, and PostgreSQL integration test job. The PostgreSQL test connection is configurable via TEST_JDBC_URL / TEST_DB_USER / TEST_DB_PASSWORD; run this workflow after pushing to GitHub.
- No GitHub repo, deployed URL, or uptime claim is included.

## Before submission
1. Read and understand implementation; confirm competition AI policy and record actual modifications.
2. Run all CI jobs and simulator against your deployed PostgreSQL service.
3. Check /docs in incognito and exercise every required contract endpoint.
4. Keep the app continuously accessible for the required deadline.
