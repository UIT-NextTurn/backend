# NextTurn Backend SSE Fixes Summary

## Status Overview

| Item | Priority | Status |
|---|---|---|
| **#1** Stale subscriber failure isolation | P0 | Fixed |
| **#2** Multiple concurrent viewers per ticket | P0 | Fixed |
| **#3** Bounded DB reads & async post-commit fan-out | P0 | Fixed |
| **#4** Periodic SSE heartbeat & dead-peer cleanup | P0 | Fixed |
| **#5** Browser-direct Dashboard SSE authentication (Option A: short-lived single-use query token) | P0 | Fixed |
| **#6** Long-lived streams & explicit `retry:` reconnect pacing | P1 | Fixed |
| **#7** Event `id:`, `Last-Event-ID` replay, and subscribe-vs-snapshot race protection | P1 | Fixed |
| **#8** Multi-instance fan-out across replicas via Valkey Pub/Sub | P1 | Pending (single-instance memory only) |
| **#9** Per-tenant & global SSE subscriber limits + lock-free registries | P1 | Fixed |
| **#10** CORS allowed headers (`X-Tenant-Code`, `X-Tenant-Id`, `X-Widget-Key`, `Last-Event-ID`) | P1 | Fixed |
| **Caddy** Unbuffered SSE delivery (exclude SSE paths from compression) | Infra | Not yet applied |

---

## What Changed

### 1. Isolated Subscriber Failures (#1)
- Any transport or state error on a single SSE connection (`IOException`, `IllegalStateException`, or unexpected runtime error) is caught per subscriber across Lobby, Ticket, and Dashboard streams.
- Only the failing connection is completed and removed; all remaining healthy subscribers continue receiving events.
- Post-commit notification, analytics, and SSE fan-out hooks are individually isolated so subscriber failures can never fail an already-committed staff HTTP request.

### 2. Multiple Concurrent Viewers per Ticket (#2)
- Ticket subscriptions now store a set of active connections per ticket rather than a single connection.
- Opening the same ticket on multiple devices or browser tabs (e.g., phone and laptop) delivers every update to all viewers. Closing one device removes only that connection.

### 3. Bounded Query Cost & Async Post-Commit Fan-Out (#3)
- **Eliminated N+1 reads:** Queue progress broadcasts now batch-fetch subscribed tickets, active serving status, and waiting queue ordering in at most **3 DB queries total** per event (bounded regardless of subscriber count), while keeping the full per-ticket SSE payload (`queuePosition`, `peopleAheadCount`, `estimatedWaitMinutes`, `approachingTurnAlert`, `feedbackToken`, etc.).
- **Latency isolation:** Post-commit queue side effects (alerts, feedback survey prep, analytics sync, and SSE broadcasts) now run asynchronously after transaction commit on a dedicated bounded worker pool (`4–16` threads, `500`-item queue, non-blocking drop policy on overflow) with tenant and trace context propagation. Staff actions such as `call-next` return immediately even if subscriber sockets stall.
- **Virtual-thread isolation:** Unqualified `@Async` background tasks (such as SMTP email sending) remain on Java 25 Virtual Threads, separate from the bounded SSE fan-out pool.

### 4. Periodic Heartbeat & Long-Lived Streams (#4 & #6)
- Removed the hard 30-minute SSE disconnect timeout across all streams so Lobby TVs and dashboards stay connected indefinitely.
- Added a periodic SSE comment keepalive (`:heartbeat`) every **20 seconds** across Lobby, Ticket, and Dashboard streams. Any connection whose heartbeat write fails is immediately evicted and completed.
- Initial snapshot events (`INITIAL_DISPLAY`, `INITIAL_SNAPSHOT`) now include `retry: 3000` (3-second reconnect pacing).
- Concurrent heartbeats and live events are serialized per connection to prevent interleaved SSE frames.

### 5. Browser-Direct Dashboard SSE Auth (#5 — Option A)
- Added short-lived, single-use stream token minting for authenticated browsers (raw JWTs are never placed in URLs):
  - `POST /api/v1/dashboard/overview/stream-token` (requires `ROLE_TENANT_ADMIN` via `Authorization: Bearer <jwt>`)
  - `POST /api/v1/central/dashboard/overview/stream-token` (requires `ROLE_SUPERADMIN` via `Authorization: Bearer <jwt>`)
- Each token is a 256-bit opaque string with a **30-second TTL**, bound strictly to `(userId, tenantCode, streamScope, authorities)`, stored in Valkey (with a bounded in-memory fallback), and consumed atomically on first use.
- `GET /api/v1/dashboard/overview/stream?streamToken=...` and `GET /api/v1/central/dashboard/overview/stream?streamToken=...` authenticate directly without `Authorization` or `X-Tenant-Code` headers.
- Replaying a used token, using an expired token, or using a token on the wrong dashboard stream returns `401 Unauthorized`.
- Standard `Authorization: Bearer <jwt>` authentication on both dashboard streams remains supported unchanged.

### 6. Event IDs, `Last-Event-ID` Replay & Subscribe Ordering (#7)
- Every initial snapshot and live SSE event now emits a monotonic `id:` (`<bootEpoch>-<sequence>`). Stale IDs from previous server restarts are safely ignored.
- Added a bounded per-channel replay ring buffer (default **100 events**) and optional `Last-Event-ID` request header handling on all 4 SSE endpoints.
- Reconnecting with `Last-Event-ID` replays missed events in chronological order (including Lobby TV call/recall announcements emitted during brief disconnects), with per-connection sequence tracking preventing duplicates or out-of-order frames.
- Closed the subscribe-vs-snapshot race so events firing while the initial snapshot is being loaded are not silently lost.

### 7. Per-Tenant & Global Subscriber Caps (#9)
- Added lock-free connection caps shared across Lobby, Ticket, and Dashboard streams:
  - Per tenant: **1,000** concurrent SSE connections
  - Platform dashboard: **200** concurrent SSE connections
  - Global backend ceiling: **6,000** concurrent SSE connections (preserving container headroom for REST traffic)
- Exceeding a cap rejects new SSE subscriptions with HTTP `429 Too Many Requests` (including when `Accept: text/event-stream` is sent).
- Disconnecting or evicting a connection releases its slot idempotently.
- Replaced copy-on-write lists with lock-free concurrent sets for `O(1)` subscribe/disconnect without array copying.

### 8. CORS Headers (#10)
- Added `X-Tenant-Code`, `X-Tenant-Id`, `X-Widget-Key`, and `Last-Event-ID` to the default allowed CORS headers alongside `allow-credentials: true` and origin pattern matching.

---

## Frontend Integration Notes

### Opening a Dashboard SSE Stream from the Browser
1. Call the mint endpoint with the user's normal `Authorization: Bearer <jwt>` header:
   - Tenant Dashboard: `POST /api/v1/dashboard/overview/stream-token`
   - Platform Dashboard: `POST /api/v1/central/dashboard/overview/stream-token`
2. Response payload (`data`):
   ```json
   {
     "streamToken": "<opaque-single-use-token>",
     "expiresInSeconds": 30,
     "expiresAt": "2026-11-28 19:15:30",
     "scope": "TENANT_DASHBOARD",
     "streamUrl": "/api/v1/dashboard/overview/stream?streamToken=<opaque-single-use-token>"
   }
   ```
3. Open `new EventSource(apiBaseUrl + data.streamUrl)` (no custom headers needed).
4. On disconnect/error, mint a fresh `streamToken` before opening a new `EventSource` (since each token is single-use and expires after 30 seconds).

### Stream Behavior Expectations
- **Keepalive:** Expect `:heartbeat` SSE comments every 20 seconds (automatically ignored by browser `EventSource` event listeners).
- **Reconnect hint:** Initial snapshots send `retry: 3000`.
- **Replay:** Public `EventSource` reconnects automatically send `Last-Event-ID`, replaying missed announcements/updates within the 100-event buffer.
- **Rate limiting:** Handle HTTP `429 Too Many Requests` with backoff if a tenant hits its concurrent SSE cap.

---

## Deployment & Environment Notes

- Update `CORS_ALLOWED_HEADERS` in the target environment to include:
  ```dotenv
  CORS_ALLOWED_HEADERS=Origin,Content-Type,Accept,Authorization,X-Requested-With,X-Tenant-Code,X-Tenant-Id,X-Widget-Key,Last-Event-ID
  ```
- Ensure `CORS_ALLOWED_ORIGIN_PATTERNS` includes the live frontend origin(s).
- Optional tunable SSE environment variables (defaults already configured):
  - `SSE_HEARTBEAT_ENABLED` (`true`)
  - `SSE_HEARTBEAT_INTERVAL_MS` (`20000`)
  - `SSE_STREAM_TOKEN_TTL_SECONDS` (`30`)
  - `SSE_MAX_SUBSCRIBERS_PER_TENANT` (`1000`)
  - `SSE_MAX_PLATFORM_SUBSCRIBERS` (`200`)
  - `SSE_MAX_TOTAL_SUBSCRIBERS` (`6000`)
  - `SSE_REPLAY_BUFFER_SIZE` (`100`)
- No database schema migration is required.

---

## Remaining Work
- **#8 (Multi-instance scaling):** Bridge SSE fan-out via Valkey Pub/Sub before running 2+ backend instances behind a load balancer.
- **Reverse proxy (Caddy):** Exclude the 4 SSE stream routes from `zstd`/`gzip` compression and ensure immediate chunk flushing (`flush_interval -1`).
