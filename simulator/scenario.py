"""Predefined workload scenarios for Tomato Live Phase 18 (smoke, demo, eval)."""

from __future__ import annotations

import argparse
import asyncio
import sys
from pathlib import Path

from simulate import SimulationConfig, TomatoSimulator


SCENARIOS: dict[str, dict[str, object]] = {
    "smoke": {
        "restaurants": 3,
        "customers": 6,
        "orders": 6,
        "riders": 5,
        "rider_capacity": 2,
        "location_interval_s": 5.0,
        "poll_interval_s": 2.0,
        "arrival_window_s": 5.0,
        "deadline_s": 35.0,
        "duplicate_concurrency": 8,
        "sse_samples": 1,
    },
    "demo": {
        "restaurants": 10,
        "customers": 40,
        "orders": 200,
        "riders": 100,
        "rider_capacity": 2,
        "location_interval_s": 5.0,
        "poll_interval_s": 2.0,
        "arrival_window_s": 95.0,
        "deadline_s": 120.0,
        "duplicate_concurrency": 8,
        "sse_samples": 3,
    },
    "eval": {
        "restaurants": 10,
        "customers": 50,
        "orders": 300,
        "riders": 100,
        "rider_capacity": 2,
        "location_interval_s": 5.0,
        "poll_interval_s": 2.0,
        "arrival_window_s": 95.0,
        "deadline_s": 120.0,
        "duplicate_concurrency": 8,
        "sse_samples": 3,
    },
}


def build_config(name: str, base_url: str, seed: int, report_dir: Path) -> SimulationConfig:
    if name not in SCENARIOS:
        raise ValueError(f"Unknown scenario '{name}'. Choose from: {', '.join(SCENARIOS)}")
    params = SCENARIOS[name]
    return SimulationConfig(
        scenario=name,
        base_url=base_url,
        seed=seed,
        report_dir=report_dir,
        **params,  # type: ignore[arg-type]
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Run a predefined Tomato Live simulator scenario.")
    parser.add_argument("scenario", choices=sorted(SCENARIOS.keys()))
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--report-dir", default="reports")
    args = parser.parse_args()

    cfg = build_config(args.scenario, args.base_url, args.seed, Path(args.report_dir))
    sim = TomatoSimulator(cfg)
    result = asyncio.run(sim.run())
    status = "PASS" if result["scenario_pass"] else "FAIL"
    print(
        f"{status} {args.scenario} | created={result['created']}/{result['requested_orders']} "
        f"| assigned={result['assigned']} | delivered={result['delivered']} "
        f"| moving={result['moving_riders']} | gps={result['location_updates']} "
        f"| sse={result['sse_verified']} | max_client_load={result['max_client_load']} "
        f"| max_db_load={result['max_database_load']} | elapsed={result['elapsed_seconds']}s "
        f"| audit={result['database_audit_status']} | json={result['report_paths']['json']}"
    )
    return 0 if result["scenario_pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
