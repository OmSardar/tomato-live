# Tomato Live — Final Competition Submission Package

> **Deadline:** **27 December 2026, 11:59 PM IST**
> **Important:** Pending links below must be filled in manually **after** you push to GitHub, deploy to Railway, and verify live endpoints. Do **not** submit unverified URLs or secrets.

---

## 1. Submission Table

| Field | Value |
|---|---|
| Project name | Tomato Live |
| Category | Software Engineer — Backend |
| GitHub repository | `https://github.com/OmSardar/tomato-live` *(verify public visibility after manual push)* |
| Live backend | `<PENDING_RAILWAY_HTTPS_URL>` |
| API documentation (Swagger) | `<PENDING_RAILWAY_HTTPS_URL>/docs` |
| OpenAPI JSON | `<PENDING_RAILWAY_HTTPS_URL>/v3/api-docs` |
| Health endpoint | `<PENDING_RAILWAY_HTTPS_URL>/actuator/health` |
| Backend | Java 21, Spring Boot `4.2.1` |
| Database | PostgreSQL `17` (`V1`–`V6` Flyway migrations) |
| Location storage | Redis `7.4` GEO + Lua freshness |
| Dispatch | Durable PostgreSQL queue (`FOR UPDATE SKIP LOCKED`, leases, claim tokens, `30s` offers) |
| Realtime tracking | Server-Sent Events (`SseEmitter`, virtual threads, Haversine ETA) |
| AI integration | Gemini function calling (2 zero-arg read-only tools + deterministic Java answers; *live key check pending*) |
| Containerization | Multi-stage non-root Docker (`10001:10001`) |
| Bonus | Redis Lua fixed-window rate limiting on `POST /api/support/ask` (`10 / 30s`, fail-open; *live Redis IT pending*) |

---

## 2. Final Project Description (Copy-Ready)

> Tomato Live is a real-time food delivery backend built using Java 21, Spring Boot, PostgreSQL and Redis.
>
> It supports JWT authentication, idempotent order creation, signed payment webhooks, asynchronous nearest-rider dispatch, concurrency-safe delivery assignments and live order tracking through Server-Sent Events.
>
> The system includes dynamic ETA calculation, database-grounded AI customer support, operational delay classification, Redis-based per-customer support rate limiting, concurrency integration tests and a moving-rider load simulator.

*(Remove the Redis rate-limiting phrase only if you disable `SUPPORT_RATE_LIMIT_ENABLED` or skip verifying it on the deployed instance.)*

---

## 3. Manual Pre-Submission Checklist

### GitHub
- [ ] Review all uncommitted changes (`git status`, `git diff`).
- [ ] Confirm zero secrets, `.env` files, private keys, or real tokens exist in tracked/staged files.
- [ ] Stage, commit, and push manually.
- [ ] Confirm repository is public and opens cleanly in an incognito window.

### Railway
- [ ] Deploy the committed revision with root `Dockerfile` (`1` replica, `healthcheckPath=/actuator/health`).
- [ ] Verify private **PostgreSQL** and private **Redis** services (no public ports).
- [ ] Verify `SPRING_PROFILES_ACTIVE=prod`, `EVAL_ENABLED=true`, `JWT_SECRET`, `PAYMENT_WEBHOOK_SECRET`, `GEMINI_API_KEY`, `GEMINI_MODEL`, `SUPPORT_RATE_LIMIT_ENABLED=true`.
- [ ] Confirm Flyway `V1`–`V6` migrated cleanly in startup logs.
- [ ] Confirm public HTTPS URL and keep service awake/funded through judging.

### Live API Verification
- [ ] `curl.exe -fsS "$base/actuator/health"` returns `{"status":"UP"}`.
- [ ] `.\.venv\Scripts\python.exe .\simulator\live19.py $base --docs-only` passes.
- [ ] `.\.venv\Scripts\python.exe .\simulator\live19.py $base --confirm-remote --require-gemini` passes (confirms `X-Support-Router: gemini`, incremental SSE, ETA decrease + `0` on delivery).
- [ ] `.\.venv\Scripts\python.exe .\simulator\limit20.py $base --confirm-remote` passes (`10 × 404`, `2 × 429`, customer B unaffected, post-expiry success).
- [ ] Optional authorized load test: `smoke` → `demo` (`200`/`100`) → `eval` (`300`/`100`) + private `simulator/audit.sql`.

### Competition Portal
- [ ] Confirm public GitHub URL and live HTTPS URL.
- [ ] Submit manually before **27 December 2026, 11:59 PM IST**.
- [ ] Save submission confirmation and re-open links after submission.

---

## 4. Operational Incident Runbook (During Judging)

| Incident | Safe Action (No Destructive Cleanup!) |
|---|---|
| Spring Boot restart | Existing JWTs remain valid; PG retains state; expired `PROCESSING` dispatch leases auto-recover. Verify `/actuator/health` returns `UP`. |
| PostgreSQL unavailable | Check Railway DB status/private DNS (`PGHOST`). Never run `flyway clean` or drop volumes. API returns `503` cleanly without corrupting state. |
| Redis unavailable | Locations/dispatch discovery temporarily retry (`REDIS_UNAVAILABLE`); tracking closes streams cleanly; rate limiter fails open (`Semaphore(8)` still guards Gemini). Restore Redis and riders auto-recover on next GPS ping. |
| Gemini quota exhausted / `404` model | Support automatically falls back to `X-Support-Router: local` with real PG/Redis facts. Check `GEMINI_MODEL` / quota without printing the key. |
| SSE disconnects | Expected at `15m` Railway proxy cap or token expiry; clients reconnect to `GET /api/orders/{id}/track` for a fresh `snapshot`. |
| Dispatch jobs stay `PENDING` | Check `last_error` (`NO_AVAILABLE_RIDER`, `REDIS_UNAVAILABLE`, `CANDIDATE_UNAVAILABLE`) via private DB read-only query and confirm riders are sending fresh `< 60s` heartbeats. |
| Bonus rate limiter causes trouble | Set `SUPPORT_RATE_LIMIT_ENABLED=false` and redeploy — zero code changes required. |

---

## 5. Honest Known Limitations

- **ETA approximation:** Haversine straight-line distance × `1.25` road factor at `20 km/h` + `120s` pickup buffer — no live traffic or turn-by-turn routing.
- **No durable SSE replay:** Streams deliver latest current state on connect/reconnect (`1s` refresh cycle), not every historical intermediate transition.
- **Single-replica initial deployment:** `TrackingHub` subscriber registry is in-memory; horizontal scaling requires Redis Pub/Sub/Streams fan-out.
- **External AI dependency:** Real Gemini routing requires a valid `GEMINI_API_KEY` and active `GEMINI_MODEL` (local fallback keeps the endpoint `200` with verified DB facts).
- **Fixed-window rate limiting:** Permits bursts across window edges, tracks per customer (not global/IP), and fails open when Redis is down.
- **Unimplemented bonuses:** Route-compatible two-order batching and surge-aware dispatch are **not implemented** (`capacity = 2` alone is not route batching).
- **Synthetic simulation:** Accelerated movement (`3 × 0.8s`) differs from real road travel; local/reference runs do not prove production capacity.
