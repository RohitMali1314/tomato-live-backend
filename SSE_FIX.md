# SSE disconnect cleanup
22 Dec 2026

Render runtime logs contained three AsyncRequestNotUsableException errors caused by a second response flush in TrackingService.send after an unusable SSE response. This is consistent with a disconnected client; the logs do not establish the underlying network cause, nor do they establish the cause of the separate simulator HTTP 520.

Changes:
- Remove a broken SSE subscription after an IOException; do not complete/flush its already-broken response a second time.
- Avoid writing another JSON error response for AsyncRequestNotUsableException.
- Keep real unexpected snapshot/runtime failures on an error completion path; continue sending tracking snapshots and heartbeats for active streams.
- Add a regression test for removing a broken stream without completing it again.

The dispatch and payment algorithms, data model, frontend, and API contracts are unchanged. No new environment variables or database reset required.

Apply ZIP at the project root, run `mvn clean test`, then commit and deploy only if the tests pass. Test the dashboard lifecycle and monitor runtime logs after opening/closing tracking. This patch has not been validated on Render and is not claimed to fix HTTP 520 or guarantee a two-minute benchmark.

AI assisted this targeted correction and its test. Review the code before submission.

Local verification: Java 21 compilation succeeded; seven JUnit tests passed (six integration tests + one disconnect regression test).
