#!/usr/bin/env python3
"""Measure end-to-end SSE sync latency for NextTurn (Issue #49).

Opens N concurrent Lobby Display SSE subscribers, issues a walk-in queue ticket,
triggers POST /api/v1/queue/call-next as Counter Staff, and records:
  - call-next HTTP round-trip latency
  - end-to-end SSE delivery latency (request start -> matching event received)
    across first, median, and slowest subscriber
  - optional per-ticket SSE stream delivery latency
  - dropped / missed event count

Requires --confirm-writes because it creates queue tickets (and optionally
completes them via --cleanup so the queue ends clean).
"""

from __future__ import annotations

import argparse
import datetime as dt
import http.client
import json
import os
import ssl
import statistics
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any


@dataclass
class ViewerEvent:
    viewer_id: int
    received_at: float | None
    event_name: str = ""
    error: str = ""


@dataclass
class CycleMetrics:
    iteration: int
    ticket_id: str
    ticket_code: str
    viewers: int
    issue_ticket_ms: float
    call_next_http_ms: float
    lobby_first_ms: float | None
    lobby_median_ms: float | None
    lobby_last_ms: float | None
    lobby_received: int
    lobby_missed: int
    ticket_sse_ms: float | None
    cleanup_ok: bool


def load_env_file(path: Path) -> None:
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


def percentile(values: list[float], pct: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return round(ordered[0], 2)
    idx = (pct / 100.0) * (len(ordered) - 1)
    low = int(idx)
    high = min(low + 1, len(ordered) - 1)
    frac = idx - low
    return round(ordered[low] + (ordered[high] - ordered[low]) * frac, 2)


def http_json(
    method: str,
    url: str,
    *,
    headers: dict[str, str] | None = None,
    json_body: dict[str, Any] | None = None,
    timeout: float = 15.0,
) -> tuple[int, Any, float]:
    req_hdrs = dict(headers or {})
    body = None
    if json_body is not None:
        body = json.dumps(json_body).encode("utf-8")
        req_hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=body, headers=req_hdrs, method=method.upper())
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            elapsed = (time.perf_counter() - started) * 1000.0
            return resp.status, json.loads(raw.decode("utf-8")) if raw else None, elapsed
    except urllib.error.HTTPError as err:
        raw = err.read()
        elapsed = (time.perf_counter() - started) * 1000.0
        try:
            payload = json.loads(raw.decode("utf-8")) if raw else None
        except json.JSONDecodeError:
            payload = raw.decode("utf-8", errors="replace")
        return err.code, payload, elapsed


def get_keycloak_token(
    keycloak_url: str,
    realm: str,
    client_id: str,
    client_secret: str,
    host_header: str,
    username: str,
    password: str,
) -> str:
    url = f"{keycloak_url.rstrip('/')}/realms/{realm}/protocol/openid-connect/token"
    form = {
        "grant_type": "password",
        "client_id": client_id,
        "username": username,
        "password": password,
        "scope": "openid",
    }
    if client_secret:
        form["client_secret"] = client_secret
    hdrs = {"Content-Type": "application/x-www-form-urlencoded"}
    if host_header:
        hdrs["Host"] = host_header
    req = urllib.request.Request(url, data=urllib.parse.urlencode(form).encode("utf-8"), headers=hdrs, method="POST")
    with urllib.request.urlopen(req, timeout=15.0) as resp:
        return json.loads(resp.read().decode("utf-8"))["access_token"]


class SseWaiter(threading.Thread):
    """Subscribes to an SSE endpoint, signals readiness after initial snapshot,
    then waits for an event matching the target ticket code/id."""

    def __init__(
        self,
        viewer_id: int,
        url: str,
        headers: dict[str, str],
        ready_event: threading.Event,
        stop_event: threading.Event,
        target_ref: dict[str, str],
        timeout: float,
        initial_event_name: str = "INITIAL_DISPLAY",
    ) -> None:
        super().__init__(daemon=True)
        self.viewer_id = viewer_id
        self.url = url
        self.headers = headers
        self.ready_event = ready_event
        self.stop_event = stop_event
        self.target_ref = target_ref
        self.timeout = timeout
        self.initial_event_name = initial_event_name
        self.require_substring = ""
        self.result = ViewerEvent(viewer_id=viewer_id, received_at=None)
        self._conn: http.client.HTTPConnection | None = None

    def close(self) -> None:
        if self._conn is not None:
            try:
                self._conn.close()
            except OSError:
                pass

    def run(self) -> None:
        parsed = urllib.parse.urlparse(self.url)
        is_https = parsed.scheme == "https"
        port = parsed.port or (443 if is_https else 80)
        path = parsed.path + (f"?{parsed.query}" if parsed.query else "")
        cls = http.client.HTTPSConnection if is_https else http.client.HTTPConnection
        kwargs: dict[str, Any] = {"timeout": self.timeout}
        if is_https:
            kwargs["context"] = ssl.create_default_context()

        req_hdrs = {"Accept": "text/event-stream", "Cache-Control": "no-cache", **self.headers}
        try:
            conn = cls(parsed.hostname or "localhost", port, **kwargs)
            self._conn = conn
            conn.request("GET", path, headers=req_hdrs)
            resp = conn.getresponse()
            if resp.status != 200:
                self.result.error = f"http {resp.status}"
                self.ready_event.set()
                return

            cur_event = ""
            cur_data: list[str] = []
            marked_ready = False
            while not self.stop_event.is_set():
                raw = resp.fp.readline(65536)
                if not raw:
                    break
                line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
                if line.startswith(":"):
                    continue
                if line.startswith("event:"):
                    cur_event = line.split(":", 1)[1].strip()
                elif line.startswith("data:"):
                    cur_data.append(line.split(":", 1)[1].strip())
                elif line == "":
                    if cur_data:
                        data_blob = "\n".join(cur_data)
                        if not marked_ready and (cur_event == self.initial_event_name or self.initial_event_name == "*"):
                            marked_ready = True
                            self.ready_event.set()
                        else:
                            tid = self.target_ref.get("ticket_id", "")
                            tcode = self.target_ref.get("ticket_code", "")
                            matched = False
                            if tid and tid in data_blob:
                                matched = True
                            elif tcode and tcode in data_blob:
                                matched = True
                            if matched and cur_event not in ("INITIAL_DISPLAY", "INITIAL_SNAPSHOT"):
                                if self.require_substring and self.require_substring not in data_blob:
                                    cur_event = ""
                                    cur_data = []
                                    continue
                                self.result.received_at = time.perf_counter()
                                self.result.event_name = cur_event
                                return
                    cur_event = ""
                    cur_data = []
        except Exception as exc:  # noqa: BLE001
            if not self.stop_event.is_set():
                self.result.error = str(exc)
            if not self.ready_event.is_set():
                self.ready_event.set()
        finally:
            self.close()


def run_benchmark(args: argparse.Namespace) -> dict[str, Any]:
    base = args.base_url.rstrip("/")
    th = {"X-Tenant-Code": args.tenant}

    token = get_keycloak_token(
        args.keycloak_url,
        args.realm,
        args.client_id,
        args.client_secret,
        args.keycloak_host_header,
        args.counter_user,
        args.counter_pass,
    )
    auth_hdrs = {"Authorization": f"Bearer {token}", **th}

    # Resolve serviceId if omitted
    service_id = args.service_id
    if not service_id:
        st, payload, _ = http_json("GET", f"{base}/api/v1/public/services?page=0&size=10", headers=th)
        if st != 200:
            raise RuntimeError(f"Failed to list services: HTTP {st} {payload}")
        items = payload.get("data") or []
        if isinstance(items, dict):
            items = items.get("content") or items.get("items") or []
        if not items:
            raise RuntimeError(f"No active services found for tenant {args.tenant}")
        service_id = str(items[0]["id"])

    cycles: list[CycleMetrics] = []
    for i in range(1, args.iterations + 1):
        # 1. Start N Lobby SSE viewers and wait for INITIAL_DISPLAY
        target_ref: dict[str, str] = {}
        stop_ev = threading.Event()
        ready_events = [threading.Event() for _ in range(args.viewers)]
        lobby_url = f"{base}/api/v1/public/queue/display/stream?tenantCode={urllib.parse.quote(args.tenant)}"
        waiters = [
            SseWaiter(v, lobby_url, th, ready_events[v], stop_ev, target_ref, args.sse_timeout, "INITIAL_DISPLAY")
            for v in range(args.viewers)
        ]
        for w in waiters:
            w.start()
        for ev in ready_events:
            ev.wait(timeout=args.sse_timeout)

        # 2. Issue walk-in ticket
        phone = f"09{i:08d}"[-10:]
        st, t_payload, issue_ms = http_json(
            "POST",
            f"{base}/api/v1/public/tickets",
            headers=th,
            json_body={
                "serviceId": service_id,
                "customerPhone": phone,
                "customerName": f"SSE Latency Probe #{i}",
            },
        )
        if st not in (200, 201):
            stop_ev.set()
            raise RuntimeError(f"Iteration {i}: failed to issue ticket HTTP {st}: {t_payload}")
        ticket_data = t_payload.get("data") or {}
        ticket_id = str(ticket_data.get("id") or "")
        ticket_code = str(ticket_data.get("ticketCode") or "")
        target_ref["ticket_id"] = ticket_id
        target_ref["ticket_code"] = ticket_code

        # 3. Optional per-ticket SSE subscriber
        ticket_waiter: SseWaiter | None = None
        if args.include_ticket_sse and ticket_code:
            t_ready = threading.Event()
            t_url = f"{base}/api/v1/public/tickets/{urllib.parse.quote(ticket_code)}/stream?tenantCode={urllib.parse.quote(args.tenant)}"
            ticket_waiter = SseWaiter(0, t_url, th, t_ready, stop_ev, target_ref, args.sse_timeout, "*")
            ticket_waiter.require_substring = '"CALLING"'
            ticket_waiter.start()
            t_ready.wait(timeout=args.sse_timeout)

        # Slight settle so all lobby subscribers are actively parked on readline()
        time.sleep(0.05)

        # 4. Trigger call-next and record exact send timestamp
        call_started = time.perf_counter()
        st, c_payload, call_next_ms = http_json(
            "POST",
            f"{base}/api/v1/queue/call-next",
            headers=auth_hdrs,
            json_body={"serviceId": service_id, "counterLabel": args.counter_label},
        )
        if st != 200:
            stop_ev.set()
            raise RuntimeError(f"Iteration {i}: call-next failed HTTP {st}: {c_payload}")

        called_id = str(((c_payload or {}).get("data") or {}).get("id") or ticket_id)
        called_code = str(((c_payload or {}).get("data") or {}).get("ticketCode") or ticket_code)
        target_ref["ticket_id"] = called_id
        target_ref["ticket_code"] = called_code

        # Wait for all viewers to receive the event (bounded by --sse-timeout)
        deadline = time.monotonic() + args.sse_timeout
        for w in waiters:
            remaining = max(0.0, deadline - time.monotonic())
            w.join(timeout=remaining)
        ticket_sse_ms: float | None = None
        if ticket_waiter is not None:
            remaining = max(0.0, deadline - time.monotonic())
            ticket_waiter.join(timeout=remaining)
            if ticket_waiter.result.received_at is not None:
                ticket_sse_ms = round((ticket_waiter.result.received_at - call_started) * 1000.0, 2)

        stop_ev.set()
        for w in waiters:
            w.close()
        if ticket_waiter is not None:
            ticket_waiter.close()

        latencies = [
            (w.result.received_at - call_started) * 1000.0
            for w in waiters
            if w.result.received_at is not None
        ]
        received = len(latencies)
        missed = args.viewers - received
        first_ms = round(min(latencies), 2) if latencies else None
        median_ms = round(statistics.median(latencies), 2) if latencies else None
        last_ms = round(max(latencies), 2) if latencies else None

        # 5. Cleanup ticket so queue ends clean
        cleanup_ok = True
        if args.cleanup and called_id:
            st1, _, _ = http_json("POST", f"{base}/api/v1/queue/tickets/{called_id}/serve", headers=auth_hdrs, json_body={})
            st2, _, _ = http_json("POST", f"{base}/api/v1/queue/tickets/{called_id}/complete", headers=auth_hdrs, json_body={})
            cleanup_ok = st1 == 200 and st2 == 200

        cm = CycleMetrics(
            iteration=i,
            ticket_id=called_id,
            ticket_code=called_code,
            viewers=args.viewers,
            issue_ticket_ms=round(issue_ms, 2),
            call_next_http_ms=round(call_next_ms, 2),
            lobby_first_ms=first_ms,
            lobby_median_ms=median_ms,
            lobby_last_ms=last_ms,
            lobby_received=received,
            lobby_missed=missed,
            ticket_sse_ms=ticket_sse_ms,
            cleanup_ok=cleanup_ok,
        )
        cycles.append(cm)
        print(
            f"[iter {i:02d}] ticket={called_code} viewers={args.viewers} "
            f"call_next={cm.call_next_http_ms:.1f}ms "
            f"lobby_sse(first/med/last)={first_ms}/{median_ms}/{last_ms}ms "
            f"recv={received}/{args.viewers} ticket_sse={ticket_sse_ms}ms cleanup={cleanup_ok}"
        )

    call_next_vals = [c.call_next_http_ms for c in cycles]
    first_vals = [c.lobby_first_ms for c in cycles if c.lobby_first_ms is not None]
    last_vals = [c.lobby_last_ms for c in cycles if c.lobby_last_ms is not None]
    ticket_vals = [c.ticket_sse_ms for c in cycles if c.ticket_sse_ms is not None]

    return {
        "timestamp": dt.datetime.now(dt.timezone.utc).isoformat(),
        "baseUrl": base,
        "tenant": args.tenant,
        "serviceId": service_id,
        "viewers": args.viewers,
        "iterations": args.iterations,
        "summary": {
            "totalExpectedDeliveries": args.iterations * args.viewers,
            "totalReceivedDeliveries": sum(c.lobby_received for c in cycles),
            "totalMissedDeliveries": sum(c.lobby_missed for c in cycles),
            "callNextHttpMs": {
                "p50": percentile(call_next_vals, 50),
                "p95": percentile(call_next_vals, 95),
                "p99": percentile(call_next_vals, 99),
                "max": round(max(call_next_vals), 2) if call_next_vals else None,
            },
            "lobbySseFirstViewerMs": {
                "p50": percentile(first_vals, 50),
                "p95": percentile(first_vals, 95),
                "p99": percentile(first_vals, 99),
                "max": round(max(first_vals), 2) if first_vals else None,
            },
            "lobbySseLastViewerMs": {
                "p50": percentile(last_vals, 50),
                "p95": percentile(last_vals, 95),
                "p99": percentile(last_vals, 99),
                "max": round(max(last_vals), 2) if last_vals else None,
            },
            "ticketSseMs": {
                "p50": percentile(ticket_vals, 50),
                "p95": percentile(ticket_vals, 95),
                "p99": percentile(ticket_vals, 99),
                "max": round(max(ticket_vals), 2) if ticket_vals else None,
            },
        },
        "cycles": [asdict(c) for c in cycles],
    }


def parse_args() -> argparse.Namespace:
    pre = argparse.ArgumentParser(add_help=False)
    pre.add_argument("--env-file", default=None)
    pre_args, _ = pre.parse_known_args()
    if pre_args.env_file:
        load_env_file(Path(pre_args.env_file))

    parser = argparse.ArgumentParser(description="Measure NextTurn call-next -> Lobby/Ticket SSE sync latency (#49)")
    parser.add_argument("--env-file", default=pre_args.env_file)
    parser.add_argument("--base-url", default=os.getenv("PERF_BASE_URL", "http://localhost:8080"))
    parser.add_argument("--keycloak-url", default=os.getenv("KEYCLOAK_AUTH_SERVER_URL", "http://localhost:8180"))
    parser.add_argument("--keycloak-host-header", default=os.getenv("PERF_KEYCLOAK_HOST_HEADER", ""))
    parser.add_argument("--realm", default=os.getenv("KEYCLOAK_REALM", "nextturn"))
    parser.add_argument("--client-id", default=os.getenv("KEYCLOAK_CLIENT_ID", "nextturn-backend"))
    parser.add_argument("--client-secret", default=os.getenv("KEYCLOAK_CLIENT_SECRET", ""))
    parser.add_argument("--tenant", default=os.getenv("PERF_TENANT", "shop-b"))
    parser.add_argument("--service-id", default=os.getenv("PERF_SERVICE_ID", ""))
    parser.add_argument("--counter-user", default=os.getenv("PERF_COUNTER_USER", ""))
    parser.add_argument("--counter-pass", default=os.getenv("PERF_COUNTER_PASS", ""))
    parser.add_argument("--counter-label", default="Quầy Perf")
    parser.add_argument("--viewers", type=int, default=10)
    parser.add_argument("--iterations", type=int, default=5)
    parser.add_argument("--sse-timeout", type=float, default=5.0)
    parser.add_argument("--include-ticket-sse", action="store_true")
    parser.add_argument("--no-cleanup", dest="cleanup", action="store_false")
    parser.set_defaults(cleanup=True)
    parser.add_argument("--confirm-writes", action="store_true", help="Required flag confirming ticket writes to target tenant")
    parser.add_argument("--json-out", default=None)
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    if not args.confirm_writes:
        print("Refusing to create tickets without --confirm-writes.", file=sys.stderr)
        return 2
    if not args.counter_user:
        args.counter_user = f"counter-{args.tenant}"
    if not args.counter_pass:
        print("Missing --counter-pass / PERF_COUNTER_PASS.", file=sys.stderr)
        return 2

    report = run_benchmark(args)
    print("\nSummary:", json.dumps(report["summary"], indent=2))
    if args.json_out:
        Path(args.json_out).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return 0 if report["summary"]["totalMissedDeliveries"] == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
