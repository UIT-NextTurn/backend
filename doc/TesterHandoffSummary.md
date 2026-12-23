# NextTurn Backend — Tester Handoff Summary (Issue #52)

Consolidated index of all verification suites, code fixes, live test results, and reproduction commands for handing off QA artifacts.

## 1. Completed Pull Requests & Issues

| Issue | PR / Commit | Scope | Final Status |
|---|---|---|---|
| **#40** Integration Tests | [PR #78](https://github.com/UIT-NextTurn/backend/pull/78) (`8a1ef0d`, merged) + follow-up PR | Full-stack Testcontainers (MySQL 8.4 + Valkey 8.0) E2E flows: `AppointmentFlowIntegrationTest`, `WalkInFlowIntegrationTest`, `CalendarDoubleBookingConcurrencyIntegrationTest`, `TicketSequenceConcurrencyIntegrationTest` | **4 / 4 PASS** on CI (`51302855111`); ticket concurrency expanded 5 → **15** parallel callers |
| **#41** Smoke Test | [PR #82](https://github.com/UIT-NextTurn/backend/pull/82) (`6d72f88`, merged) | Non-destructive 54-check smoke suite + unknown-tenant `404 TENANT_001` & JDBC connection-leak fix | **54 PASS / 0 FAIL / 0 SKIP** live on `a1f2277` *(on `6e18498` at `16:59 ICT`: 53/54, only `appointment_slots` returned `404 APPT_009` because today's shift closed)* |
| **#49** SSE Sync Latency | [PR #83](https://github.com/UIT-NextTurn/backend/pull/83) (`a1f2277`, merged) | `call-next` → Lobby TV & per-ticket SSE latency benchmark | **250 / 250 delivered (0 missed)** at 50 viewers; Lobby p50 **34.4–44.5 ms** (~10 ms spread) |
| **#48** Load & Stress Test | [PR #83](https://github.com/UIT-NextTurn/backend/pull/83) (`a1f2277`, merged) | `k6` `baseline`, `ramp`, `stress`, `ticket_spike` suite + report | **1,010.3 req/s**, **0.00% errors** at 100 VUs; **0 duplicate ticket codes** |
| **#50** Latency Refactor | [PR #84](https://github.com/UIT-NextTurn/backend/pull/84) (`6e18498`, merged) | Jittered exponential lock backoff + default `show-sql`/`format_sql` = `false` | **`ramp` p95 cut −52.1%** (`62.0 → 29.7 ms`), **p90 −47.8%**, **max −43.0%**, **RAM −758 MB** |
| **Unit / Slice Tests** | Automated CI (Java 25) | Full Maven test suite (`./mvnw -B test`) | **735 run, 0 failures, 0 errors, 4 skipped** (`BUILD SUCCESS`) |

## 2. Detailed Reports & Scripts

- Smoke Test Report: [`doc/SmokeTestReport.md`](./SmokeTestReport.md)
- Smoke Test Runner: [`scripts/smoke_test.py`](../scripts/smoke_test.py)
- Load, Stress & SSE Latency Report: [`doc/PerformanceAndSseReport.md`](./PerformanceAndSseReport.md)
- SSE Sync Latency Runner: [`scripts/sse_latency_test.py`](../scripts/sse_latency_test.py)
- `k6` Load & Stress Suite: [`scripts/load_test.js`](../scripts/load_test.js)

## 3. Quick Reproduction Commands

```bash
# 1. Smoke test (public + auth + RBAC + SSE bootstrap)
python3 scripts/smoke_test.py \
  --env-file /path/to/backend/.env \
  --keycloak-url http://localhost:8180 \
  --keycloak-host-header nextturn-dev:8180 \
  --tenant shop-b \
  --superadmin-user superadmin --superadmin-pass "$SUPERADMIN_PASS" \
  --admin-user admin-shop-b --admin-pass "$ADMIN_PASS" \
  --counter-user counter-shop-b --counter-pass "$COUNTER_PASS"

# 2. SSE sync latency (#49) — 50 concurrent Lobby TV viewers
python3 scripts/sse_latency_test.py \
  --env-file /path/to/backend/.env \
  --keycloak-url http://localhost:8180 \
  --keycloak-host-header nextturn-dev:8180 \
  --tenant shop-b \
  --counter-user counter-shop-b --counter-pass "$COUNTER_PASS" \
  --viewers 50 --iterations 5 --include-ticket-sse --confirm-writes

# 3. k6 read-only ramp (#48) — 10 -> 50 -> 100 VUs (90s)
podman run --rm --network host -v "$PWD/scripts:/scripts:ro,Z" docker.io/grafana/k6:latest \
  run -e BASE_URL=http://localhost:8080 -e TENANT=shop-b -e SCENARIO=ramp -e APPT_DATE=2026-12-24 /scripts/load_test.js

# 4. k6 ticket uniqueness spike (#48 / #40) — run during shift hours (08:00-17:00 ICT)
podman run --rm --network host -v "$PWD/scripts:/scripts:ro,Z" docker.io/grafana/k6:latest \
  run -e BASE_URL=http://localhost:8080 -e TENANT=shop-b -e SCENARIO=ticket_spike \
  -e VUS=20 -e ITERATIONS=40 -e CONFIRM_WRITES=true /scripts/load_test.js
```

## 4. Open Items / Notes

- Set `SPRING_JPA_SHOW_SQL=false` in the server's `backend/.env` (currently overrides PR #84's `application.yml` default of `false`).
- Run one clean `ticket_spike` during open shift hours (`08:00–17:00 ICT`) on a service with `>= 40` remaining walk-in capacity to capture exact `TICKET_ERR` counts after PR #84.
- Apply Caddy unbuffered SSE delivery config (tracked in `doc/SseFixesSummary.md`).
- Automated CD pipeline is healthy after disabling Tailscale SSH on `ryan-a1` (`sudo tailscale set --ssh=false`).
