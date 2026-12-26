"""External asynchronous moving-rider order simulator for Tomato Live (Phase 18 / G2).

Exercises the real Spring Boot HTTP API (auth, idempotent orders, HMAC-SHA256 webhooks,
Redis GEO 5s location updates, async dispatch, 2s offer polling, 8x duplicate race bursts,
capacity reuse, and streaming SSE tracking verification).

Never writes directly to PostgreSQL or Redis. Strictly restricted to localhost URLs.
Never persists JWTs or webhook secrets in reports.
"""

from __future__ import annotations

import argparse
import asyncio
import csv
import hashlib
import hmac
import json
import math
import os
import platform
import random
import shutil
import subprocess
import sys
import time
import urllib.parse
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import aiohttp

BASE_LAT = 22.5726
BASE_LNG = 88.3639
DEFAULT_MOCK_WEBHOOK_SECRET = "whsec_aiopen_r2_test"


@dataclass
class SimulationConfig:
    scenario: str = "smoke"
    base_url: str = "http://127.0.0.1:8080"
    restaurants: int = 10
    customers: int = 20
    orders: int = 6
    riders: int = 5
    rider_capacity: int = 2
    location_interval_s: float = 5.0
    poll_interval_s: float = 2.0
    arrival_window_s: float = 10.0
    deadline_s: float = 35.0
    duplicate_concurrency: int = 8
    sse_samples: int = 1
    seed: int = 42
    request_timeout_s: float = 10.0
    delivery_step_s: float = 0.8
    delivery_steps: int = 3
    report_dir: Path = Path("reports")


@dataclass
class RiderState:
    rider_id: str
    token: str
    capacity: int
    lat: float
    lng: float
    active_orders: int = 0
    max_load: int = 0
    target_lat: float | None = None
    target_lng: float | None = None
    step_idx: int = 0
    moved_updates: int = 0


@dataclass
class SseResult:
    order_id: str
    verified: bool = False
    events: set[str] = field(default_factory=set)
    saw_eta_change: bool = False
    saw_terminal: bool = False
    closed_cleanly: bool = False
    last_eta: int | None = None
    error: str | None = None


def percentile_nearest_rank(values: list[float], pct: float) -> float | None:
    """Nearest-rank percentile over sorted positive latency samples (seconds)."""
    if not values:
        return None
    ordered = sorted(values)
    rank = max(0, min(len(ordered) - 1, math.ceil(pct * len(ordered)) - 1))
    return round(ordered[rank], 6)


def latency_summary(values: list[float]) -> dict[str, Any]:
    if not values:
        return {"count": 0, "min": None, "avg": None, "p50": None, "p95": None, "p99": None, "max": None}
    return {
        "count": len(values),
        "min": round(min(values), 6),
        "avg": round(sum(values) / len(values), 6),
        "p50": percentile_nearest_rank(values, 0.50),
        "p95": percentile_nearest_rank(values, 0.95),
        "p99": percentile_nearest_rank(values, 0.99),
        "max": round(max(values), 6),
    }


def validate_localhost_url(base_url: str) -> str:
    parsed = urllib.parse.urlparse(base_url)
    if parsed.scheme not in ("http", "https") or parsed.hostname not in ("localhost", "127.0.0.1", "::1"):
        raise ValueError(f"Refusing non-local target URL '{base_url}'. Simulator targets localhost only.")
    return base_url.rstrip("/")


class TomatoSimulator:
    def __init__(self, config: SimulationConfig) -> None:
        self.cfg = config
        self.base_url = validate_localhost_url(config.base_url)
        self.rng = random.Random(config.seed)
        self.run_id = f"{config.scenario}-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}-{uuid.uuid4().hex[:8]}"
        self.webhook_secret = os.environ.get("PAYMENT_WEBHOOK_SECRET", DEFAULT_MOCK_WEBHOOK_SECRET)

        self.session: aiohttp.ClientSession | None = None
        self.http_sem = asyncio.Semaphore(64)
        self.restaurants: list[dict[str, Any]] = []
        self.customers: list[dict[str, Any]] = []
        self.riders: dict[str, RiderState] = {}

        self.order_meta: dict[str, dict[str, Any]] = {}
        self.claimed_offers: set[str] = set()
        self.assigned_orders: set[str] = set()
        self.delivered_orders: set[str] = set()
        self.order_delivered_events: dict[str, asyncio.Event] = {}
        self.ready_started_at: dict[str, float] = {}
        self.sse_results: dict[str, SseResult] = {}

        self.stop_event = asyncio.Event()
        self.bg_tasks: list[asyncio.Task[Any]] = []
        self.delivery_tasks: list[asyncio.Task[Any]] = []

        # Separate outcome counters (never lump unexpected 409s into expected conflicts!)
        self.success_count = 0
        self.expected_conflicts = 0
        self.unexpected_4xx = 0
        self.unexpected_5xx = 0
        self.timeout_count = 0
        self.network_errors = 0
        self.failed_lifecycles = 0
        self.location_updates = 0
        self.moving_riders: set[str] = set()
        self.race_payment_ack_200 = 0
        self.race_payment_conflict_409 = 0
        self.race_accept_ok_200 = 0
        self.race_accept_conflict_409 = 0
        self.error_samples: list[str] = []

        # Latency buckets (seconds)
        self.latencies: dict[str, list[float]] = {
            "order_create": [],
            "payment_webhook": [],
            "order_ready": [],
            "offer_accept": [],
            "dispatch_end_to_end": [],
            "location_update": [],
            "order_lifecycle": [],
        }

        self.provisioning_seconds = 0.0
        self.elapsed_seconds = 0.0
        self.max_client_load = 0
        self.audit_details: dict[str, Any] = {}

    def _record_error(self, label: str) -> None:
        if len(self.error_samples) < 25:
            self.error_samples.append(label)

    def _sign_webhook(self, raw_body: bytes) -> str:
        ts = str(int(time.time()))
        signed_payload = f"{ts}.".encode("utf-8") + raw_body
        sig = hmac.new(self.webhook_secret.encode("utf-8"), signed_payload, hashlib.sha256).hexdigest()
        return f"t={ts},v1={sig}"

    async def call(
        self,
        method: str,
        path: str,
        *,
        token: str | None = None,
        json_body: dict[str, Any] | None = None,
        raw_body: bytes | None = None,
        extra_headers: dict[str, str] | None = None,
        bucket: str | None = None,
        allow_409_expected: bool = False,
    ) -> tuple[int | None, Any, float]:
        assert self.session is not None
        headers: dict[str, str] = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if extra_headers:
            headers.update(extra_headers)

        data: bytes | None = raw_body
        if json_body is not None:
            data = json.dumps(json_body, separators=(",", ":")).encode("utf-8")
            headers["Content-Type"] = "application/json"
        elif raw_body is not None and "Content-Type" not in headers:
            headers["Content-Type"] = "application/json"

        url = f"{self.base_url}{path}"
        t0 = time.perf_counter()
        async with self.http_sem:
            try:
                async with self.session.request(method, url, headers=headers, data=data) as resp:
                    elapsed = time.perf_counter() - t0
                    text = await resp.text()
                    parsed: Any = None
                    if text:
                        try:
                            parsed = json.loads(text)
                        except json.JSONDecodeError:
                            parsed = text
                    if 200 <= resp.status < 300:
                        self.success_count += 1
                        if bucket:
                            self.latencies[bucket].append(elapsed)
                    elif resp.status == 409 and allow_409_expected:
                        self.expected_conflicts += 1
                    elif 400 <= resp.status < 500:
                        self.unexpected_4xx += 1
                        self._record_error(f"{method} {path} -> {resp.status}")
                    else:
                        self.unexpected_5xx += 1
                        self._record_error(f"{method} {path} -> {resp.status}")
                    return resp.status, parsed, elapsed
            except asyncio.TimeoutError:
                self.timeout_count += 1
                self._record_error(f"{method} {path} -> TIMEOUT")
                return None, None, time.perf_counter() - t0
            except aiohttp.ClientError as ex:
                self.network_errors += 1
                self._record_error(f"{method} {path} -> NET:{type(ex).__name__}")
                return None, None, time.perf_counter() - t0

    async def provision_actors(self) -> None:
        t0 = time.perf_counter()
        payload = {
            "riders": self.cfg.riders,
            "restaurants": self.cfg.restaurants,
            "customers": max(self.cfg.customers, 2),
            "near": {"lat": BASE_LAT, "lng": BASE_LNG},
            "rider_capacity": self.cfg.rider_capacity,
        }
        status, data, _ = await self.call("POST", "/api/eval/actors", json_body=payload)
        if status != 200 or not isinstance(data, dict):
            raise RuntimeError(f"Failed to provision evaluation actors (HTTP {status}). Ensure EVAL_ENABLED=true.")

        self.restaurants = data["restaurants"]
        self.customers = data["customers"]
        for r in data["riders"]:
            # Small deterministic cluster around restaurant area for realistic discovery
            lat = BASE_LAT + self.rng.uniform(-0.008, 0.008)
            lng = BASE_LNG + self.rng.uniform(-0.008, 0.008)
            self.riders[r["id"]] = RiderState(
                rider_id=r["id"],
                token=r["token"],
                capacity=int(r["capacity"]),
                lat=lat,
                lng=lng,
            )
        # Seed exact initial coordinates so movement deltas start cleanly
        await asyncio.gather(*(self._send_location(rs, rs.lat, rs.lng) for rs in self.riders.values()))
        self.provisioning_seconds = time.perf_counter() - t0

    async def compete(self, coro_factory: Any, count: int) -> list[tuple[int | None, Any, float]]:
        return list(await asyncio.gather(*(coro_factory() for _ in range(count))))

    async def create(self, index: int, trigger_duplicate_payment_race: bool) -> str | None:
        cust = self.customers[index % len(self.customers)]
        rest = self.restaurants[index % len(self.restaurants)]
        idem_key = f"{self.run_id}-ord-{index}"
        del_lat = BASE_LAT + self.rng.uniform(-0.015, 0.015)
        del_lng = BASE_LNG + self.rng.uniform(-0.015, 0.015)
        qty = self.rng.randint(1, 3)
        unit_price = 15000
        expected_total = qty * unit_price

        order_body = {
            "restaurant_id": rest["id"],
            "items": [{"name": "Biryani", "quantity": qty, "unit_price": unit_price}],
            "delivery_location": {"lat": round(del_lat, 6), "lng": round(del_lng, 6)},
        }
        t_life_start = time.perf_counter()
        status, data, _ = await self.call(
            "POST",
            "/api/orders",
            token=cust["token"],
            json_body=order_body,
            extra_headers={"Idempotency-Key": idem_key},
            bucket="order_create",
        )
        if status not in (200, 201) or not isinstance(data, dict):
            self.failed_lifecycles += 1
            return None

        order_id = str(data["id"])
        self.order_delivered_events[order_id] = asyncio.Event()
        self.order_meta[order_id] = {
            "customer_token": cust["token"],
            "restaurant_token": rest["token"],
            "delivery_lat": round(del_lat, 6),
            "delivery_lng": round(del_lng, 6),
            "total": expected_total,
            "lifecycle_start": t_life_start,
        }

        evt_id = f"evt_{self.run_id}_{index}"
        raw_webhook = json.dumps(
            {
                "id": evt_id,
                "type": "payment.succeeded",
                "data": {"order_id": order_id, "amount": expected_total},
            },
            separators=(",", ":"),
        ).encode("utf-8")

        if trigger_duplicate_payment_race and self.cfg.duplicate_concurrency > 1:
            results = await self.compete(
                lambda: self.call(
                    "POST",
                    "/api/payments/webhook",
                    raw_body=raw_webhook,
                    extra_headers={"X-Signature": self._sign_webhook(raw_webhook)},
                    bucket="payment_webhook",
                    allow_409_expected=True,
                ),
                self.cfg.duplicate_concurrency,
            )
            for code, _, _ in results:
                if code == 200:
                    self.race_payment_ack_200 += 1
                elif code == 409:
                    self.race_payment_conflict_409 += 1
            if not any(code == 200 for code, _, _ in results):
                self.failed_lifecycles += 1
                return order_id
        else:
            p_status, _, _ = await self.call(
                "POST",
                "/api/payments/webhook",
                raw_body=raw_webhook,
                extra_headers={"X-Signature": self._sign_webhook(raw_webhook)},
                bucket="payment_webhook",
            )
            if p_status != 200:
                self.failed_lifecycles += 1
                return order_id

        # Restaurant accepts -> marks READY (async dispatch kicks off)
        acc_status = await self.status(order_id, rest["token"], "ACCEPTED")
        if acc_status != 200:
            self.failed_lifecycles += 1
            return order_id

        self.ready_started_at[order_id] = time.perf_counter()
        rdy_status = await self.status(order_id, rest["token"], "READY", bucket="order_ready")
        if rdy_status != 200:
            self.ready_started_at.pop(order_id, None)
            self.failed_lifecycles += 1
        return order_id

    async def status(self, order_id: str, token: str, target: str, bucket: str | None = None) -> int | None:
        code, _, _ = await self.call(
            "POST",
            f"/api/orders/{order_id}/status",
            token=token,
            json_body={"status": target},
            bucket=bucket,
        )
        return code

    async def _send_location(self, rider: RiderState, lat: float, lng: float) -> bool:
        code, _, _ = await self.call(
            "POST",
            f"/api/riders/{rider.rider_id}/location",
            token=rider.token,
            json_body={"lat": round(lat, 6), "lng": round(lng, 6)},
            bucket="location_update",
        )
        if code == 200:
            rider.lat = lat
            rider.lng = lng
            self.location_updates += 1
            return True
        return False

    async def ping_loop(self, rider: RiderState) -> None:
        while not self.stop_event.is_set():
            rider.step_idx += 1
            if rider.target_lat is not None and rider.target_lng is not None:
                # Move 35% closer toward destination each update (accelerated synthetic movement)
                new_lat = rider.lat + (rider.target_lat - rider.lat) * 0.35 + 0.00005
                new_lng = rider.lng + (rider.target_lng - rider.lng) * 0.35
            else:
                angle = (rider.step_idx * 0.6) + (hash(rider.rider_id) % 10)
                new_lat = rider.lat + math.sin(angle) * 0.0004
                new_lng = rider.lng + math.cos(angle) * 0.0004
            ok = await self._send_location(rider, new_lat, new_lng)
            if ok:
                rider.moved_updates += 1
                self.moving_riders.add(rider.rider_id)
            try:
                await asyncio.wait_for(self.stop_event.wait(), timeout=self.cfg.location_interval_s)
            except asyncio.TimeoutError:
                pass

    async def poll(self, rider: RiderState, race_state: dict[str, bool]) -> None:
        while not self.stop_event.is_set():
            if len(self.delivered_orders) >= self.cfg.orders:
                break
            code, data, _ = await self.call(
                "GET",
                f"/api/riders/{rider.rider_id}/offers",
                token=rider.token,
            )
            if code == 200 and isinstance(data, dict):
                for offer in data.get("offers", []):
                    offer_id = str(offer["offer_id"])
                    order_id = str(offer["order_id"])
                    if offer_id in self.claimed_offers:
                        continue
                    self.claimed_offers.add(offer_id)
                    do_race = False
                    if not race_state["accept_raced"] and self.cfg.duplicate_concurrency > 1:
                        race_state["accept_raced"] = True
                        do_race = True
                    task = asyncio.create_task(self.deliver(rider, offer_id, order_id, do_race))
                    self.delivery_tasks.append(task)
            try:
                await asyncio.wait_for(self.stop_event.wait(), timeout=self.cfg.poll_interval_s)
            except asyncio.TimeoutError:
                pass

    async def deliver(self, rider: RiderState, offer_id: str, order_id: str, duplicate_race: bool) -> None:
        if duplicate_race:
            results = await self.compete(
                lambda: self.call(
                    "POST",
                    f"/api/riders/{rider.rider_id}/offers/{offer_id}/accept",
                    token=rider.token,
                    bucket="offer_accept",
                    allow_409_expected=True,
                ),
                self.cfg.duplicate_concurrency,
            )
            wins = [r for r in results if r[0] == 200]
            conflicts = [r for r in results if r[0] == 409]
            self.race_accept_ok_200 += len(wins)
            self.race_accept_conflict_409 += len(conflicts)
            if not wins:
                return
        else:
            code, _, _ = await self.call(
                "POST",
                f"/api/riders/{rider.rider_id}/offers/{offer_id}/accept",
                token=rider.token,
                bucket="offer_accept",
                allow_409_expected=True,
            )
            if code != 200:
                return

        # Record accepted assignment and end-to-end dispatch latency (READY start -> accept 200)
        if order_id in self.ready_started_at:
            self.latencies["dispatch_end_to_end"].append(time.perf_counter() - self.ready_started_at[order_id])
        self.assigned_orders.add(order_id)
        rider.active_orders += 1
        rider.max_load = max(rider.max_load, rider.active_orders)
        self.max_client_load = max(self.max_client_load, rider.active_orders)

        meta = self.order_meta.get(order_id)
        try:
            pick_code = await self.status(order_id, rider.token, "PICKED_UP")
            if pick_code != 200:
                self.failed_lifecycles += 1
                return

            if meta:
                dest_lat = meta["delivery_lat"]
                dest_lng = meta["delivery_lng"]
                rider.target_lat = dest_lat
                rider.target_lng = dest_lng
                start_lat, start_lng = rider.lat, rider.lng
                for step in range(1, self.cfg.delivery_steps + 1):
                    frac = step / self.cfg.delivery_steps
                    cur_lat = start_lat + (dest_lat - start_lat) * frac
                    cur_lng = start_lng + (dest_lng - start_lng) * frac
                    await self._send_location(rider, cur_lat, cur_lng)
                    await asyncio.sleep(self.cfg.delivery_step_s)
                rider.target_lat = None
                rider.target_lng = None

            del_code = await self.status(order_id, rider.token, "DELIVERED")
            if del_code != 200 or not meta:
                self.failed_lifecycles += 1
                return

            # Confirm authoritative final state from backend
            g_code, g_data, _ = await self.call("GET", f"/api/orders/{order_id}", token=meta["customer_token"])
            if g_code == 200 and isinstance(g_data, dict) and g_data.get("status") == "DELIVERED":
                self.delivered_orders.add(order_id)
                self.latencies["order_lifecycle"].append(time.perf_counter() - meta["lifecycle_start"])
                ev = self.order_delivered_events.get(order_id)
                if ev:
                    ev.set()
            else:
                self.failed_lifecycles += 1
        finally:
            rider.active_orders = max(0, rider.active_orders - 1)

    async def track(self, order_id: str, customer_token: str) -> SseResult:
        assert self.session is not None
        res = SseResult(order_id=order_id)
        self.sse_results[order_id] = res
        url = f"{self.base_url}/api/orders/{order_id}/track"
        headers = {
            "Authorization": f"Bearer {customer_token}",
            "Accept": "text/event-stream",
        }
        stream_timeout = aiohttp.ClientTimeout(total=self.cfg.deadline_s)
        try:
            async with self.session.get(url, headers=headers, timeout=stream_timeout) as resp:
                if resp.status != 200:
                    res.error = f"HTTP {resp.status}"
                    return res
                current_event: str | None = None
                data_lines: list[str] = []
                async for raw_line in resp.content:
                    line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                    if line.startswith(":"):
                        continue
                    if line.startswith("event:"):
                        current_event = line[6:].strip()
                    elif line.startswith("data:"):
                        data_lines.append(line[5:].strip())
                    elif line == "" and data_lines:
                        raw_json = "\n".join(data_lines)
                        data_lines.clear()
                        try:
                            payload = json.loads(raw_json)
                        except json.JSONDecodeError:
                            current_event = None
                            continue
                        evt = current_event or "message"
                        res.events.add(evt)
                        eta = payload.get("eta_seconds")
                        if isinstance(eta, int):
                            if res.last_eta is not None and eta != res.last_eta:
                                res.saw_eta_change = True
                            res.last_eta = eta
                        if payload.get("status") == "DELIVERED":
                            res.saw_terminal = True
                        current_event = None
                res.closed_cleanly = True
        except asyncio.TimeoutError:
            res.error = "SSE_TIMEOUT"
        except aiohttp.ClientError as ex:
            res.error = f"SSE_NET:{type(ex).__name__}"

        res.verified = (
            "snapshot" in res.events
            and "status" in res.events
            and res.saw_terminal
            and res.closed_cleanly
        )
        return res

    async def run(self) -> dict[str, Any]:
        timeout = aiohttp.ClientTimeout(total=self.cfg.request_timeout_s)
        connector = aiohttp.TCPConnector(limit=128)
        async with aiohttp.ClientSession(timeout=timeout, connector=connector) as session:
            self.session = session
            await self.provision_actors()

            race_state = {"accept_raced": False}
            workload_start = time.perf_counter()

            # Start continuous 5s moving-rider pings and 2s offer polling loops
            for rs in self.riders.values():
                self.bg_tasks.append(asyncio.create_task(self.ping_loop(rs)))
                self.bg_tasks.append(asyncio.create_task(self.poll(rs, race_state)))

            # Spread order creation across configured arrival window
            sse_tasks: list[asyncio.Task[SseResult]] = []
            order_tasks: list[asyncio.Task[str | None]] = []
            step_delay = self.cfg.arrival_window_s / max(self.cfg.orders, 1)

            for idx in range(self.cfg.orders):
                trigger_pay_race = idx == 0 and self.cfg.duplicate_concurrency > 1
                t = asyncio.create_task(self.create(idx, trigger_pay_race))
                order_tasks.append(t)
                if len(sse_tasks) < self.cfg.sse_samples:
                    oid = await t
                    if oid and oid in self.order_meta:
                        sse_tasks.append(
                            asyncio.create_task(self.track(oid, self.order_meta[oid]["customer_token"]))
                        )
                if step_delay > 0:
                    await asyncio.sleep(step_delay)

            await asyncio.gather(*order_tasks, return_exceptions=True)

            # Wait until all orders delivered or overall workload deadline reached
            deadline_at = workload_start + self.cfg.deadline_s
            while len(self.delivered_orders) < self.cfg.orders and time.perf_counter() < deadline_at:
                await asyncio.sleep(0.25)

            self.stop_event.set()
            if self.delivery_tasks:
                await asyncio.gather(*self.delivery_tasks, return_exceptions=True)
            if sse_tasks:
                await asyncio.gather(*sse_tasks, return_exceptions=True)
            for t in self.bg_tasks:
                t.cancel()
            await asyncio.gather(*self.bg_tasks, return_exceptions=True)
            self.elapsed_seconds = round(time.perf_counter() - workload_start, 3)

        self.audit_details = self._run_sql_audit()
        return self.report()

    def _run_sql_audit(self) -> dict[str, Any]:
        audit_sql = Path(__file__).with_name("audit.sql")
        if not audit_sql.exists():
            return {"status": "SKIPPED", "reason": "audit.sql missing", "rows": {}}

        db_url = os.environ.get("TOMATO_AUDIT_DB_URL")
        psql = shutil.which("psql")
        cmd: list[str] | None = None
        if db_url and psql:
            cmd = [psql, db_url, "-v", "ON_ERROR_STOP=1", "-t", "-A", "-F", "|", "-f", str(audit_sql)]
        elif os.environ.get("TOMATO_AUDIT_DOCKER_CONTAINER"):
            container = os.environ["TOMATO_AUDIT_DOCKER_CONTAINER"]
            user = os.environ.get("TOMATO_TEST_DB_USER", "tomato_test")
            db = os.environ.get("TOMATO_TEST_DB_NAME", "tomato_live_test")
            cmd = ["docker", "exec", "-i", container, "psql", "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1", "-t", "-A", "-F", "|"]

        if not cmd:
            return {"status": "SKIPPED", "reason": "Set TOMATO_AUDIT_DB_URL (with psql) or TOMATO_AUDIT_DOCKER_CONTAINER", "rows": {}}

        try:
            sql_bytes = audit_sql.read_bytes() if cmd[0] == "docker" else None
            proc = subprocess.run(cmd, input=sql_bytes, capture_output=True, timeout=30, check=False)
            if proc.returncode != 0:
                return {"status": "FAILED", "reason": f"psql exit {proc.returncode}", "rows": {}}
            rows: dict[str, int] = {}
            for line in proc.stdout.decode("utf-8", errors="replace").splitlines():
                if "|" not in line:
                    continue
                k, v = line.split("|", 1)
                rows[k.strip()] = int(v.strip())
            critical_violations = {k: v for k, v in rows.items() if k != "max_database_load" and v != 0}
            return {
                "status": "PASS" if not critical_violations else "FAIL",
                "reason": None if not critical_violations else f"Violations: {critical_violations}",
                "rows": rows,
            }
        except (OSError, subprocess.SubprocessError, ValueError) as ex:
            return {"status": "SKIPPED", "reason": type(ex).__name__, "rows": {}}

    def report(self) -> dict[str, Any]:
        audit_rows = self.audit_details.get("rows", {})
        audit_status = self.audit_details.get("status", "SKIPPED")
        audit_pass: bool | None = True if audit_status == "PASS" else (False if audit_status == "FAIL" else None)

        sse_verified = sum(1 for r in self.sse_results.values() if r.verified)
        latency_stats = {name: latency_summary(vals) for name, vals in self.latencies.items()}
        dupes = audit_rows.get("duplicate_active_assignments")
        cap_viols = audit_rows.get("rider_capacity_violations")
        max_db_load = audit_rows.get("max_database_load")

        scenario_pass = (
            len(self.delivered_orders) == self.cfg.orders
            and self.elapsed_seconds <= self.cfg.deadline_s
            and self.unexpected_5xx == 0
            and self.failed_lifecycles == 0
            and self.max_client_load <= self.cfg.rider_capacity
            and sse_verified >= min(self.cfg.sse_samples, self.cfg.orders)
            and audit_pass is True
        )

        payload: dict[str, Any] = {
            "run_id": self.run_id,
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "scenario": self.cfg.scenario,
            "seed": self.cfg.seed,
            "environment": {
                "python": platform.python_version(),
                "platform": platform.platform(),
                "base_url": self.base_url,
            },
            "config": {
                "restaurants": self.cfg.restaurants,
                "customers": max(self.cfg.customers, 2),
                "orders": self.cfg.orders,
                "riders": self.cfg.riders,
                "rider_capacity": self.cfg.rider_capacity,
                "location_interval_s": self.cfg.location_interval_s,
                "poll_interval_s": self.cfg.poll_interval_s,
                "arrival_window_s": self.cfg.arrival_window_s,
                "deadline_s": self.cfg.deadline_s,
                "duplicate_concurrency": self.cfg.duplicate_concurrency,
                "sse_samples": self.cfg.sse_samples,
            },
            "requested_orders": self.cfg.orders,
            "requested_riders": self.cfg.riders,
            "provisioning_seconds": round(self.provisioning_seconds, 3),
            "elapsed_seconds": self.elapsed_seconds,
            "created": len(self.order_meta),
            "assigned": len(self.assigned_orders),
            "delivered": len(self.delivered_orders),
            "moving_riders": len(self.moving_riders),
            "location_updates": self.location_updates,
            "max_client_load": self.max_client_load,
            "max_database_load": max_db_load,
            "duplicate_assignments": dupes,
            "capacity_violations": cap_viols,
            "expected_conflicts": self.expected_conflicts,
            "unexpected_failures": self.unexpected_4xx + self.unexpected_5xx + self.timeout_count + self.network_errors + self.failed_lifecycles,
            "counters": {
                "success": self.success_count,
                "expected_conflicts": self.expected_conflicts,
                "unexpected_4xx": self.unexpected_4xx,
                "unexpected_5xx": self.unexpected_5xx,
                "timeouts": self.timeout_count,
                "network_errors": self.network_errors,
                "failed_lifecycles": self.failed_lifecycles,
                "race_payment_ack_200": self.race_payment_ack_200,
                "race_payment_conflict_409": self.race_payment_conflict_409,
                "race_accept_ok_200": self.race_accept_ok_200,
                "race_accept_conflict_409": self.race_accept_conflict_409,
            },
            "sse_verified": sse_verified,
            "sse_details": [
                {
                    "order_id": r.order_id,
                    "verified": r.verified,
                    "events": sorted(r.events),
                    "saw_eta_change": r.saw_eta_change,
                    "saw_terminal": r.saw_terminal,
                    "closed_cleanly": r.closed_cleanly,
                    "error": r.error,
                }
                for r in self.sse_results.values()
            ],
            "latencies_seconds": latency_stats,
            "percentile_method": "nearest-rank (ceil(p * n))",
            "database_audit_status": audit_status,
            "database_audit_pass": audit_pass,
            "database_audit_reason": self.audit_details.get("reason"),
            "database_audit_rows": audit_rows,
            "error_samples": self.error_samples,
            "scenario_pass": scenario_pass,
        }

        self.cfg.report_dir.mkdir(parents=True, exist_ok=True)
        json_path = self.cfg.report_dir / f"{self.run_id}.json"
        csv_path = self.cfg.report_dir / f"{self.run_id}-latencies.csv"
        json_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")

        with csv_path.open("w", newline="", encoding="utf-8") as fp:
            writer = csv.writer(fp)
            writer.writerow(["metric", "count", "min_s", "avg_s", "p50_s", "p95_s", "p99_s", "max_s"])
            for metric, stats in latency_stats.items():
                writer.writerow([metric, stats["count"], stats["min"], stats["avg"], stats["p50"], stats["p95"], stats["p99"], stats["max"]])

        payload["report_paths"] = {"json": str(json_path), "csv": str(csv_path)}
        return payload


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Tomato Live async moving-rider simulator (localhost only)")
    parser.add_argument("--scenario", default="smoke")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=20)
    parser.add_argument("--orders", type=int, default=6)
    parser.add_argument("--riders", type=int, default=5)
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--location-interval", type=float, default=5.0)
    parser.add_argument("--poll-interval", type=float, default=2.0)
    parser.add_argument("--arrival-window", type=float, default=10.0)
    parser.add_argument("--deadline", type=float, default=35.0)
    parser.add_argument("--duplicate-concurrency", type=int, default=8)
    parser.add_argument("--sse-samples", type=int, default=1)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--report-dir", default="reports")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    cfg = SimulationConfig(
        scenario=args.scenario,
        base_url=args.base_url,
        restaurants=args.restaurants,
        customers=args.customers,
        orders=args.orders,
        riders=args.riders,
        rider_capacity=args.capacity,
        location_interval_s=args.location_interval,
        poll_interval_s=args.poll_interval,
        arrival_window_s=args.arrival_window,
        deadline_s=args.deadline,
        duplicate_concurrency=args.duplicate_concurrency,
        sse_samples=args.sse_samples,
        seed=args.seed,
        report_dir=Path(args.report_dir),
    )
    sim = TomatoSimulator(cfg)
    result = asyncio.run(sim.run())
    status = "PASS" if result["scenario_pass"] else "FAIL"
    print(f"{status} {cfg.scenario} | delivered={result['delivered']}/{result['requested_orders']} "
          f"| elapsed={result['elapsed_seconds']}s | moving_riders={result['moving_riders']} "
          f"| gps={result['location_updates']} | sse={result['sse_verified']} "
          f"| audit={result['database_audit_status']} | json={result['report_paths']['json']}")
    return 0 if result["scenario_pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
