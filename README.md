# Tomato Live

A real-time food order dispatch and delivery tracking backend built with Java 21, Spring Boot, PostgreSQL and Redis.

Tomato Live supports asynchronous nearest-rider dispatch, concurrency-safe delivery assignments, signed payment webhooks, real-time order tracking and database-grounded AI customer support.

---

## Live Links & Submission Status

- **GitHub Repository:** `https://github.com/OmSardar/tomato-live` *(manual commit & push pending)*
- **Live Backend:** Pending manual Railway deployment
- **Swagger UI / OpenAPI / Health:** `<LIVE_URL>/docs` · `<LIVE_URL>/v3/api-docs` · `<LIVE_URL>/actuator/health`
- **Scorecard & Submission Package:** [docs/testing/scorecard.csv](docs/testing/scorecard.csv) · [docs/submission/final-submission.md](docs/submission/final-submission.md)

---

## Problem Statement & Core Features

Coordinate city-scale food delivery (~50,000 orders/day target; 300-order / 100-rider / 120s evaluation workload) with strict correctness guarantees:

- **M1 — Authentication & Evaluation Actors:** HS256 JWT authentication, role-based access (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), resource ownership checks, and flag-gated `POST /api/eval/actors` (`EVAL_ENABLED=false` default, never mints `ADMIN`).
- **M2 — Order Lifecycle & Idempotency:** Strict state machine (`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` / `CANCELLED`), customer-scoped SHA-256 idempotency (`Idempotency-Key`), and atomic `READY` + `dispatch_jobs` commit.
- **M3 — Rider Location Store:** Redis GEO (`riders:geo`) + server-`TIME` heartbeat ZSET (`riders:last_seen`) via atomic Lua scripts (`5s` updates, `< 60s` freshness, bounded stale cleanup).
- **M4 — Asynchronous Dispatch Engine:** Durable PostgreSQL queue (`FOR UPDATE SKIP LOCKED`, `15s` leases, `claim_token` fencing), `30s` delivery offers, soft pending-offer reservation, automatic expiry/reassignment, and single-source trigger-maintained rider capacity (`V5`).
- **M5 — Live Tracking & Dynamic ETA:** Authorized customer SSE streaming (`GET /api/orders/{id}/track`) on virtual threads with `1s` batched refresh, `15s` `:keep-alive`, `15m` cap (capped by JWT `exp`), and Haversine ETA.
- **M6 — Signed Payment Webhooks:** Raw-body HMAC-SHA256 verification (`X-Signature: t=...,v1=...`), replay tolerance (`±300s`), hardened Jackson 3 parsing, and `payment_events` PK `(provider, event_id)` deduplication.
- **M7 — Grounded AI Customer Support:** Built-in Java `HttpClient` Gemini function-calling intent router (`get_order_progress`, `diagnose_delay` only, zero args, zero RAG), pre- and post-routing ownership checks (`404`), deterministic 7-category `DelayPolicy`, local fallback, and `GET /api/admin/orders/{id}/delay`.
- **Bonus — Redis Support Rate Limiting:** Per-customer atomic Lua fixed-window limiter (`10 req / 30s`, `429 RATE_LIMITED` + `Retry-After`) strictly on `POST /api/support/ask` (`SUPPORT_RATE_LIMIT_ENABLED=true`, deliberate fail-open on Redis outage). *Route batching and surge-aware dispatch are not implemented.*

---

## Technology Stack

| Layer | Technology |
|---|---|
| Language / Runtime | Java 21 bytecode (`--release 21`), Eclipse Temurin 21 |
| Framework | Spring Boot `4.2.1` (Spring MVC, Security, OAuth2 Resource Server, Actuator, Data JPA/JDBC, Data Redis, Validation) |
| Database | PostgreSQL `17` + Flyway (`V1`–`V6` immutable migrations) |
| Geospatial / Rate Limit | Redis `7.4` (`GEO`, `ZSET`, atomic Lua scripts) |
| Real-Time / AI | `SseEmitter` + virtual threads · Google Gemini REST API (`java.net.http.HttpClient`, Jackson 3) |
| Docs / Containers / Test | Springdoc OpenAPI `3.3.0` · Multi-stage Docker (UID `10001`) · JUnit 5, MockMvc, Testcontainers · Python `asyncio`/`aiohttp` simulator |

---

## Order State Machine

```mermaid
stateDiagram-v2
    [*] --> PLACED
    PLACED --> ACCEPTED: Payment SUCCEEDED and restaurant accepts
    ACCEPTED --> READY: Restaurant marks ready (enqueues dispatch_job atomically)
    READY --> PICKED_UP: Assigned rider collects food
    PICKED_UP --> DELIVERED: Assigned rider completes delivery

    PLACED --> CANCELLED: CUSTOMER, RESTAURANT or ADMIN
    ACCEPTED --> CANCELLED: RESTAURANT or ADMIN
    READY --> CANCELLED: RESTAURANT or ADMIN

    DELIVERED --> [*]
    CANCELLED --> [*]
```

Offer acceptance assigns the rider (`delivery_assignments`) while leaving `orders.status = READY` until physical `PICKED_UP`. Repeated `DELIVERED` by the same historically assigned rider returns an idempotent no-op.

---

## Architecture & Concurrency Guarantees

- **Modular monolith** under `tech.omslabs.tomatolive`: `auth`, `customer`, `restaurant`, `rider` (`location`), `order`, `payment`, `dispatch`, `tracking`, `support`, `evaluation`, `common`, `config`.
- **Global lock order** (deadlock prevention): `orders → dispatch_jobs → delivery_offers → riders → delivery_assignments`.
- **Database invariants (`V4`–`V6`):** `uq_active_order`, `uq_pending_offer`, `uq_live_job`, `CHECK (accepted_at < expires_at)` using `clock_timestamp()` after lock acquisition, and `V5` `assignment_load` trigger owning `riders.active_orders` (`P7001` capacity guard, `P7002` consistency, `P7003` no-delete, `P7004` invalid mutation).
- **No external I/O inside DB locks:** Redis GEO checks, Gemini HTTP calls, and SSE writes execute strictly outside database transactions/locks.
- **No RAG / no arbitrary SQL / no model mutations:** Gemini selects tool intent only; Java queries PostgreSQL/Redis and renders all factual text.

---

## Key Documentation & Diagrams

| Area | Path |
|---|---|
| Requirements (`01`–`06`) | [docs/requirements/](docs/requirements/) |
| Architecture, Capacity & ADRs (`01`–`05`) | [docs/architecture/](docs/architecture/) |
| Database, Indexing & Redis (`01`–`03`) | [docs/database/](docs/database/) |
| API, Errors, Webhook, SSE & OpenAPI (`3.0.3`) | [docs/api/](docs/api/) |
| Algorithms & Concurrency (`01`–`07`) | [docs/algorithms/](docs/algorithms/) |
| Railway Deployment Guide | [docs/deployment/01-railway-deployment-guide.md](docs/deployment/01-railway-deployment-guide.md) |
| Final Evaluation Scorecard | [docs/testing/scorecard.csv](docs/testing/scorecard.csv) |
| 20-Minute Walkthrough & Mock Interview | [docs/walkthrough/20-minute-walkthrough.md](docs/walkthrough/20-minute-walkthrough.md) · [mock-interview.md](docs/walkthrough/mock-interview.md) |
| Final Submission Checklist & Runbook | [docs/submission/final-submission.md](docs/submission/final-submission.md) |
| Business, HLD, LLD, DB & Sequence Diagrams | [diagrams/](diagrams/) (`04`–`11` `.drawio` files in `diagrams/algorithms/` await manual VS Code SVG export) |

---

## Local Setup, Testing & Simulator

### 1. Start Isolated PostgreSQL 17 & Redis 7.4
```powershell
$env:TOMATO_TEST_DB_PASSWORD = "<temporary-test-password>"
docker compose -f compose.phase11-test.yaml up -d --wait
```

### 2. Environment Variables
See [.env.example](.env.example) (local) and [railway-variables.example.txt](railway-variables.example.txt) (Railway). Key names: `SPRING_PROFILES_ACTIVE`, `DB_URL`/`PG*`, `REDIS_HOST`/`REDIS*`, `JWT_SECRET`, `PAYMENT_WEBHOOK_SECRET`, `EVAL_ENABLED`, `GEMINI_API_KEY`, `GEMINI_MODEL`, `SUPPORT_RATE_LIMIT_ENABLED`, `SUPPORT_RATE_LIMIT_MAX_REQUESTS`, `SUPPORT_RATE_LIMIT_WINDOW`.

### 3. Build & Automated Tests
```powershell
.\mvnw.cmd -B clean verify
.\mvnw.cmd -B clean package -DskipTests
docker build -t tomato-live:final .
```
*(Pass `-Duser.timezone=UTC` when launching the JAR on Windows against PostgreSQL 17.)*

### 4. Python Moving-Rider Simulator (`G2`), Verifier & Bonus Rate-Limit Check
```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r .\simulator\requirements.txt

.\.venv\Scripts\python.exe .\simulator\scenario.py smoke   # 6 orders, 5 riders, 35s
.\.venv\Scripts\python.exe .\simulator\scenario.py demo    # 200 orders, 100 riders, 120s
.\.venv\Scripts\python.exe .\simulator\scenario.py eval    # 300 orders, 100 riders, 120s

.\.venv\Scripts\python.exe .\simulator\live19.py http://127.0.0.1:8080 --docs-only
.\.venv\Scripts\python.exe .\simulator\limit20.py http://127.0.0.1:8080
```
Read-only SQL integrity and historical sweep-line capacity audit: [simulator/audit.sql](simulator/audit.sql). Reports are written to gitignored `reports/`. See [simulator/README.md](simulator/README.md) for details.

---

## Current Verification & Benchmark Status

- **Local Unit / WebMvc / Packaging:** Compiled cleanly (`--release 21`, **0 warnings**), executable JAR packaged (`target/tomato-live-0.0.1-SNAPSHOT.jar`, zero secrets), static checks & secret scan clean.
- **Live Docker Integration Tests / Simulator Benchmarks / Docker Build:** **Pending Docker Desktop** (stopped in the current environment; zero fabricated metrics — isolated reference harness values are not claimed as this repository's results).
- **Live Gemini (`X-Support-Router: gemini`) & Railway HTTPS Deployment:** **Pending** user-configured `GEMINI_API_KEY`/`GEMINI_MODEL` and manual Railway deployment.

---

## Known Limitations & Future Improvements

- Approximate Haversine ETA (`20 km/h`, `1.25x`, `120s` pickup buffer) without live traffic or turn-by-turn routing.
- In-memory SSE subscriber registry (single replica; future horizontal scaling needs Redis Pub/Sub/Streams fan-out).
- No durable SSE event replay across disconnects (`1s` refresh cycle; `15m` max stream lifetime matching Railway proxy cap).
- Fixed-window Redis rate limiter allows boundary bursts, is per-customer only, and fails open during Redis outages.
- Route-compatible order batching and surge-aware dispatch are documented as future work and are **not** implemented.
- Synthetic accelerated simulator timings do not represent production traffic.
