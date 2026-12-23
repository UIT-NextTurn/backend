# NextTurn Backend Smoke Test Report (Issue #41)

Non-destructive end-to-end smoke test executed against the live `nextturn-backend` stack using [`scripts/smoke_test.py`](../scripts/smoke_test.py).

## Run Context

- **Commit Under Test**: `5a9c615` (`5a9c6158c6214cbdf2a423ce0293581a14ac59ba`, `ghcr.io/uit-nextturn/backend:latest`)
- **Timestamp (UTC)**: `2026-12-23T08:06:22.867681+00:00`
- **Backend URL**: `http://localhost:8080`
- **Keycloak URL**: `http://localhost:8180` (realm `nextturn`, `Host: nextturn-dev:8180` to match configured `KEYCLOAK_ISSUER_URI`)
- **Target Tenant**: `shop-b`
- **Result**: **53 PASS / 1 FAIL / 0 SKIP** (total 54)

## How to Run

```bash
# Public & unauthenticated checks only
python3 scripts/smoke_test.py --skip-auth

# Full smoke test including Keycloak login, RBAC, and Dashboard SSE bootstrap checks
python3 scripts/smoke_test.py \
  --env-file /path/to/backend/.env \
  --keycloak-url http://localhost:8180 \
  --keycloak-host-header nextturn-dev:8180 \
  --tenant shop-b \
  --superadmin-user superadmin --superadmin-pass "$SUPERADMIN_PASS" \
  --admin-user admin-shop-b --admin-pass "$ADMIN_PASS" \
  --counter-user counter-shop-b --counter-pass "$COUNTER_PASS" \
  --json-out /tmp/smoke-results.json \
  --md-out /tmp/smoke-results.md
```

## Findings & Pre-Load-Test Notes

1. **[FAIL — Backend Edge Case] Unknown tenant returns `500 SYS_001` instead of `400`/`404`**
   - `GET /api/v1/public/services?page=0&size=1` with `X-Tenant-Code: smoke-missing-tenant-999` returned HTTP `500` (`SYS_001`: `Internal server error: Could not open JPA EntityManager for transaction`).
   - Same `500 SYS_001` observed on `GET /api/v1/auth/tenant/smoke-missing-tenant-999`.
   - **Root cause & fix in this PR**: `TenantRoutingDataSource.applySchema()` threw `IllegalStateException` on MySQL `1049` (`Unknown database`) without closing the borrowed connection. Fixed by closing the connection cleanly on failure, throwing `TenantException(TenantErrorCode.TENANT_NOT_FOUND)` for missing `tenant_*` schemas, and unwrapping `BaseException` causes in `GlobalExceptionHandler` for `TransactionException` and `DataAccessException` so callers receive HTTP `404 TENANT_001`. Live container re-run pending deploy.
2. **[Verified — Commit `5a9c615`] Dashboard SSE token & JSON `stream-session` bootstrap**
   - Both central (`/api/v1/central/dashboard/overview/...`) and tenant (`/api/v1/dashboard/overview/...`) flows passed:
     - Single-use `streamToken` mint (`200`) → SSE handshake (`200 text/event-stream`, `INITIAL_SNAPSHOT`, `retry:`) → replay rejected (`401`).
     - JSON-body `streamToken` bootstrap on `POST .../stream-session` with allowlisted cross-site `Origin: http://localhost:3000` + `Sec-Fetch-Site: cross-site` (`204`, `nt_stream_session` cookie set) → `DELETE` cleanup (`204`).
     - Disallowed `Origin: https://disallowed-origin.example` rejected (`403 SYS_009`).
3. **[Operational Note for #48/#49 Load Testing] Hibernate SQL stdout logging is active**
   - Recent `nextturn-backend` container logs print formatted Hibernate SQL queries. Disabling SQL stdout logging before stress/load testing will avoid skewed I/O latency measurements.
4. **[Operational Note for Local Clients] JWT issuer host**
   - Running container validates `KEYCLOAK_ISSUER_URI=http://nextturn-dev:8180/realms/nextturn`. Local test runners connecting to `localhost:8180` must pass `Host: nextturn-dev:8180` (supported via `--keycloak-host-header`).

## Detailed Results

| Result | Group | Check | Method & Target | Status | Latency | Detail |
|---|---|---|---|---:|---:|---|
| PASS | System | Backend health check | `GET /api/v1/health` | 200 | 8.2 ms | status=UP, version=1.0.0-SNAPSHOT |
| PASS | System | OpenAPI spec | `GET /v3/api-docs` | 200 | 25.1 ms | paths=101 |
| PASS | System | Swagger UI reachable | `GET /swagger-ui/index.html` | 200 | 5.6 ms |  |
| PASS | System | Unknown public route returns 404 SYS_003 | `GET /api/v1/public/nonexistent-smoke-check` | 404 | 4.5 ms | errorCode=SYS_003 |
| PASS | System | Keycloak OIDC discovery | `GET /realms/nextturn/.well-known/openid-configuration` | 200 | 3.3 ms | issuer=http://nextturn-dev:8180/realms/nextturn |
| PASS | Security | Central tenants requires auth | `GET /api/v1/central/tenants` | 401 | 3.1 ms |  |
| PASS | Security | Central dashboard requires auth | `GET /api/v1/central/dashboard/overview` | 401 | 2.0 ms |  |
| PASS | Security | Tenant services requires auth | `GET /api/v1/services?page=0&size=1` | 401 | 2.3 ms |  |
| PASS | Security | Tenant queue board requires auth | `GET /api/v1/queue/board` | 401 | 2.1 ms |  |
| PASS | Security | Tenant dashboard requires auth | `GET /api/v1/dashboard/overview` | 401 | 3.6 ms |  |
| PASS | Security | Invalid bearer token rejected | `GET /api/v1/central/tenants` | 401 | 2.3 ms |  |
| PASS | Public | Superadmin login URL | `GET /api/v1/auth/superadmin/login-url` | 200 | 3.2 ms |  |
| PASS | Public | Resolve tenant (shop-b) | `GET /api/v1/auth/tenant/shop-b` | 200 | 7.0 ms |  |
| PASS | Public | List public services | `GET /api/v1/public/services?page=0&size=20` | 200 | 7.7 ms | count=2 |
| PASS | Public | Public calendar settings | `GET /api/v1/public/calendar/settings` | 200 | 3.7 ms |  |
| PASS | Public | Public specialists for service | `GET /api/v1/public/specialists?serviceId=018f0000-0000-7000-8000-000000000101&date=2026-12-23` | 200 | 4.8 ms |  |
| PASS | Public | Public calendar slots | `GET /api/v1/public/calendar/slots?serviceId=018f0000-0000-7000-8000-000000000101&workDate=2026-12-23` | 200 | 6.1 ms |  |
| PASS | Public | Public appointment slots | `GET /api/v1/public/appointments/slots?serviceId=018f0000-0000-7000-8000-000000000101&appointmentDate=2026-12-23` | 200 | 10.5 ms |  |
| PASS | Public | Public lobby queue display | `GET /api/v1/public/queue/display` | 200 | 11.6 ms | envelope ok |
| FAIL | Public | Unknown tenant rejected | `GET /api/v1/public/services?page=0&size=1` | 500 | 9.8 ms | errorCode=SYS_001 message=Internal server error: Could not open JPA EntityManager for transaction |
| PASS | Public | Missing ticket returns 404 | `GET /api/v1/public/tickets/NONEXISTENT-SMOKE-TICKET` | 404 | 10.6 ms |  |
| PASS | SSE | Public lobby queue display stream | `GET /api/v1/public/queue/display/stream?tenantCode=shop-b` | 200 | 5.2 ms | ct=text/event-stream, event:INITIAL_DISPLAY, retry=True |
| PASS | Auth | Keycloak token (superadmin) | `POST /protocol/openid-connect/token` | 200 | 63.2 ms | user=superadmin, expires_in=300s |
| PASS | Superadmin | List central tenants | `GET /api/v1/central/tenants` | 200 | 35.6 ms |  |
| PASS | Superadmin | Central dashboard overview | `GET /api/v1/central/dashboard/overview` | 200 | 9.0 ms |  |
| PASS | Superadmin | Central mint SSE streamToken | `POST /api/v1/central/dashboard/overview/stream-token` | 200 | 8.4 ms | expiresInSeconds=30 |
| PASS | SSE | Central dashboard stream (streamToken) | `GET /api/v1/central/dashboard/overview/stream?streamToken=<redacted>` | 200 | 26.8 ms | ct=text/event-stream, event:INITIAL_SNAPSHOT, retry=True |
| PASS | SSE | Central streamToken replay rejected | `GET /api/v1/central/dashboard/overview/stream?streamToken=<redacted>` | 401 | 4.4 ms |  |
| PASS | Superadmin | Central mint streamToken for session | `POST /api/v1/central/dashboard/overview/stream-token` | 200 | 6.1 ms | minted |
| PASS | SSE | Central stream-session JSON bootstrap | `POST /api/v1/central/dashboard/overview/stream-session` | 204 | 39.5 ms | nt_stream_session cookie set |
| PASS | SSE | Central stream-session cleanup | `DELETE /api/v1/central/dashboard/overview/stream-session` | 204 | 18.3 ms |  |
| PASS | Security | Central stream-session rejects disallowed Origin | `POST /api/v1/central/dashboard/overview/stream-session` | 403 | 4.6 ms |  |
| PASS | Auth | Keycloak token (admin:shop-b) | `POST /protocol/openid-connect/token` | 200 | 69.8 ms | user=admin-shop-b, expires_in=300s |
| PASS | Admin | List tenant services | `GET /api/v1/services?page=0&size=20` | 200 | 9.9 ms |  |
| PASS | Admin | List tenant staff | `GET /api/v1/staff?page=0&size=20` | 200 | 21.9 ms |  |
| PASS | Admin | Calendar settings | `GET /api/v1/calendar/settings` | 200 | 54.8 ms |  |
| PASS | Admin | Calendar shifts | `GET /api/v1/calendar/shifts` | 200 | 13.8 ms |  |
| PASS | Admin | Tenant dashboard overview | `GET /api/v1/dashboard/overview` | 200 | 13.5 ms |  |
| PASS | Admin | Feedback summary | `GET /api/v1/feedbacks/summary` | 200 | 10.4 ms |  |
| PASS | Admin | Notification templates | `GET /api/v1/notifications/templates` | 200 | 8.1 ms |  |
| PASS | Admin | Reception points | `GET /api/v1/check-in/reception-points` | 200 | 6.7 ms |  |
| PASS | RBAC | Tenant admin blocked from central tenants | `GET /api/v1/central/tenants` | 403 | 5.2 ms |  |
| PASS | Admin | Tenant mint SSE streamToken | `POST /api/v1/dashboard/overview/stream-token` | 200 | 7.6 ms | expiresInSeconds=30 |
| PASS | SSE | Tenant dashboard stream (streamToken) | `GET /api/v1/dashboard/overview/stream?streamToken=<redacted>` | 200 | 11.3 ms | ct=text/event-stream, event:INITIAL_SNAPSHOT, retry=True |
| PASS | SSE | Tenant streamToken replay rejected | `GET /api/v1/dashboard/overview/stream?streamToken=<redacted>` | 401 | 5.5 ms |  |
| PASS | Admin | Tenant mint streamToken for session | `POST /api/v1/dashboard/overview/stream-token` | 200 | 32.1 ms | minted |
| PASS | SSE | Tenant stream-session JSON bootstrap | `POST /api/v1/dashboard/overview/stream-session` | 204 | 11.5 ms | nt_stream_session cookie set |
| PASS | SSE | Tenant stream-session cleanup | `DELETE /api/v1/dashboard/overview/stream-session` | 204 | 8.1 ms |  |
| PASS | Security | Tenant stream-session rejects disallowed Origin | `POST /api/v1/dashboard/overview/stream-session` | 403 | 2.5 ms |  |
| PASS | Auth | Keycloak token (counter:shop-b) | `POST /protocol/openid-connect/token` | 200 | 56.5 ms | user=counter-shop-b, expires_in=300s |
| PASS | Counter | Queue board | `GET /api/v1/queue/board` | 200 | 11.9 ms |  |
| PASS | Counter | List queue tickets | `GET /api/v1/tickets` | 200 | 26.4 ms |  |
| PASS | Counter | List appointments | `GET /api/v1/appointments` | 200 | 21.5 ms |  |
| PASS | RBAC | Counter staff blocked from central tenants | `GET /api/v1/central/tenants` | 403 | 4.0 ms |  |
