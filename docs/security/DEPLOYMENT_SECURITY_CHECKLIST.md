# Tomato Live — Deployment Security Checklist

## Pre-Deployment (Local Verification)
- [ ] `.\mvnw.cmd -B clean verify` passes (all unit, WebMvc, integration, and security regression tests green)
- [ ] `.\mvnw.cmd -B clean package -DskipTests` produces `target/tomato-live-0.0.1-SNAPSHOT.jar`
- [ ] `docker build -t tomato-live:hardened .` succeeds
- [ ] `docker image inspect` confirms non-root `User=10001:10001`, `-Duser.timezone=UTC`, `-XX:MaxRAMPercentage=60.0`, no secrets in `Env`
- [ ] `gitleaks git --redact=100 .` returns `0` findings
- [ ] `gitleaks dir --redact=100 .` returns only Git-ignored local `.env` (never committed, never in Docker image)
- [ ] Local isolated Docker smoke test verified (health, auth, orders, webhook, dispatch, SSE, rate limit)

## Railway Service Configuration (Manual Owner Review)
- [ ] `SPRING_PROFILES_ACTIVE=prod`
- [ ] `JWT_SECRET` is a unique CSPRNG 32+ byte Base64 string (never reused across environments or with webhook secret)
- [ ] `PAYMENT_WEBHOOK_SECRET` set to competition mock secret **only** on eval deployment (distinct private secret for any non-eval prod instance)
- [ ] `GEMINI_API_KEY` stored only in Railway Variables; `GEMINI_BASE_URL` remains `https://generativelanguage.googleapis.com`
- [ ] `GEMINI_MODEL` remains `gemini-3.1-flash-lite` (confirmed working deployment model)
- [ ] PostgreSQL and Redis have **no public networking** (private `.railway.internal` only)
- [ ] Redis `REDISPASSWORD` set and verified
- [ ] PostgreSQL backups enabled (Railway volume snapshots / PITR per plan)
- [ ] Application replicas = `1` (required until cross-instance SSE fan-out is implemented)
- [ ] Healthcheck path = `/actuator/health` (`show-details: never` in `prod`)
- [ ] Confirm whether `*.up.railway.app` direct domain should be removed after custom domain HTTPS verification

## Post-Deployment Verification (Requires Explicit Approval)
- [ ] `.\.venv\Scripts\python.exe .\simulator\live19.py https://tomato-live.omslabs.tech --docs-only` passes
- [ ] Verify HTTP security headers (`X-Content-Type-Options`, `X-Frame-Options`, `Referrer-Policy`, `Permissions-Policy`, `Content-Security-Policy`, `Cross-Origin-Resource-Policy`, `Strict-Transport-Security`) on `/api/health` and `/docs`
- [ ] Verify Swagger UI renders properly at `https://tomato-live.omslabs.tech/docs` under new CSP
- [ ] With explicit approval, run `live19.py https://tomato-live.omslabs.tech --confirm-remote --require-gemini` and confirm **27 PASS, 0 FAIL, 0 NOT RUN** (note: script records 01, 01b, 02..26 = 27 checks!)

## Post-Competition Lockdown
- [ ] Set `EVAL_ENABLED=false` (disables `POST /api/eval/actors`)
- [ ] Rotate `JWT_SECRET`, `PAYMENT_WEBHOOK_SECRET`, and `GEMINI_API_KEY`
- [ ] Separate Flyway migration DB role from DML-only runtime application DB role
- [ ] Pin `Dockerfile` base images to verified multi-arch SHA-256 digests and enable automated Trivy / Dependabot CI gates
