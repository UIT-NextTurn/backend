# NextTurn Backend Load, Stress & SSE Sync Latency Report (#48 / #49 / #50)

Benchmarks executed against the live `nextturn-backend` stack (single instance, 4 vCPU / 22 GiB RAM host shared with `trang-nguyen-staging-web` and `vm-cloudflared`).

> **Deployment status**: Resolved. After disabling Tailscale SSH on `ryan-a1` (`sudo tailscale set --ssh=false`) so standard OpenSSH handles port `22`, both `a1f2277` (PR #82 + #83) and `6e18498` (PR #84) deployed cleanly via `CI → Database Migration → CD`.

## Reusable Scripts

- [`scripts/sse_latency_test.py`](../scripts/sse_latency_test.py) — Measures `POST /api/v1/queue/call-next` HTTP latency vs. end-to-end Lobby TV & per-ticket SSE delivery latency across N concurrent viewers (**#49**).
- [`scripts/load_test.js`](../scripts/load_test.js) — `k6` load/stress suite with `baseline`, `ramp`, `stress`, and `ticket_spike` scenarios (**#48**). Now accepts `APPT_DATE` and logs `TICKET_ERR:<status>:<errorCode>` on write failures.

## 1. SSE Sync Latency (#49 — `5a9c615`)

Tenant `shop-b`, 5 warm walk-in → `call-next` → `serve` → `complete` cycles per run:

| Run | Lobby Deliveries | `call-next` HTTP (p50 / p95 / max) | Ticket SSE `CALLING` (p50 / p95 / max) | Lobby 1st Viewer (p50 / p95 / max) | Lobby Last Viewer (p50 / p95 / max) |
|---|---:|---:|---:|---:|---:|
| **10 viewers** (includes cold iter 1) | **50 / 50** (0 missed) | 28.8 / 103.1 / 121.5 ms | *(matcher fixed before 50v run)* | 41.8 / 131.8 / 153.1 ms | 44.2 / 136.8 / 157.9 ms |
| **50 viewers** (warm) | **250 / 250** (0 missed) | **21.6 / 25.8 / 26.7 ms** | **32.2 / 38.5 / 40.0 ms** | **34.4 / 40.5 / 41.9 ms** | **44.5 / 50.9 / 51.9 ms** |

**Takeaway**: Post-commit async SSE fan-out adds only **~11–23 ms** after `call-next` returns, with **~10 ms spread** between the 1st and 50th concurrent Lobby TV subscriber and **0 dropped events**.

## 2. Read-Only Load & Before/After Ramp (#48 / #50)

Mixed read workload: `GET /api/v1/health`, `/api/v1/public/services`, `/api/v1/public/calendar/settings`, `/api/v1/public/queue/display`, `/api/v1/public/appointments/slots` (tenant `shop-b`).

### Baseline (`5a9c615`)
| Scenario | VUs & Duration | Total Reqs | Req/s | Error Rate | avg | p50 | p90 | p95 | max | Backend RAM |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| **`baseline`** | 15 VUs, 20s | 7,066 | 349.8 | **0.00%** | 7.9 ms | 5.2 ms | 12.6 ms | 18.5 ms | 190.0 ms | 2.345 → 2.374 GB |

### `ramp` Comparison (`10 → 50 → 100 VUs, 90s`) — Before vs. After PR #84 (`6e18498`)

| Metric | Before (`5a9c615`) | After PR #84 (`6e18498`, `APPT_DATE=2026-12-24`) | Change |
|---|---:|---:|---:|
| Total requests | 87,361 | **90,981** | **+4.1%** |
| Throughput | 968.6 req/s | **1,010.3 req/s** | **+4.3%** |
| Error rate | **0.00%** | **0.00%** | — |
| Avg latency | 13.36 ms | **9.82 ms** | **−26.5%** |
| p50 (median) | 4.89 ms | 6.57 ms | +1.68 ms |
| **p90 latency** | 38.53 ms | **20.11 ms** | **−47.8%** |
| **p95 latency** | 61.99 ms | **29.72 ms** | **−52.1%** |
| **Max latency** | 363.37 ms | **207.00 ms** | **−43.0%** |
| Backend RAM (post-ramp) | 2.885 GB | **2.127 GB** | **−758 MB** |

*(Note: After PR #84, Hibernate `format_sql` is disabled in the container, while `SPRING_JPA_SHOW_SQL=true` is still explicitly set in the server's `backend/.env` and overrides the new `false` default in `application.yml`. Setting `SPRING_JPA_SHOW_SQL=false` in `.env` should cut tail latency further.)*

## 3. Concurrent Write Spike — Walk-In Ticket Issuance (#48 / #40)

Command (`5a9c615`): `SCENARIO=ticket_spike`, `VUS=20`, `ITERATIONS=40`, `CONFIRM_WRITES=true` (`POST /api/v1/public/tickets` on `shop-b` `CONSULT_GENERAL`).

- **Uniqueness (correctness)**: **6 emitted (`C-011`..`C-016`), 6 unique, 0 duplicates** across all VUs.
- **Availability**: **6 / 40 succeeded (15%), 34 / 40 rejected (85.0%)**.
- **Latency**: avg `194.7 ms`, p50 `130.4 ms`, p90 `448.9 ms`, p95 `497.1 ms`, max `542.2 ms`.
- **Important correction / root-cause note**:
  - `shop-b`'s `CONSULT_GENERAL` service has a **shift capacity of `16` walk-in tickets** for `2026-12-23` (`totalShiftMinutes / standardDuration`, confirmed in logs: `walkin_capacity_full issued=16 maxCapacity=16`).
  - The earlier **#49** SSE latency runs already consumed **10 tickets (`C-001`..`C-010`)**, so this spike filled the **final 6 remaining slots (`C-011`..`C-016`)**.
  - Because the initial `load_test.js` did not log per-error `errorCode`, the 34 rejections reflect `TICKET_011` (`WALK_IN_CAPACITY_FULL`) and/or `TICKET_LOCK_CONFLICT` — not solely lock contention.
  - `scripts/load_test.js` now logs `TICKET_ERR:<status>:<errorCode>` so a fresh run during open shift hours (`08:00–17:00 ICT`) on a tenant with `>= 40` remaining capacity will cleanly measure PR #84's jittered lock backoff in isolation.
  - All 6 created spike tickets were called, served, and completed to leave `shop-b` clean.

## 4. Remaining Follow-Ups for #50

1. **[Env Config] Set `SPRING_JPA_SHOW_SQL=false` in server `backend/.env`** — PR #84 changed the `application.yml` default to `false`, but `.env` currently overrides it to `true`.
2. **[Re-measure During Shift Hours] Fresh `ticket_spike` on `6e18498`** — Run on a service/tenant with `>= 40` open walk-in slots between `08:00–17:00 ICT` to verify 0 `TICKET_LOCK_CONFLICT` rejections and exact `TICKET_ERR` breakdown.
3. **[CI Stability] Monitor/stabilize `DashboardStreamCookieRevocationEvictionTest`** — Flaked once on `main` CI (`51287802580`), passed on rerun and all subsequent runs.
4. **[Infra / SSE] Apply Caddy unbuffered SSE config** noted in `doc/SseFixesSummary.md`.
