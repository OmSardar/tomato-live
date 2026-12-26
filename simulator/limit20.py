"""Phase 20 bonus verification script for Redis support rate limiting (POST /api/support/ask).

Uses an unknown order UUID so admitted requests return HTTP 404 after ownership check
without invoking Gemini (saving external AI quota), while rate-limited requests return
HTTP 429 + Retry-After before ownership/provider execution.

Refuses non-localhost URLs unless --confirm-remote is explicitly supplied.
"""

from __future__ import annotations

import argparse
import asyncio
import sys
import urllib.parse
import uuid

import aiohttp


async def post_ask(session: aiohttp.ClientSession, base: str, token: str, order_id: str) -> tuple[int, str | None]:
    headers = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    body = {"order_id": order_id, "question": "Where is my order?"}
    async with session.post(f"{base}/api/support/ask", headers=headers, json=body) as resp:
        return resp.status, resp.headers.get("Retry-After")


async def run(base_url: str, window_seconds: float, confirm_remote: bool) -> int:
    parsed = urllib.parse.urlparse(base_url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError(f"Invalid URL: {base_url}")
    if parsed.hostname not in ("localhost", "127.0.0.1", "::1") and not confirm_remote:
        raise ValueError("Refusing non-localhost target without explicit --confirm-remote flag.")
    base = base_url.rstrip("/")

    timeout = aiohttp.ClientTimeout(total=15)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.post(
            f"{base}/api/eval/actors",
            json={"riders": 0, "restaurants": 0, "customers": 2, "near": {"lat": 22.5726, "lng": 88.3639}, "rider_capacity": 2},
        ) as resp:
            if resp.status != 200:
                print(f"FAIL actor provisioning returned HTTP {resp.status}")
                return 1
            actors = await resp.json()

        cust_a = actors["customers"][0]["token"]
        cust_b = actors["customers"][1]["token"]
        missing_order = str(uuid.uuid4())

        # 12 concurrent requests from customer A -> expect 10 admitted (404) & 2 limited (429)
        results = await asyncio.gather(*(post_ask(session, base, cust_a, missing_order) for _ in range(12)))
        admitted = [r for r in results if r[0] == 404]
        limited = [r for r in results if r[0] == 429]
        retry_ok = all(r[1] is not None and r[1].isdigit() and 1 <= int(r[1]) <= int(window_seconds) + 1 for r in limited)
        print(f"Customer A burst (12): admitted(404)={len(admitted)} limited(429)={len(limited)} retry_after_ok={retry_ok}")
        if len(admitted) != 10 or len(limited) != 2 or not retry_ok:
            print(f"FAIL unexpected burst results: {results}")
            return 1

        # Customer B must remain unaffected
        b_status, _ = await post_ask(session, base, cust_b, missing_order)
        print(f"Customer B unaffected: HTTP {b_status}")
        if b_status != 404:
            print("FAIL customer B was affected by customer A rate limit")
            return 1

        # Wait for fixed window to expire, then verify customer A succeeds again
        print(f"Waiting {window_seconds + 1.0:.1f}s for window expiry...")
        await asyncio.sleep(window_seconds + 1.0)
        after_status, _ = await post_ask(session, base, cust_a, missing_order)
        print(f"Customer A post-expiry: HTTP {after_status}")
        if after_status != 404:
            print("FAIL customer A remained rate-limited after window expiry")
            return 1

    print("PASS limit20")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify Redis rate limiting on POST /api/support/ask.")
    parser.add_argument("base_url", help="Target backend URL (e.g. http://127.0.0.1:8080)")
    parser.add_argument("--window-seconds", type=float, default=30.0, help="Configured fixed window seconds")
    parser.add_argument("--confirm-remote", action="store_true", help="Allow testing against non-localhost URL")
    args = parser.parse_args()
    return asyncio.run(run(args.base_url, args.window_seconds, args.confirm_remote))


if __name__ == "__main__":
    sys.exit(main())
