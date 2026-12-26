# Tomato Live — Railway Production Deployment & Live Verification Guide (Phase 19)

> **Status:** Prepared locally for manual execution. No cloud services have been created, billed, or deployed by the agent.

---

## 1. Target Architecture & Initial Service Settings

Only **Spring Boot** receives public HTTPS traffic. **PostgreSQL** and **Redis** remain private inside Railway's internal `.railway.internal` network.

| Setting | Initial Value |
|---|---|
| Builder | Dockerfile (`Dockerfile` at repository root) |
| Start command | Dockerfile `ENTRYPOINT` (`-XX:MaxRAMPercentage=60.0 -Duser.timezone=UTC`) |
| Healthcheck path | `/actuator/health` (`Host: healthcheck.railway.app` allowed by Spring Security) |
| Application replicas | `1` (do not scale horizontally before adding cross-instance SSE fan-out) |
| Serverless / sleeping | Disable during judging if available on your plan |
| Restart policy | `ON_FAILURE` |
| Public networking | Spring Boot service only (never expose Postgres/Redis publicly) |

### Railway Proxy & SSE Limits (Verified via `docs.railway.com`)
- **Maximum HTTP request duration:** `15 minutes` (matches `tomato.tracking.max-lifetime: 15m`!).
- **Idle / inactivity timeout (no bytes sent):** `5 minutes` (our `heartbeat-interval: 15s` `:keep-alive` comment keeps streams alive safely).
- **HTTP/1.1 idle keep-alive between requests:** `60 seconds`.
- **Compression disabled:** `server.compression.enabled: false` + `X-Accel-Buffering: no` + `Cache-Control: no-store, no-transform` prevent response buffering.

---

## 2. Generate Production Secrets Locally (Never Commit!)

Generate a fresh 32-byte Base64 HS256 `JWT_SECRET` in PowerShell (copies straight to clipboard without printing):

```powershell
$bytes = New-Object byte[] 32
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
[Convert]::ToBase64String($bytes) | Set-Clipboard
```

- Paste directly into Railway's private `JWT_SECRET` variable.
- Never reuse `PAYMENT_WEBHOOK_SECRET` as `JWT_SECRET`.
- Never generate a random secret at startup (tokens would break across restarts).
- Configure `GEMINI_API_KEY` from Google AI Studio and verify active models via `GET https://generativelanguage.googleapis.com/v1beta/models` before setting `GEMINI_MODEL` (guide references `gemini-3.5-flash`, which `ai.google.dev` marks deprecated/auto-routed to newer Flash releases).

---

## 3. Manual Railway Setup Steps

1. Sign into Railway and verify available credits / spending limits before provisioning services.
2. Create a new Railway project.
3. Add **PostgreSQL** (persistent volume enabled; keep private).
4. Add **Redis** (keep private).
5. Add a new service from your **GitHub repository** (`OmSardar/tomato-live`) once you review, commit, and push your changes.
6. Confirm Railway detects the root `Dockerfile` builder.
7. Open App Service → **Variables** and add the keys from [`railway-variables.example.txt`](../../railway-variables.example.txt) (verify actual service names in `${{Postgres.*}}` and `${{Redis.*}}`).
   - Railway injects `PORT` automatically; `application-prod.yml` binds `0.0.0.0:${PORT:8080}`.
   - If Redis does not require `REDISUSER`, Railway defaults `${REDISUSER:default}`.
   - Set `EVAL_ENABLED=true` **only** during competition evaluation (set `false` afterwards).
8. Set **Healthcheck Path** to `/actuator/health` and ensure **1 replica**.
9. Deploy and inspect logs for: Java 21 start, `prod` profile active, HikariCP pool ready, Flyway `V1`–`V6` applied/validated, Redis connected, `DispatchWorker`/`LocationCleanup`/`TrackingHub` started, HTTP server listening on `0.0.0.0:$PORT`.
10. Generate the public HTTPS domain under App Service → **Settings → Networking**.

---

## 4. Local Pre-Deployment Build & Container Smoke Test

```powershell
# 1. Start isolated test DB/Redis (tmpfs)
$env:TOMATO_TEST_DB_PASSWORD = "<temporary-test-password>"
docker compose -f compose.phase11-test.yaml up -d --wait

# 2. Run full unit + integration suite (JDK 25 Mockito agent workaround if needed)
$env:JAVA_HOME = "C:\Program Files\Java\jdk-25"
.\mvnw.cmd -B clean verify

# 3. Package executable JAR
.\mvnw.cmd -B clean package -DskipTests

# 4. Build production Docker image
docker build -t tomato-live:phase19 .
docker image ls tomato-live:phase19
```

---

## 5. Live API, SSE & Gemini Verification (`live19.py`)

```powershell
$base = "https://<your-railway-domain>"

# Read-only health / Swagger / OpenAPI check (no synthetic orders created)
.\.venv\Scripts\python.exe .\simulator\live19.py $base --docs-only

# Full 26-step verification (requires explicit confirmation for non-localhost)
$env:PAYMENT_WEBHOOK_SECRET = "whsec_aiopen_r2_test"
.\.venv\Scripts\python.exe .\simulator\live19.py $base --confirm-remote --require-gemini
```

Manual unbuffered SSE check (never pass JWT in query string!):

```powershell
curl.exe -N `
  -H "Authorization: Bearer $customerToken" `
  -H "Accept: text/event-stream" `
  "$base/api/orders/$orderId/track"
```

Verify events arrive **incrementally** as order status and rider GPS update (not bunched together at stream end).

---

## 6. Authorized Load Testing & Private Database Audit

Only after explicit authorization, cost check, and passing `smoke`:

```powershell
# G2 (200 orders, 100 moving riders, 120s)
.\.venv\Scripts\python.exe .\simulator\simulate.py --scenario demo --base-url $base --orders 200 --riders 100 --arrival-window 95 --deadline 120 --sse-samples 3

# Evaluation (300 orders, 100 moving riders, 120s)
.\.venv\Scripts\python.exe .\simulator\simulate.py --scenario eval --base-url $base --orders 300 --riders 100 --arrival-window 95 --deadline 120 --sse-samples 3
```

*(Note: `simulate.py` intentionally enforces localhost-only URLs by default so remote load tests can never fire accidentally; review before running against any authorized remote environment.)*

Run [`simulator/audit.sql`](../../simulator/audit.sql) over a **private** authorized PostgreSQL connection (`railway connect Postgres` or private tunnel) — never expose PostgreSQL publicly.

---

## 7. Troubleshooting

| Symptom | Likely Cause & Fix |
|---|---|
| Healthcheck 502 / timeout | App not binding `0.0.0.0:$PORT`, wrong `healthcheckPath` (must be `/actuator/health`), or DB/Redis down |
| `Could not resolve placeholder 'PGHOST'` | Missing Railway Postgres reference variable (`${{Postgres.PGHOST}}`) or service name mismatch |
| Flyway validation failure | Schema tampered with manually or edited historical migration (never run `flyway clean`!) |
| Redis `WRONGPASS` / timeout | Check `REDISHOST`, `REDISPORT`, `REDISUSER`, `REDISPASSWORD`, and `REDIS_SSL` |
| Startup fails on `JWT_SECRET` | Must be Base64 decoding to at least `32` bytes (`256` bits) |
| `X-Support-Router: local` | `GEMINI_API_KEY` missing/invalid, model deprecated/404, quota `429`, or timeout |
| Container OOM killed | Adjust `-XX:MaxRAMPercentage=60.0` or increase service memory limit |

---

## 8. Post-Evaluation Cleanup

1. Set `EVAL_ENABLED=false` (disables public `POST /api/eval/actors`).
2. Rotate `JWT_SECRET`, `PAYMENT_WEBHOOK_SECRET`, and `GEMINI_API_KEY` if shared or exposed.
3. Pause or remove unused Railway services if you want to stop billing.

---

## 9. Phase 19 Walkthrough Interview Q&A

1. **Why Railway?** Simple Dockerfile deploys, managed private Postgres/Redis networking, automatic HTTPS, reference variables, and zero Kubernetes overhead for a single-developer competition deadline.
2. **Why containerize?** Guarantees identical Java 21 runtime, timezone (`UTC`), memory caps (`MaxRAMPercentage=60.0`), and exact JAR execution between local tests and cloud.
3. **What is a multi-stage Docker build?** Stage 1 (`eclipse-temurin:21-jdk`) compiles with Maven; Stage 2 (`eclipse-temurin:21-jre`) copies only `app.jar` — smaller attack surface and image size without JDK/source/Maven cache.
4. **Why non-root user (`10001:10001`)?** Limits blast radius if a runtime vulnerability occurs; app cannot overwrite system binaries or run privileged tasks.
5. **How are environment variables configured?** Externally via Railway Variables (no secrets in Git, images, or `application-prod.yml`); `application-prod.yml` binds `${PGHOST}`, `${REDISHOST}`, `${JWT_SECRET}`, etc., and fails fast if unset.
6. **Why must PostgreSQL and Redis remain private?** Prevents direct internet attacks, credential stuffing, unauthorized data reads/flushes, and public egress latency.
7. **What happens when Spring Boot restarts?** With unchanged `JWT_SECRET`, existing JWTs remain valid; PostgreSQL preserves orders/offers/assignments/jobs; Redis preserves recent rider coordinates; expired `PROCESSING` dispatch leases auto-recover.
8. **How does Flyway manage production migrations?** Runs automatically at startup (`validate-on-migrate: true`, `clean-disabled: true`, `ddl-auto: validate`), applying immutable `V1`–`V6` SQL scripts once and failing fast on drift.
9. **How are abandoned dispatch jobs recovered?** Jobs whose `claim_expires_at <= clock_timestamp()` are reclaimed via `FOR UPDATE SKIP LOCKED` with a new `claim_token`; stale workers fail fenced updates.
10. **What happens to rider positions after reconnecting?** `POST /api/riders/{id}/location` atomically re-adds the rider to `riders:geo` and `riders:last_seen` using Redis server `TIME`, immediately restoring online status.
11. **Why can reverse proxies interfere with SSE?** Buffering, gzip compression, and idle/duration timeouts delay or kill long-lived responses; mitigated via `compression.enabled: false`, `X-Accel-Buffering: no`, `Cache-Control: no-store, no-transform`, `15s` keep-alive, and `15m` max lifetime.
12. **How do you verify genuinely incremental streaming?** Record arrival timestamps per SSE frame in `live19.py` (or watch `curl.exe -N` live) while advancing order status and rider location; events should spread across time, not flush all at once on close.
13. **How do you verify real Gemini integration?** Check `X-Support-Router: gemini` and exact tool headers (`get_order_progress` / `diagnose_delay`) using `--require-gemini` or `Check-Support.ps1 -RequireGemini`.
14. **Why is HTTP 200 insufficient for AI verification?** Local fallback intentionally returns `200 OK` with `X-Support-Router: local` during provider outages, masking a broken/missing Gemini key unless headers are asserted.
15. **How did you test deployed endpoints?** Using `simulator/live19.py` (`--docs-only` first, then explicit `--confirm-remote` full 26-step run). *Status: pending user deployment.*
16. **How did you verify rider capacity?** `DispatchIT` concurrency tests + `simulator/audit.sql` checking both current `active_orders <= capacity` and historical half-open sweep-line peak load.
17. **How do local benchmarks differ from deployed benchmarks?** Local loopback lacks public TLS handshake, proxy buffering, managed-network RTT, container CPU/RAM limits, and real disk I/O.
18. **How would the architecture scale horizontally?** Stateless Spring Boot replicas sharing PG `SKIP LOCKED` dispatch + Redis GEO, Redis Pub/Sub/Streams fan-out for multi-instance SSE, PgBouncer/read replicas, and distributed rate limiting.
19. **What security risks exist in public evaluation mode?** Anyone can create synthetic actors/orders and consume DB/Redis/Gemini quota; mitigate with isolated eval DB, strict actor caps, no admin minting, rate limits, and setting `EVAL_ENABLED=false` after judging.
20. **How would you operate post-competition?** Disable `EVAL_ENABLED`, rotate secrets, add structured JSON logs/Prometheus metrics/alerts, configure automated Postgres backups, add CI/CD test gates before deploy, and add distributed rate limiting.
