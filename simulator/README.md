# Tomato Live — External Moving-Rider Simulator (Phase 18 / G2)

Asynchronous Python (`asyncio` + `aiohttp`) load and lifecycle simulator exercising the **real local Spring Boot HTTP API**. Never writes directly to PostgreSQL or Redis and refuses non-localhost URLs.

## Prerequisites & Setup

```powershell
py -3.12 -m venv .venv   # or: python -m venv .venv (Python 3.13.7 verified locally)
.\.venv\Scripts\python.exe -m pip install -r .\simulator\requirements.txt
```

`requirements.txt` pins `aiohttp==3.14.5` (verify compatibility with the installed Python version during install; adjust and re-pin if unavailable).

## Environment Variables

| Variable | Purpose | Default |
|---|---|---|
| `PAYMENT_WEBHOOK_SECRET` | Test-only HMAC-SHA256 secret matching backend | `whsec_aiopen_r2_test` (eval mock only) |
| `TOMATO_AUDIT_DB_URL` | Optional PostgreSQL URI for automatic read-only `audit.sql` via `psql` | Unset (`SKIPPED`) |
| `TOMATO_AUDIT_DOCKER_CONTAINER` | Alternative: Docker container name for `docker exec psql` audit | Unset (`SKIPPED`) |
| `TOMATO_TEST_DB_USER` / `TOMATO_TEST_DB_NAME` | Used with `TOMATO_AUDIT_DOCKER_CONTAINER` | `tomato_test` / `tomato_live_test` |

## Isolated Test Infrastructure & Backend Startup

```powershell
$env:TOMATO_TEST_DB_PASSWORD = "<temporary-test-password>"
docker compose -f compose.phase11-test.yaml up -d --wait
docker compose -f compose.phase11-test.yaml ps

$env:DB_URL = "jdbc:postgresql://127.0.0.1:55432/tomato_live_test"
$env:DB_USERNAME = "tomato_test"
$env:TOMATO_DB_PASSWORD = $env:TOMATO_TEST_DB_PASSWORD
$env:REDIS_HOST = "127.0.0.1"
$env:REDIS_PORT = "56379"
$env:JWT_SECRET = "<base64-32-byte-random-temp-secret>"
$env:PAYMENT_WEBHOOK_SECRET = "whsec_aiopen_r2_test"
$env:EVAL_ENABLED = "true"
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.jvmArguments=-Duser.timezone=UTC"
```

## Scenarios (`scenario.py`)

| Scenario | Orders | Riders | Arrival Window | Deadline | SSE Samples |
|---|---:|---:|---:|---:|---:|
| `smoke` | 6 | 5 | 5 s | 35 s | 1 |
| `demo` (`G2`) | 200 | 100 | 95 s | 120 s | 3 |
| `eval` | 300 | 100 | 95 s | 120 s | 3 |

```powershell
.\.venv\Scripts\python.exe .\simulator\scenario.py smoke
.\.venv\Scripts\python.exe .\simulator\scenario.py demo
.\.venv\Scripts\python.exe .\simulator\scenario.py eval
```

Use a fresh disposable database/Redis between runs (or stop/restart `compose.phase11-test.yaml`, which uses `tmpfs`!) so previous riders never distort results.

## Expected Duplicate Conflicts vs Failures

- **Duplicate payment webhook (8× identical signed event):** Per Phase 08/13 contract, identical replays return **`200 OK` idempotent ack** (`1` DB transition, `1` `payment_events` row). Conflicting payload reuse returns **`409 DUPLICATE_PAYMENT_EVENT`**.
- **Duplicate offer acceptance (8× concurrent):** Expect `1 × 200 OK` and `7 × 409 Conflict` (`expected_conflicts`).
- Unexpected `4xx`, `5xx`, timeouts, network errors, and failed lifecycles are counted separately under `unexpected_failures`.

## Database Integrity & Historical Capacity Audit (`audit.sql`)

Checks 16 critical invariants (current AND historical half-open `[assigned_at, ended_at)` sweep-line peak loads where `end` sorts before `start` at equal timestamps) plus global `max_database_load`. Reports store `database_audit_pass: null` (`SKIPPED`) whenever `psql`/Docker is unavailable — never faking `true`.

## Reports & Limitations

- JSON (`reports/<run_id>.json`) and CSV (`reports/<run_id>-latencies.csv`) contain zero JWTs or secrets.
- Percentiles use nearest-rank (`ceil(p * n)`).
- Dispatch latency measures `READY` HTTP start → rider offer acceptance `200 OK` (includes worker scheduling, discovery, polling, and accept transaction).
- Movement is accelerated synthetic GPS progression (`3` steps × `0.8s` on pickup delivery leg, plus continuous `5s` moving pings ≈ `20 req/s` for 100 riders).
- Local reference numbers cited in the Phase 18 spec (`200`/`300` delivered, `~2.01s` dispatch P95, `~111.4s` runtime) come from an isolated reference harness — **not** this repository's unrun live benchmark.

## Cleanup

Stop the simulator with `Ctrl+C` (cancels all `asyncio` tasks cleanly), stop Spring Boot, and tear down disposable test containers only:

```powershell
docker compose -f compose.phase11-test.yaml down
```
