# NextTurn Backend Load, Stress & SSE Sync Latency Report (#48 / #49)

Benchmarks executed against the live `nextturn-backend` stack (commit `5a9c615`, single instance, 4 vCPU / 22 GiB RAM host shared with `trang-nguyen-staging-web` and `vm-cloudflared`).

> **Deployment note**: PR #82 (`6d72f88`, unknown-tenant `404 TENANT_001` fix) merged and passed CI (`51287802580` on rerun after a flaky `DashboardStreamCookieRevocationEvictionTest` failure), but `Database Migration` (`51288501152`) was blocked by Tailnet SSH ACL (`tailnet policy does not permit you to SSH to this node` on `100.94.57.125:22`), so the live container remained on `5a9c615` during these runs.

## Reusable Scripts

- [`scripts/sse_latency_test.py`](../scripts/sse_latency_test.py) — Measures `POST /api/v1/queue/call-next` HTTP latency vs. end-to-end Lobby TV & per-ticket SSE delivery latency across N concurrent viewers (**#49**).
- [`scripts/load_test.js`](../scripts/load_test.js) — `k6` load/stress suite with `baseline`, `ramp`, `stress`, and `ticket_spike` scenarios (**#48**).

## 1. SSE Sync Latency (#49)

Tenant `shop-b`, 5 warm walk-in → `call-next` → `serve` → `complete` cycles per run:

| Run | Lobby Deliveries | `call-next` HTTP (p50 / p95 / max) | Ticket SSE `CALLING` (p50 / p95 / max) | Lobby 1st Viewer (p50 / p95 / max) | Lobby Last Viewer (p50 / p95 / max) |
|---|---:|---:|---:|---:|---:|
| **10 viewers** (includes cold iter 1) | **50 / 50** (0 missed) | 28.8 / 103.1 / 121.5 ms | *(matcher fixed before 50v run)* | 41.8 / 131.8 / 153.1 ms | 44.2 / 136.8 / 157.9 ms |
| **50 viewers** (warm) | **250 / 250** (0 missed) | **21.6 / 25.8 / 26.7 ms** | **32.2 / 38.5 / 40.0 ms** | **34.4 / 40.5 / 41.9 ms** | **44.5 / 50.9 / 51.9 ms** |

**Takeaway**: Post-commit async SSE fan-out adds only **~11–23 ms** after `call-next` returns, with **~10 ms spread** between the 1st and 50th concurrent Lobby TV subscriber and **0 dropped events**.

## 2. Read-Only Load & Ramp Tests (#48)

Mixed read workload: `GET /api/v1/health`, `/api/v1/public/services`, `/api/v1/public/calendar/settings`, `/api/v1/public/queue/display`, `/api/v1/public/appointments/slots` (tenant `shop-b`).

| Scenario | VUs & Duration | Total Reqs | Req/s | Error Rate | avg | p50 | p90 | p95 | max | Backend RAM |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| **`baseline`** | 15 VUs, 20s | 7,066 | 349.8 | **0.00%** | 7.9 ms | 5.2 ms | 12.6 ms | 18.5 ms | 190.0 ms | 2.345 → 2.374 GB |
| **`ramp`** | 10 → 50 → 100 VUs, 90s | 87,361 | **968.6** | **0.00%** | 13.4 ms | 4.9 ms | 38.5 ms | 62.0 ms | 363.4 ms | 2.374 → 2.885 GB |

Container snapshot after `ramp`: `nextturn-mysql` 639.9 MB, `nextturn-valkey` 14.7 MB, `nextturn-keycloak` 808.2 MB, `nextturn-backend` 2.885 GB.

## 3. Concurrent Write Spike — Walk-In Ticket Issuance (#48 / #40)

Command: `SCENARIO=ticket_spike`, `VUS=20`, `ITERATIONS=40`, `CONFIRM_WRITES=true` (`POST /api/v1/public/tickets` on a single service in `shop-b`).

- **Uniqueness (correctness)**: **6 emitted (`C-011`..`C-016`), 6 unique, 0 duplicates** across all VUs.
- **Availability under burst**: **6 / 40 succeeded (15%), 34 / 40 failed (85.0%)**.
- **Latency**: avg `194.7 ms`, p50 `130.4 ms`, p90 `448.9 ms`, p95 `497.1 ms`, max `542.2 ms`.
- **Root cause**: `TenantTicketSequenceGeneratorImpl.acquireTicketLock()` holds the Valkey mutex across the entire DB transaction and uses a fixed retry cap of **`10 × 50 ms = ~500 ms`**. Under a 20-VU burst on one service, throughput saturates at ~10.9 tickets/s and requests waiting >500 ms fail with `TICKET_LOCK_CONFLICT`.
- All 6 created spike tickets were subsequently called, served, and completed to leave `shop-b` clean.

## 4. Prioritized Refactor Recommendations for #50

1. **[P0 — Write Burst Resilience] Reduce ticket lock scope / add jittered backoff**
   - `TenantTicketSequenceGeneratorImpl` already increments sequences atomically via Valkey Lua (`SEQUENCE_INCR_SCRIPT`). Avoid holding the coarse Valkey mutex across the full JPA transaction (or use adaptive jittered backoff with a larger retry budget) so a 20-user burst doesn't reject 85% of requests.
2. **[P1 — I/O & Tail Latency] Disable Hibernate SQL stdout logging**
   - Container logs currently print full formatted SQL queries; turn off `show-sql` / SQL stdout logging before production and future stress comparisons.
3. **[P1 — CI Stability] Stabilize `DashboardStreamCookieRevocationEvictionTest`**
   - Flaked once on `main` CI run `51287802580` (`expected: 0 but was: 1`), passed on rerun and local JDK 25 run.
4. **[P1 — Infra / SSE] Apply Caddy unbuffered SSE config & Tailscale ACL fix**
   - Revisit Caddy SSE buffering noted in `doc/SseFixesSummary.md`, and restore Tailnet SSH ACL so `Database Migration` / `CD` can deploy `6d72f88`.
