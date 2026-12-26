"""Automated Phase 19 live API verifier for Tomato Live (local or authorized remote HTTPS).

Modes:
  --docs-only       Read-only checks for /actuator/health, /api/health, /docs, /v3/api-docs.
  (default)         Full 26-step synthetic lifecycle check (requires --confirm-remote on non-localhost URLs).
  --require-gemini  Fail if /api/support/ask uses 'local' fallback instead of 'gemini'.

Never persists JWTs, webhook secrets, or signatures. Uses PAYMENT_WEBHOOK_SECRET from env
(defaulting to the public evaluation mock secret ONLY when unset).
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.parse
import uuid
from typing import Any

import aiohttp

DEFAULT_MOCK_WEBHOOK_SECRET = "whsec_aiopen_r2_test"
MANDATORY_OPENAPI_PATHS: list[tuple[str, str]] = [
    ("get", "/api/health"),
    ("post", "/api/eval/actors"),
    ("post", "/api/orders"),
    ("get", "/api/orders/{id}"),
    ("post", "/api/orders/{id}/status"),
    ("post", "/api/payments/webhook"),
    ("post", "/api/riders/{id}/location"),
    ("get", "/api/riders/{id}/offers"),
    ("post", "/api/riders/{id}/offers/{offerId}/accept"),
    ("get", "/api/orders/{id}/track"),
    ("post", "/api/support/ask"),
    ("get", "/api/admin/orders/{id}/delay"),
]


class Verifier:
    def __init__(self, base_url: str, docs_only: bool, require_gemini: bool, confirm_remote: bool) -> None:
        parsed = urllib.parse.urlparse(base_url)
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise ValueError(f"Invalid base URL: {base_url}")
        self.base = base_url.rstrip("/")
        self.is_local = parsed.hostname in ("localhost", "127.0.0.1", "::1")
        if not docs_only and not self.is_local and not confirm_remote:
            raise ValueError(
                "Refusing mutating checks against non-localhost URL without explicit --confirm-remote approval."
            )
        self.docs_only = docs_only
        self.require_gemini = require_gemini
        self.webhook_secret = os.environ.get("PAYMENT_WEBHOOK_SECRET", DEFAULT_MOCK_WEBHOOK_SECRET)
        self.results: list[tuple[str, str, str]] = []  # (name, status, detail)

    def record(self, name: str, ok: bool, detail: str = "") -> bool:
        self.results.append((name, "PASS" if ok else "FAIL", detail))
        return ok

    def skip(self, name: str, reason: str) -> None:
        self.results.append((name, "NOT RUN", reason))

    def _sign(self, raw_body: bytes, secret: str | None = None) -> str:
        key = (secret if secret is not None else self.webhook_secret).encode("utf-8")
        ts = str(int(time.time()))
        digest = hmac.new(key, f"{ts}.".encode("utf-8") + raw_body, hashlib.sha256).hexdigest()
        return f"t={ts},v1={digest}"

    async def _req(
        self,
        session: aiohttp.ClientSession,
        method: str,
        path: str,
        *,
        token: str | None = None,
        json_body: dict[str, Any] | None = None,
        raw_body: bytes | None = None,
        extra_headers: dict[str, str] | None = None,
    ) -> tuple[int, Any, aiohttp.typedefs.LooseHeaders]:
        headers: dict[str, str] = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if extra_headers:
            headers.update(extra_headers)
        data = raw_body
        if json_body is not None:
            data = json.dumps(json_body, separators=(",", ":")).encode("utf-8")
            headers["Content-Type"] = "application/json"
        elif raw_body is not None and "Content-Type" not in headers:
            headers["Content-Type"] = "application/json"

        async with session.request(method, f"{self.base}{path}", headers=headers, data=data) as resp:
            text = await resp.text()
            parsed: Any = text
            if text:
                try:
                    parsed = json.loads(text)
                except json.JSONDecodeError:
                    pass
            return resp.status, parsed, resp.headers

    async def check_docs(self, session: aiohttp.ClientSession) -> bool:
        st, body, _ = await self._req(session, "GET", "/actuator/health")
        ok1 = self.record("01 Actuator health", st == 200 and isinstance(body, dict) and body.get("status") == "UP", f"HTTP {st}")

        st_api, body_api, _ = await self._req(session, "GET", "/api/health")
        ok1b = self.record("01b API health", st_api == 200 and isinstance(body_api, dict) and body_api.get("status") == "UP", f"HTTP {st_api}")

        st_docs, _, _ = await self._req(session, "GET", "/docs")
        ok2 = self.record("02 Swagger availability", st_docs in (200, 302), f"HTTP {st_docs}")

        st_spec, spec, _ = await self._req(session, "GET", "/v3/api-docs")
        ok3 = False
        detail = f"HTTP {st_spec}"
        if st_spec == 200 and isinstance(spec, dict) and "paths" in spec:
            paths = spec["paths"]
            missing = [f"{m.upper()} {p}" for m, p in MANDATORY_OPENAPI_PATHS if p not in paths or m not in paths[p]]
            schemes = spec.get("components", {}).get("securitySchemes", {})
            has_bearer = "bearerAuth" in schemes
            has_webhook = "webhookSignature" in schemes
            track_ok = "text/event-stream" in json.dumps(paths.get("/api/orders/{id}/track", {}).get("get", {}).get("responses", {}))
            if not missing and has_bearer and has_webhook and track_ok:
                ok3 = True
                detail = f"{len(paths)} paths, bearerAuth+webhookSignature+SSE verified"
            else:
                detail = f"missing={missing} bearer={has_bearer} webhook={has_webhook} sse={track_ok}"
        self.record("03 OpenAPI specification", ok3, detail)
        return ok1 and ok1b and ok2 and ok3

    async def _track_sse(self, session: aiohttp.ClientSession, order_id: str, token: str) -> dict[str, Any]:
        info: dict[str, Any] = {"events": [], "etas": [], "timestamps": [], "terminal": False, "closed": False, "error": None}
        timeout = aiohttp.ClientTimeout(total=45)
        headers = {"Authorization": f"Bearer {token}", "Accept": "text/event-stream"}
        try:
            async with session.get(f"{self.base}/api/orders/{order_id}/track", headers=headers, timeout=timeout) as resp:
                if resp.status != 200:
                    info["error"] = f"HTTP {resp.status}"
                    return info
                cur_event: str | None = None
                data_lines: list[str] = []
                async for raw in resp.content:
                    line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
                    if line.startswith(":"):
                        continue
                    if line.startswith("event:"):
                        cur_event = line[6:].strip()
                    elif line.startswith("data:"):
                        data_lines.append(line[5:].strip())
                    elif line == "" and data_lines:
                        evt = cur_event or "message"
                        payload = json.loads("\n".join(data_lines))
                        data_lines.clear()
                        info["events"].append(evt)
                        info["timestamps"].append(time.perf_counter())
                        if isinstance(payload.get("eta_seconds"), int):
                            info["etas"].append(payload["eta_seconds"])
                        if payload.get("status") == "DELIVERED":
                            info["terminal"] = True
                        cur_event = None
                info["closed"] = True
        except Exception as ex:  # pragma: no cover - defensive stream capture
            info["error"] = type(ex).__name__
        return info

    async def run(self) -> int:
        timeout = aiohttp.ClientTimeout(total=15)
        async with aiohttp.ClientSession(timeout=timeout) as session:
            await self.check_docs(session)
            if self.docs_only:
                for label in [
                    "04 Evaluation actor generation", "05 Missing JWT rejection", "06 Incorrect role rejection",
                    "07 Order creation", "08 Idempotency", "09 Customer ownership", "10 Unpaid order rejection",
                    "11 Forged webhook rejection", "12 Valid payment", "13 Payment replay", "14 Restaurant acceptance",
                    "15 AI progress tool", "16 AI delay tool", "17 Rider location ingestion", "18 Asynchronous dispatch",
                    "19 Offer acceptance", "20 Duplicate acceptance rejection", "21 Pickup", "22 SSE subscription",
                    "23 Rider movement", "24 ETA recalculation", "25 Delivery", "26 Terminal tracking event",
                ]:
                    self.skip(label, "docs-only mode")
                return self._print_summary()

            # 04: Evaluation actors
            st, actors, _ = await self._req(
                session, "POST", "/api/eval/actors",
                json_body={"riders": 3, "restaurants": 1, "customers": 2, "near": {"lat": 22.5726, "lng": 88.3639}, "rider_capacity": 2},
            )
            if not self.record("04 Evaluation actor generation", st == 200 and isinstance(actors, dict), f"HTTP {st}"):
                return self._print_summary()

            c1, c2 = actors["customers"][0], actors["customers"][1]
            rest = actors["restaurants"][0]
            riders = actors["riders"]

            # 05 & 06: Missing JWT & wrong role rejection
            st_nojwt, _, _ = await self._req(session, "POST", "/api/orders", json_body={})
            self.record("05 Missing JWT rejection", st_nojwt == 401, f"HTTP {st_nojwt}")
            st_role, _, _ = await self._req(
                session, "POST", "/api/orders", token=riders[0]["token"],
                json_body={"restaurant_id": rest["id"], "items": [{"name": "Test", "quantity": 1, "unit_price": 100}], "delivery_location": {"lat": 22.58, "lng": 88.37}},
                extra_headers={"Idempotency-Key": f"role-{uuid.uuid4()}"},
            )
            self.record("06 Incorrect role rejection", st_role == 403, f"HTTP {st_role}")

            # 07 & 08: Order creation & idempotent replay
            idem = f"live19-{uuid.uuid4()}"
            order_req = {
                "restaurant_id": rest["id"],
                "items": [{"name": "Masala Dosa", "quantity": 2, "unit_price": 15000}],
                "delivery_location": {"lat": 22.5800, "lng": 88.3700},
            }
            st_o1, o1, _ = await self._req(session, "POST", "/api/orders", token=c1["token"], json_body=order_req, extra_headers={"Idempotency-Key": idem})
            if not self.record("07 Order creation", st_o1 == 201 and isinstance(o1, dict), f"HTTP {st_o1}"):
                return self._print_summary()
            order_id = o1["id"]

            st_o2, o2, _ = await self._req(session, "POST", "/api/orders", token=c1["token"], json_body=order_req, extra_headers={"Idempotency-Key": idem})
            self.record("08 Idempotency", st_o2 == 201 and isinstance(o2, dict) and o2.get("id") == order_id, f"HTTP {st_o2}")

            # 09: Customer ownership
            st_own, _, _ = await self._req(session, "GET", f"/api/orders/{order_id}", token=c2["token"])
            self.record("09 Customer ownership", st_own == 403, f"HTTP {st_own}")

            # 10: Unpaid acceptance rejection
            st_unpaid, _, _ = await self._req(session, "POST", f"/api/orders/{order_id}/status", token=rest["token"], json_body={"status": "ACCEPTED"})
            self.record("10 Unpaid order rejection", st_unpaid == 409, f"HTTP {st_unpaid}")

            # 11, 12, 13: Forged webhook, valid webhook, replay
            raw_wh = json.dumps(
                {"id": f"evt_live19_{uuid.uuid4().hex[:12]}", "type": "payment.succeeded", "data": {"order_id": order_id, "amount": 30000}},
                separators=(",", ":"),
            ).encode("utf-8")
            st_badwh, _, _ = await self._req(session, "POST", "/api/payments/webhook", raw_body=raw_wh, extra_headers={"X-Signature": self._sign(raw_wh, "wrong-secret")})
            self.record("11 Forged webhook rejection", st_badwh == 401, f"HTTP {st_badwh}")

            sig_hdr = self._sign(raw_wh)
            st_wh, wh, _ = await self._req(session, "POST", "/api/payments/webhook", raw_body=raw_wh, extra_headers={"X-Signature": sig_hdr})
            self.record("12 Valid payment", st_wh == 200 and isinstance(wh, dict) and wh.get("payment_status") == "SUCCEEDED", f"HTTP {st_wh}")

            st_rep, wh_rep, _ = await self._req(session, "POST", "/api/payments/webhook", raw_body=raw_wh, extra_headers={"X-Signature": sig_hdr})
            self.record("13 Payment replay", st_rep == 200 and isinstance(wh_rep, dict) and wh_rep.get("payment_status") == "SUCCEEDED", f"HTTP {st_rep}")

            # 14: Restaurant acceptance
            st_acc, _, _ = await self._req(session, "POST", f"/api/orders/{order_id}/status", token=rest["token"], json_body={"status": "ACCEPTED"})
            self.record("14 Restaurant acceptance", st_acc == 200, f"HTTP {st_acc}")

            # 15 & 16: AI support progress & delay tools
            st_p, p_body, p_hdrs = await self._req(session, "POST", "/api/support/ask", token=c1["token"], json_body={"order_id": order_id, "question": "Where is my order?"})
            p_router = p_hdrs.get("X-Support-Router", "")
            p_tool = p_hdrs.get("X-Support-Tool", "")
            ok_p = st_p == 200 and p_tool == "get_order_progress" and (not self.require_gemini or p_router == "gemini")
            self.record("15 AI progress tool", ok_p, f"HTTP {st_p} router={p_router} tool={p_tool}")

            st_d, d_body, d_hdrs = await self._req(session, "POST", "/api/support/ask", token=c1["token"], json_body={"order_id": order_id, "question": "Why is my order late?"})
            d_router = d_hdrs.get("X-Support-Router", "")
            d_tool = d_hdrs.get("X-Support-Tool", "")
            ok_d = st_d == 200 and d_tool == "diagnose_delay" and (not self.require_gemini or d_router == "gemini")
            self.record("16 AI delay tool", ok_d, f"HTTP {st_d} router={d_router} tool={d_tool}")

            # 17: Rider location ingestion
            st_loc, _, _ = await self._req(session, "POST", f"/api/riders/{riders[0]['id']}/location", token=riders[0]["token"], json_body={"lat": 22.5726, "lng": 88.3639})
            self.record("17 Rider location ingestion", st_loc == 200, f"HTTP {st_loc}")

            # 22 (open SSE before READY so full transition stream is captured)
            sse_task = asyncio.create_task(self._track_sse(session, order_id, c1["token"]))
            await asyncio.sleep(0.5)

            # 18: READY -> async dispatch polling
            t_ready = time.perf_counter()
            st_rdy, _, _ = await self._req(session, "POST", f"/api/orders/{order_id}/status", token=rest["token"], json_body={"status": "READY"})
            assigned_rider: dict[str, Any] | None = None
            offer_id: str | None = None
            for _ in range(30):
                if st_rdy != 200:
                    break
                for r in riders:
                    sr, offers_body, _ = await self._req(session, "GET", f"/api/riders/{r['id']}/offers", token=r["token"])
                    if sr == 200 and isinstance(offers_body, dict):
                        for off in offers_body.get("offers", []):
                            if off.get("order_id") == order_id:
                                assigned_rider = r
                                offer_id = off["offer_id"]
                                break
                    if offer_id:
                        break
                if offer_id:
                    break
                await asyncio.sleep(0.5)
            dispatch_ms = int((time.perf_counter() - t_ready) * 1000)
            if not self.record("18 Asynchronous dispatch", offer_id is not None, f"offer_found={offer_id is not None} wait={dispatch_ms}ms"):
                sse_task.cancel()
                return self._print_summary()

            # 19 & 20: Accept & duplicate accept conflict (2 concurrent calls)
            assert assigned_rider is not None and offer_id is not None
            r1, r2 = await asyncio.gather(
                self._req(session, "POST", f"/api/riders/{assigned_rider['id']}/offers/{offer_id}/accept", token=assigned_rider["token"]),
                self._req(session, "POST", f"/api/riders/{assigned_rider['id']}/offers/{offer_id}/accept", token=assigned_rider["token"]),
            )
            codes = sorted([r1[0], r2[0]])
            self.record("19 Offer acceptance", 200 in codes, f"codes={codes}")
            self.record("20 Duplicate acceptance rejection", codes == [200, 409], f"codes={codes}")

            # 21: Pickup
            st_pick, _, _ = await self._req(session, "POST", f"/api/orders/{order_id}/status", token=assigned_rider["token"], json_body={"status": "PICKED_UP"})
            self.record("21 Pickup", st_pick == 200, f"HTTP {st_pick}")

            # 23 & 24: Rider movement (far -> near) + ETA recalculation
            st_m1, _, _ = await self._req(session, "POST", f"/api/riders/{assigned_rider['id']}/location", token=assigned_rider["token"], json_body={"lat": 22.5650, "lng": 88.3550})
            await asyncio.sleep(1.5)
            st_m2, _, _ = await self._req(session, "POST", f"/api/riders/{assigned_rider['id']}/location", token=assigned_rider["token"], json_body={"lat": 22.5790, "lng": 88.3690})
            await asyncio.sleep(1.5)
            self.record("23 Rider movement", st_m1 == 200 and st_m2 == 200, f"far={st_m1} near={st_m2}")

            # 25: Delivery
            st_del, _, _ = await self._req(session, "POST", f"/api/orders/{order_id}/status", token=assigned_rider["token"], json_body={"status": "DELIVERED"})
            self.record("25 Delivery", st_del == 200, f"HTTP {st_del}")

            # 22, 24, 26: Inspect SSE stream results
            sse = await sse_task
            events = set(sse["events"])
            spread_s = (max(sse["timestamps"]) - min(sse["timestamps"])) if len(sse["timestamps"]) >= 2 else 0.0
            self.record("22 SSE subscription", "snapshot" in events and "status" in events and sse["closed"], f"events={sorted(events)} spread={spread_s:.2f}s err={sse['error']}")
            eta_vals = sse["etas"]
            eta_changed = len(set(eta_vals)) >= 2 and 0 in eta_vals
            self.record("24 ETA recalculation", eta_changed, f"etas={eta_vals}")
            self.record("26 Terminal tracking event", sse["terminal"] and sse["closed"], f"terminal={sse['terminal']} closed={sse['closed']}")

        return self._print_summary()

    def _print_summary(self) -> int:
        failed = 0
        for name, status, detail in self.results:
            if status == "FAIL":
                failed += 1
            suffix = f" ({detail})" if detail else ""
            print(f"[{status:7s}] {name}{suffix}")
        print(f"Summary: {sum(1 for _, s, _ in self.results if s == 'PASS')} PASS, "
              f"{failed} FAIL, {sum(1 for _, s, _ in self.results if s == 'NOT RUN')} NOT RUN")
        return 1 if failed > 0 else 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Tomato Live Phase 19 live API verifier.")
    parser.add_argument("base_url", help="Target backend base URL (e.g. http://127.0.0.1:8080 or https://<domain>)")
    parser.add_argument("--docs-only", action="store_true", help="Read-only health/Swagger/OpenAPI checks only")
    parser.add_argument("--require-gemini", action="store_true", help="Fail if support falls back to local router")
    parser.add_argument("--confirm-remote", action="store_true", help="Explicitly allow synthetic test writes to a non-localhost URL")
    args = parser.parse_args()

    verifier = Verifier(args.base_url, args.docs_only, args.require_gemini, args.confirm_remote)
    return asyncio.run(verifier.run())


if __name__ == "__main__":
    sys.exit(main())
