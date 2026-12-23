#!/usr/bin/env python3
"""Non-destructive end-to-end smoke test suite for the live NextTurn backend.

Uses only the Python standard library so it runs cleanly on Linux, macOS, and Windows
without installing third-party dependencies.

Examples:
    # Public & unauthenticated checks only
    python3 scripts/smoke_test.py --skip-auth

    # Full smoke test including Keycloak login, RBAC, and SSE stream checks
    python3 scripts/smoke_test.py \\
        --env-file /path/to/backend/.env \\
        --tenant shop-b \\
        --superadmin-user superadmin --superadmin-pass "$SUPERADMIN_PASS" \\
        --admin-user admin-shop-b --admin-pass "$ADMIN_PASS" \\
        --counter-user counter-shop-b --counter-pass "$COUNTER_PASS" \\
        --json-out /tmp/smoke-results.json \\
        --md-out /tmp/smoke-results.md
"""

from __future__ import annotations

import argparse
import datetime as dt
import http.client
import json
import os
import ssl
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any


@dataclass
class CheckResult:
    group: str
    name: str
    method: str
    target: str
    expected: str
    actual_status: int | None
    latency_ms: float
    outcome: str  # PASS | FAIL | SKIP
    detail: str = ""


def load_env_file(path: Path) -> None:
    """Load simple KEY=VALUE lines from an env file without overriding process env."""
    if not path.is_file():
        return
    for raw_line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip().strip('"').strip("'")
        if key and key not in os.environ:
            os.environ[key] = value


def extract_cookie(set_cookie_headers: list[str], cookie_name: str) -> str | None:
    prefix = f"{cookie_name}="
    for header in set_cookie_headers:
        part = header.split(";", 1)[0].strip()
        if part.startswith(prefix):
            return part
    return None


def http_request(
    method: str,
    url: str,
    *,
    headers: dict[str, str] | None = None,
    body: bytes | None = None,
    timeout: float = 10.0,
) -> tuple[int, dict[str, str], list[str], bytes, float]:
    req = urllib.request.Request(url, data=body, method=method.upper())
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            elapsed = (time.perf_counter() - started) * 1000.0
            hdrs = {k.lower(): v for k, v in resp.headers.items()}
            set_cookies = resp.headers.get_all("Set-Cookie") or []
            return resp.status, hdrs, set_cookies, raw, elapsed
    except urllib.error.HTTPError as err:
        raw = err.read()
        elapsed = (time.perf_counter() - started) * 1000.0
        hdrs = {k.lower(): v for k, v in err.headers.items()}
        set_cookies = err.headers.get_all("Set-Cookie") or []
        return err.code, hdrs, set_cookies, raw, elapsed


def parse_json(raw: bytes) -> dict[str, Any] | list[Any] | None:
    if not raw:
        return None
    try:
        return json.loads(raw.decode("utf-8", errors="replace"))
    except json.JSONDecodeError:
        return None


def read_sse_initial(
    url: str,
    *,
    headers: dict[str, str] | None = None,
    timeout: float = 5.0,
) -> tuple[int, str, str, float]:
    """Open an SSE stream and read until the first complete event block or timeout."""
    parsed = urllib.parse.urlparse(url)
    is_https = parsed.scheme == "https"
    port = parsed.port or (443 if is_https else 80)
    path = parsed.path or "/"
    if parsed.query:
        path = f"{path}?{parsed.query}"

    conn_cls = http.client.HTTPSConnection if is_https else http.client.HTTPConnection
    kwargs: dict[str, Any] = {"timeout": timeout}
    if is_https:
        kwargs["context"] = ssl.create_default_context()

    req_headers = {"Accept": "text/event-stream", "Cache-Control": "no-cache"}
    if headers:
        req_headers.update(headers)

    started = time.perf_counter()
    conn = conn_cls(parsed.hostname or "localhost", port, **kwargs)
    try:
        conn.request("GET", path, headers=req_headers)
        resp = conn.getresponse()
        status = resp.status
        content_type = resp.getheader("Content-Type", "")
        if status != 200:
            body = resp.read(512).decode("utf-8", errors="replace")
            elapsed = (time.perf_counter() - started) * 1000.0
            return status, content_type, body, elapsed

        lines: list[str] = []
        deadline = time.monotonic() + timeout
        saw_data = False
        while time.monotonic() < deadline:
            raw_line = resp.fp.readline(4096)
            if not raw_line:
                break
            line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
            lines.append(line)
            if line.startswith("data:"):
                saw_data = True
            if saw_data and line == "":
                break
        elapsed = (time.perf_counter() - started) * 1000.0
        return status, content_type, "\n".join(lines), elapsed
    finally:
        conn.close()


class SmokeRunner:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.base_url = args.base_url.rstrip("/")
        self.keycloak_url = args.keycloak_url.rstrip("/")
        self.results: list[CheckResult] = []

    def add(
        self,
        group: str,
        name: str,
        method: str,
        target: str,
        expected: str,
        actual_status: int | None,
        latency_ms: float,
        passed: bool,
        detail: str = "",
    ) -> CheckResult:
        res = CheckResult(
            group=group,
            name=name,
            method=method,
            target=target,
            expected=expected,
            actual_status=actual_status,
            latency_ms=round(latency_ms, 1),
            outcome="PASS" if passed else "FAIL",
            detail=detail,
        )
        self.results.append(res)
        self._print_result(res)
        return res

    def skip(self, group: str, name: str, method: str, target: str, reason: str) -> None:
        res = CheckResult(
            group=group,
            name=name,
            method=method,
            target=target,
            expected="skipped",
            actual_status=None,
            latency_ms=0.0,
            outcome="SKIP",
            detail=reason,
        )
        self.results.append(res)
        self._print_result(res)

    @staticmethod
    def _print_result(res: CheckResult) -> None:
        icon = {"PASS": "[PASS]", "FAIL": "[FAIL]", "SKIP": "[SKIP]"}[res.outcome]
        status_str = str(res.actual_status) if res.actual_status is not None else "-"
        latency_str = f"{res.latency_ms:.1f}ms" if res.outcome != "SKIP" else "-"
        suffix = f" | {res.detail}" if res.detail else ""
        print(f"{icon} [{res.group}] {res.name} ({res.method} {res.target}) -> {status_str} ({latency_str}){suffix}")

    def check_json(
        self,
        group: str,
        name: str,
        method: str,
        path: str,
        *,
        expected_statuses: tuple[int, ...] = (200,),
        headers: dict[str, str] | None = None,
        json_body: dict[str, Any] | None = None,
        validator: Any = None,
        display_target: str | None = None,
    ) -> tuple[int, dict[str, str], list[str], Any]:
        target_label = display_target or path
        url = f"{self.base_url}{path}"
        req_headers = dict(headers or {})
        body_bytes = None
        if json_body is not None:
            body_bytes = json.dumps(json_body).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json")
        try:
            status, resp_hdrs, set_cookies, raw, elapsed = http_request(
                method, url, headers=req_headers, body=body_bytes, timeout=self.args.timeout
            )
        except Exception as exc:  # noqa: BLE001
            self.add(group, name, method, target_label, str(expected_statuses), None, 0.0, False, f"error: {exc}")
            return 0, {}, [], None

        payload = parse_json(raw)
        ok = status in expected_statuses
        detail = ""
        if ok and validator is not None:
            ok, detail = validator(payload, resp_hdrs, set_cookies)
        elif not ok:
            if isinstance(payload, dict):
                detail = f"errorCode={payload.get('errorCode')} message={payload.get('message')}"
            else:
                detail = raw[:160].decode("utf-8", errors="replace").replace("\n", " ")
        self.add(group, name, method, target_label, str(list(expected_statuses)), status, elapsed, ok, detail)
        return status, resp_hdrs, set_cookies, payload

    def check_sse(
        self,
        group: str,
        name: str,
        path: str,
        *,
        expected_event: str,
        headers: dict[str, str] | None = None,
        require_retry: bool = False,
        display_target: str | None = None,
    ) -> None:
        target_label = display_target or path
        url = f"{self.base_url}{path}"
        try:
            status, content_type, chunk, elapsed = read_sse_initial(
                url, headers=headers, timeout=self.args.sse_timeout
            )
        except Exception as exc:  # noqa: BLE001
            self.add(group, name, "GET", target_label, "200 text/event-stream", None, 0.0, False, f"error: {exc}")
            return

        checks = [
            status == 200,
            "text/event-stream" in content_type.lower(),
            f"event:{expected_event}" in chunk or f"event: {expected_event}" in chunk,
            "id:" in chunk,
            "data:" in chunk,
        ]
        if require_retry:
            checks.append("retry:" in chunk)
        ok = all(checks)
        summary = f"ct={content_type or 'none'}"
        if ok:
            first_event = next((ln for ln in chunk.splitlines() if ln.startswith("event:")), "")
            has_retry = "retry:" in chunk
            summary = f"{summary}, {first_event}, retry={has_retry}"
        else:
            summary = f"{summary}, sample={chunk[:180].replace(chr(10), ' | ')}"
        self.add(group, name, "GET", target_label, f"200 SSE {expected_event}", status, elapsed, ok, summary)

    def get_token(self, label: str, username: str, password: str) -> str | None:
        endpoint = f"{self.keycloak_url}/realms/{self.args.realm}/protocol/openid-connect/token"
        form = {
            "grant_type": "password",
            "client_id": self.args.client_id,
            "username": username,
            "password": password,
            "scope": "openid",
        }
        if self.args.client_secret:
            form["client_secret"] = self.args.client_secret
        body = urllib.parse.urlencode(form).encode("utf-8")
        req_headers = {"Content-Type": "application/x-www-form-urlencoded"}
        if self.args.keycloak_host_header:
            req_headers["Host"] = self.args.keycloak_host_header
        try:
            status, _, _, raw, elapsed = http_request(
                "POST",
                endpoint,
                headers=req_headers,
                body=body,
                timeout=self.args.timeout,
            )
        except Exception as exc:  # noqa: BLE001
            self.add("Auth", f"Keycloak token ({label})", "POST", "/protocol/openid-connect/token", "200", None, 0.0, False, f"error: {exc}")
            return None

        payload = parse_json(raw)
        token = payload.get("access_token") if isinstance(payload, dict) else None
        ok = status == 200 and bool(token)
        detail = f"user={username}, expires_in={payload.get('expires_in')}s" if ok and isinstance(payload, dict) else (
            f"error={payload.get('error')} desc={payload.get('error_description')}" if isinstance(payload, dict) else ""
        )
        self.add("Auth", f"Keycloak token ({label})", "POST", "/protocol/openid-connect/token", "200", status, elapsed, ok, detail)
        return token if ok else None

    def run_telemetry(self) -> None:
        g = "System"
        self.check_json(
            g,
            "Backend health check",
            "GET",
            "/api/v1/health",
            validator=lambda p, _h, _c: (
                isinstance(p, dict) and p.get("success") is True and (p.get("data") or {}).get("status") == "UP",
                f"status={(p.get('data') or {}).get('status')}, version={(p.get('data') or {}).get('version')}"
                if isinstance(p, dict)
                else "invalid json",
            ),
        )
        self.check_json(
            g,
            "OpenAPI spec",
            "GET",
            "/v3/api-docs",
            validator=lambda p, _h, _c: (
                isinstance(p, dict) and len(p.get("paths") or {}) > 0,
                f"paths={len(p.get('paths') or {})}" if isinstance(p, dict) else "invalid json",
            ),
        )
        url = f"{self.base_url}/swagger-ui/index.html"
        try:
            status, _, _, _, elapsed = http_request("GET", url, timeout=self.args.timeout)
            self.add(g, "Swagger UI reachable", "GET", "/swagger-ui/index.html", "[200]", status, elapsed, status == 200)
        except Exception as exc:  # noqa: BLE001
            self.add(g, "Swagger UI reachable", "GET", "/swagger-ui/index.html", "[200]", None, 0.0, False, f"error: {exc}")

        self.check_json(
            g,
            "Unknown public route returns 404 SYS_003",
            "GET",
            "/api/v1/public/nonexistent-smoke-check",
            expected_statuses=(404,),
            validator=lambda p, _h, _c: (
                isinstance(p, dict) and p.get("errorCode") == "SYS_003",
                f"errorCode={p.get('errorCode')}" if isinstance(p, dict) else "",
            ),
        )

        oidc_url = f"{self.keycloak_url}/realms/{self.args.realm}/.well-known/openid-configuration"
        oidc_headers = {"Host": self.args.keycloak_host_header} if self.args.keycloak_host_header else None
        try:
            status, _, _, raw, elapsed = http_request("GET", oidc_url, headers=oidc_headers, timeout=self.args.timeout)
            payload = parse_json(raw)
            ok = status == 200 and isinstance(payload, dict) and bool(payload.get("token_endpoint"))
            detail = f"issuer={payload.get('issuer')}" if isinstance(payload, dict) else ""
            self.add(g, "Keycloak OIDC discovery", "GET", f"/realms/{self.args.realm}/.well-known/openid-configuration", "[200]", status, elapsed, ok, detail)
        except Exception as exc:  # noqa: BLE001
            self.add(g, "Keycloak OIDC discovery", "GET", f"/realms/{self.args.realm}/.well-known/openid-configuration", "[200]", None, 0.0, False, f"error: {exc}")

    def run_security_guards(self) -> None:
        g = "Security"
        th = {"X-Tenant-Code": self.args.tenant}
        for name, path, hdrs in [
            ("Central tenants requires auth", "/api/v1/central/tenants", None),
            ("Central dashboard requires auth", "/api/v1/central/dashboard/overview", None),
            ("Tenant services requires auth", "/api/v1/services?page=0&size=1", th),
            ("Tenant queue board requires auth", "/api/v1/queue/board", th),
            ("Tenant dashboard requires auth", "/api/v1/dashboard/overview", th),
        ]:
            self.check_json(g, name, "GET", path, expected_statuses=(401,), headers=hdrs)

        self.check_json(
            g,
            "Invalid bearer token rejected",
            "GET",
            "/api/v1/central/tenants",
            expected_statuses=(401,),
            headers={"Authorization": "Bearer invalid.smoke.token"},
        )

    def run_public_flows(self) -> None:
        g = "Public"
        th = {"X-Tenant-Code": self.args.tenant}
        today = dt.date.today().isoformat()

        self.check_json(g, "Superadmin login URL", "GET", "/api/v1/auth/superadmin/login-url")
        self.check_json(
            g,
            f"Resolve tenant ({self.args.tenant})",
            "GET",
            f"/api/v1/auth/tenant/{urllib.parse.quote(self.args.tenant)}",
        )

        service_id: str | None = None
        _, _, _, services_payload = self.check_json(
            g,
            "List public services",
            "GET",
            "/api/v1/public/services?page=0&size=20",
            headers=th,
            validator=lambda p, _h, _c: (
                isinstance(p, dict) and p.get("success") is True,
                f"count={_extract_item_count(p)}",
            ),
        )
        service_id = _extract_first_service_id(services_payload)

        self.check_json(g, "Public calendar settings", "GET", "/api/v1/public/calendar/settings", headers=th)

        if service_id:
            q_svc = urllib.parse.quote(str(service_id))
            self.check_json(
                g,
                "Public specialists for service",
                "GET",
                f"/api/v1/public/specialists?serviceId={q_svc}&date={today}",
                headers=th,
            )
            self.check_json(
                g,
                "Public calendar slots",
                "GET",
                f"/api/v1/public/calendar/slots?serviceId={q_svc}&workDate={today}",
                headers=th,
            )
            self.check_json(
                g,
                "Public appointment slots",
                "GET",
                f"/api/v1/public/appointments/slots?serviceId={q_svc}&appointmentDate={today}",
                headers=th,
            )
        else:
            self.skip(g, "Public specialists for service", "GET", "/api/v1/public/specialists", "no serviceId returned")
            self.skip(g, "Public calendar slots", "GET", "/api/v1/public/calendar/slots", "no serviceId returned")
            self.skip(g, "Public appointment slots", "GET", "/api/v1/public/appointments/slots", "no serviceId returned")

        self.check_json(
            g,
            "Public lobby queue display",
            "GET",
            "/api/v1/public/queue/display",
            headers=th,
            validator=lambda p, _h, _c: (
                isinstance(p, dict) and p.get("success") is True,
                "envelope ok" if isinstance(p, dict) else "invalid json",
            ),
        )

        self.check_json(
            g,
            "Unknown tenant rejected",
            "GET",
            "/api/v1/public/services?page=0&size=1",
            expected_statuses=(400, 404),
            headers={"X-Tenant-Code": "smoke-missing-tenant-999"},
        )
        self.check_json(
            g,
            "Missing ticket returns 404",
            "GET",
            "/api/v1/public/tickets/NONEXISTENT-SMOKE-TICKET",
            expected_statuses=(404,),
            headers=th,
        )

        self.check_sse(
            "SSE",
            "Public lobby queue display stream",
            f"/api/v1/public/queue/display/stream?tenantCode={urllib.parse.quote(self.args.tenant)}",
            expected_event="INITIAL_DISPLAY",
            headers=th,
            require_retry=True,
        )

    def _run_stream_token_and_session_checks(
        self,
        group: str,
        label: str,
        bearer_headers: dict[str, str],
        token_path: str,
        session_path: str,
        stream_path: str,
        extra_headers: dict[str, str] | None = None,
    ) -> None:
        base_hdrs = dict(bearer_headers)
        if extra_headers:
            base_hdrs.update(extra_headers)

        # 1. Mint token -> open SSE -> verify single-use replay rejection
        _, _, _, token_payload = self.check_json(
            group,
            f"{label} mint SSE streamToken",
            "POST",
            token_path,
            headers=base_hdrs,
            validator=lambda p, _h, _c: (
                isinstance(p, dict) and bool((p.get("data") or {}).get("streamToken")),
                f"expiresInSeconds={(p.get('data') or {}).get('expiresInSeconds')}" if isinstance(p, dict) else "",
            ),
        )
        token = ((token_payload or {}).get("data") or {}).get("streamToken") if isinstance(token_payload, dict) else None
        if token:
            q_tok = urllib.parse.quote(token)
            sep = "&" if "?" in stream_path else "?"
            sse_path = f"{stream_path}{sep}streamToken={q_tok}"
            redacted_sse_path = f"{stream_path}{sep}streamToken=<redacted>"
            sse_hdrs = dict(extra_headers or {})
            if self.args.origin:
                sse_hdrs["Origin"] = self.args.origin
                sse_hdrs["Sec-Fetch-Site"] = "cross-site"
            self.check_sse(
                "SSE",
                f"{label} dashboard stream (streamToken)",
                sse_path,
                expected_event="INITIAL_SNAPSHOT",
                headers=sse_hdrs,
                require_retry=True,
                display_target=redacted_sse_path,
            )
            self.check_json(
                "SSE",
                f"{label} streamToken replay rejected",
                "GET",
                sse_path,
                expected_statuses=(401,),
                headers=sse_hdrs,
                display_target=redacted_sse_path,
            )
        else:
            self.skip("SSE", f"{label} dashboard stream (streamToken)", "GET", stream_path, "no streamToken minted")
            self.skip("SSE", f"{label} streamToken replay rejected", "GET", stream_path, "no streamToken minted")

        # 2. Verify JSON-body streamToken bootstrap on stream-session (commit 5a9c615)
        _, _, _, token_payload_2 = self.check_json(
            group,
            f"{label} mint streamToken for session",
            "POST",
            token_path,
            headers=base_hdrs,
            validator=lambda p, _h, _c: (
                isinstance(p, dict) and bool((p.get("data") or {}).get("streamToken")),
                "minted" if isinstance(p, dict) and (p.get("data") or {}).get("streamToken") else "missing",
            ),
        )
        token2 = ((token_payload_2 or {}).get("data") or {}).get("streamToken") if isinstance(token_payload_2, dict) else None
        if token2:
            session_hdrs = dict(extra_headers or {})
            if self.args.origin:
                session_hdrs["Origin"] = self.args.origin
                session_hdrs["Sec-Fetch-Site"] = "cross-site"
            _, _, set_cookies, _ = self.check_json(
                "SSE",
                f"{label} stream-session JSON bootstrap",
                "POST",
                session_path,
                expected_statuses=(204,),
                headers=session_hdrs,
                json_body={"streamToken": token2},
                validator=lambda _p, _h, sc: (
                    extract_cookie(sc, "nt_stream_session") is not None,
                    "nt_stream_session cookie set" if extract_cookie(sc, "nt_stream_session") else "cookie missing",
                ),
            )
            cookie = extract_cookie(set_cookies, "nt_stream_session")
            if cookie:
                del_hdrs = dict(session_hdrs)
                del_hdrs["Cookie"] = cookie
                self.check_json(
                    "SSE",
                    f"{label} stream-session cleanup",
                    "DELETE",
                    session_path,
                    expected_statuses=(204,),
                    headers=del_hdrs,
                )
        else:
            self.skip("SSE", f"{label} stream-session JSON bootstrap", "POST", session_path, "no streamToken minted")

        # 3. Disallowed Origin rejected on stream-session
        evil_hdrs = dict(extra_headers or {})
        evil_hdrs["Origin"] = "https://disallowed-origin.example"
        evil_hdrs["Sec-Fetch-Site"] = "cross-site"
        self.check_json(
            "Security",
            f"{label} stream-session rejects disallowed Origin",
            "POST",
            session_path,
            expected_statuses=(403,),
            headers=evil_hdrs,
            json_body={"streamToken": "unused"},
        )

    def run_auth_flows(self) -> None:
        if self.args.skip_auth:
            self.skip("Auth", "Authenticated role & RBAC checks", "-", "-", "--skip-auth specified")
            return

        # Superadmin
        if self.args.superadmin_user and self.args.superadmin_pass:
            token = self.get_token("superadmin", self.args.superadmin_user, self.args.superadmin_pass)
            if token:
                bh = {"Authorization": f"Bearer {token}"}
                self.check_json("Superadmin", "List central tenants", "GET", "/api/v1/central/tenants", headers=bh)
                self.check_json("Superadmin", "Central dashboard overview", "GET", "/api/v1/central/dashboard/overview", headers=bh)
                self._run_stream_token_and_session_checks(
                    "Superadmin",
                    "Central",
                    bh,
                    "/api/v1/central/dashboard/overview/stream-token",
                    "/api/v1/central/dashboard/overview/stream-session",
                    "/api/v1/central/dashboard/overview/stream",
                )
        else:
            self.skip("Superadmin", "Superadmin smoke checks", "-", "-", "credentials not provided")

        # Tenant Admin
        if self.args.admin_user and self.args.admin_pass:
            token = self.get_token(f"admin:{self.args.tenant}", self.args.admin_user, self.args.admin_pass)
            if token:
                th = {"X-Tenant-Code": self.args.tenant}
                bh = {"Authorization": f"Bearer {token}", **th}
                self.check_json("Admin", "List tenant services", "GET", "/api/v1/services?page=0&size=20", headers=bh)
                self.check_json("Admin", "List tenant staff", "GET", "/api/v1/staff?page=0&size=20", headers=bh)
                self.check_json("Admin", "Calendar settings", "GET", "/api/v1/calendar/settings", headers=bh)
                self.check_json("Admin", "Calendar shifts", "GET", "/api/v1/calendar/shifts", headers=bh)
                self.check_json("Admin", "Tenant dashboard overview", "GET", "/api/v1/dashboard/overview", headers=bh)
                self.check_json("Admin", "Feedback summary", "GET", "/api/v1/feedbacks/summary", headers=bh)
                self.check_json("Admin", "Notification templates", "GET", "/api/v1/notifications/templates", headers=bh)
                self.check_json("Admin", "Reception points", "GET", "/api/v1/check-in/reception-points", headers=bh)
                self.check_json("RBAC", "Tenant admin blocked from central tenants", "GET", "/api/v1/central/tenants", expected_statuses=(403,), headers={"Authorization": f"Bearer {token}"})
                self._run_stream_token_and_session_checks(
                    "Admin",
                    "Tenant",
                    {"Authorization": f"Bearer {token}"},
                    "/api/v1/dashboard/overview/stream-token",
                    "/api/v1/dashboard/overview/stream-session",
                    "/api/v1/dashboard/overview/stream",
                    extra_headers=th,
                )
        else:
            self.skip("Admin", "Tenant admin smoke checks", "-", "-", "credentials not provided")

        # Counter Staff
        if self.args.counter_user and self.args.counter_pass:
            token = self.get_token(f"counter:{self.args.tenant}", self.args.counter_user, self.args.counter_pass)
            if token:
                bh = {"Authorization": f"Bearer {token}", "X-Tenant-Code": self.args.tenant}
                self.check_json("Counter", "Queue board", "GET", "/api/v1/queue/board", headers=bh)
                self.check_json("Counter", "List queue tickets", "GET", "/api/v1/tickets", headers=bh)
                self.check_json("Counter", "List appointments", "GET", "/api/v1/appointments", headers=bh)
                self.check_json("RBAC", "Counter staff blocked from central tenants", "GET", "/api/v1/central/tenants", expected_statuses=(403,), headers={"Authorization": f"Bearer {token}"})
        else:
            self.skip("Counter", "Counter staff smoke checks", "-", "-", "credentials not provided")

    def summary(self) -> dict[str, Any]:
        passed = sum(1 for r in self.results if r.outcome == "PASS")
        failed = sum(1 for r in self.results if r.outcome == "FAIL")
        skipped = sum(1 for r in self.results if r.outcome == "SKIP")
        return {
            "timestamp": dt.datetime.now(dt.timezone.utc).isoformat(),
            "baseUrl": self.base_url,
            "keycloakUrl": self.keycloak_url,
            "realm": self.args.realm,
            "tenant": self.args.tenant,
            "counts": {
                "total": len(self.results),
                "passed": passed,
                "failed": failed,
                "skipped": skipped,
            },
            "results": [asdict(r) for r in self.results],
        }

    def render_markdown(self, data: dict[str, Any]) -> str:
        c = data["counts"]
        lines = [
            f"- **Timestamp (UTC)**: `{data['timestamp']}`",
            f"- **Backend URL**: `{data['baseUrl']}`",
            f"- **Keycloak URL**: `{data['keycloakUrl']}` (realm `{data['realm']}`)",
            f"- **Tenant**: `{data['tenant']}`",
            f"- **Summary**: **{c['passed']} PASS / {c['failed']} FAIL / {c['skipped']} SKIP** (total {c['total']})",
            "",
            "| Result | Group | Check | Method & Target | Status | Latency | Detail |",
            "|---|---|---|---|---:|---:|---|",
        ]
        for r in data["results"]:
            status = str(r["actual_status"]) if r["actual_status"] is not None else "—"
            latency = f"{r['latency_ms']:.1f} ms" if r["outcome"] != "SKIP" else "—"
            detail = (r["detail"] or "").replace("|", "\\|")
            lines.append(
                f"| {r['outcome']} | {r['group']} | {r['name']} | `{r['method']} {r['target']}` | {status} | {latency} | {detail} |"
            )
        return "\n".join(lines) + "\n"


def _extract_item_count(payload: Any) -> int:
    if not isinstance(payload, dict):
        return 0
    data = payload.get("data")
    if isinstance(data, list):
        return len(data)
    if isinstance(data, dict):
        for key in ("content", "items", "results"):
            if isinstance(data.get(key), list):
                return len(data[key])
    return 0


def _extract_first_service_id(payload: Any) -> str | None:
    if not isinstance(payload, dict):
        return None
    data = payload.get("data")
    items: list[Any] = []
    if isinstance(data, list):
        items = data
    elif isinstance(data, dict):
        for key in ("content", "items", "results"):
            if isinstance(data.get(key), list):
                items = data[key]
                break
    for item in items:
        if isinstance(item, dict) and item.get("id") is not None:
            return str(item["id"])
    return None


def parse_args() -> argparse.Namespace:
    pre = argparse.ArgumentParser(add_help=False)
    pre.add_argument("--env-file", default=None, help="Optional .env file to load defaults from")
    pre_args, _ = pre.parse_known_args()
    if pre_args.env_file:
        load_env_file(Path(pre_args.env_file))

    parser = argparse.ArgumentParser(description="NextTurn live backend smoke test suite")
    parser.add_argument("--env-file", default=pre_args.env_file, help="Optional .env file to load defaults from")
    parser.add_argument("--base-url", default=os.getenv("SMOKE_BASE_URL", "http://localhost:8080"))
    parser.add_argument("--keycloak-url", default=os.getenv("KEYCLOAK_AUTH_SERVER_URL", "http://localhost:8180"))
    parser.add_argument("--keycloak-host-header", default=os.getenv("SMOKE_KEYCLOAK_HOST_HEADER", ""), help="Optional Host header when connecting to Keycloak over localhost while matching KEYCLOAK_ISSUER_URI")
    parser.add_argument("--realm", default=os.getenv("KEYCLOAK_REALM", "nextturn"))
    parser.add_argument("--client-id", default=os.getenv("KEYCLOAK_CLIENT_ID", "nextturn-backend"))
    parser.add_argument("--client-secret", default=os.getenv("KEYCLOAK_CLIENT_SECRET", ""))
    parser.add_argument("--tenant", default=os.getenv("SMOKE_TENANT", "shop-b"))
    parser.add_argument("--superadmin-user", default=os.getenv("SMOKE_SUPERADMIN_USER", "superadmin"))
    parser.add_argument("--superadmin-pass", default=os.getenv("SMOKE_SUPERADMIN_PASS", ""))
    parser.add_argument("--admin-user", default=os.getenv("SMOKE_ADMIN_USER", ""))
    parser.add_argument("--admin-pass", default=os.getenv("SMOKE_ADMIN_PASS", ""))
    parser.add_argument("--counter-user", default=os.getenv("SMOKE_COUNTER_USER", ""))
    parser.add_argument("--counter-pass", default=os.getenv("SMOKE_COUNTER_PASS", ""))
    parser.add_argument("--origin", default=os.getenv("SMOKE_ORIGIN", "http://localhost:3000"), help="Allowlisted Origin header for Dashboard SSE streamToken/stream-session checks")
    parser.add_argument("--skip-auth", action="store_true", help="Skip Keycloak login and authenticated checks")
    parser.add_argument("--timeout", type=float, default=10.0, help="HTTP request timeout in seconds")
    parser.add_argument("--sse-timeout", type=float, default=5.0, help="SSE initial event timeout in seconds")
    parser.add_argument("--json-out", default=None, help="Write JSON summary report to this path")
    parser.add_argument("--md-out", default=None, help="Write Markdown summary report to this path")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    if not args.admin_user and args.tenant:
        args.admin_user = f"admin-{args.tenant}"
    if not args.counter_user and args.tenant:
        args.counter_user = f"counter-{args.tenant}"

    runner = SmokeRunner(args)
    runner.run_telemetry()
    runner.run_security_guards()
    runner.run_public_flows()
    runner.run_auth_flows()

    summary = runner.summary()
    c = summary["counts"]
    print(f"\nSmoke test summary: {c['passed']} PASS / {c['failed']} FAIL / {c['skipped']} SKIP (total {c['total']})")

    if args.json_out:
        Path(args.json_out).write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    if args.md_out:
        Path(args.md_out).write_text(runner.render_markdown(summary), encoding="utf-8")

    return 1 if c["failed"] > 0 else 0


if __name__ == "__main__":
    sys.exit(main())
