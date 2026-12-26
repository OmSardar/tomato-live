# Tomato Live — Comprehensive Backend Security Audit

- **Target:** `tomato-live` (commit `603fb6b` + local working-tree security hardening)
- **Public URL (not actively probed):** `https://tomato-live.omslabs.tech` (Swagger: `/docs`)
- **Stack:** Java 21 bytecode (`--release 21`, Docker `eclipse-temurin:21-jre`), Spring Boot `4.2.1`, Spring Security `7.2.1`, PostgreSQL `17`, Redis `7.4`, Flyway `12.11.0`, HS256 JWT, SSE, Gemini API (`gemini-3.1-flash-lite` in deployment)
- **Methodology:** Defensive source-first audit aligned with OWASP Top 10, OWASP API Security Top 10 (2023), OWASP LLM Top 10, OWASP ASVS, and CWE. Active verification executed **strictly locally** against isolated Testcontainers and ephemeral Docker containers — zero traffic sent to the deployed domain.
- **Standards & Scope Caveat:** No security audit guarantees zero vulnerabilities. Scanners `trivy`, `grype`, `semgrep`, `osv-scanner`, `codeql`, `dependency-check`, `syft`, and `cdxgen` were not installed locally, and Railway/Cloudflare dashboard settings lie outside source control. See [`DEPENDENCY_SECURITY_REPORT.md`](DEPENDENCY_SECURITY_REPORT.md) and [`RESIDUAL_RISKS.md`](RESIDUAL_RISKS.md).

## 1. Executive Summary

Tomato Live already had a strong security foundation before this audit:
- HS256-pinned JWT validation (`>= 256-bit` Base64 secret, `iss`, `aud`, `exp`, `sub`, `actor_id`, `role`).
- Parameterized Spring JDBC queries across every repository and service (zero SQL string concatenation).
- Authoritative PostgreSQL constraints, partial unique indexes (`uq_active_order`, `uq_pending_offer`, `uq_live_job`), global lock order, claim-token fencing, and `V5` `assignment_load` trigger (`SET search_path = public, pg_temp`).
- Raw-body HMAC-SHA256 payment webhook verification using constant-time `MessageDigest.isEqual`, replay table PK `(provider, event_id)`, strict duplicate-key/trailing-token/float rejection.
- Grounded AI customer support with strict zero-arg read-only allowlist (`get_order_progress`, `diagnose_delay`), Java-rendered factual answers, pre-/post-routing ownership checks, `Semaphore(8)` concurrency cap, `2s`/`4s` timeouts, and per-customer Redis Lua rate limiting (`10 / 30s`).
- Multi-stage non-root Docker image (`UID 10001`), zero secrets in Git history (`gitleaks git`: `0` findings).

**Audit Totals:**
- **Confirmed source/config vulnerabilities & hardening defects remediated locally:** **8** (`1` Medium access-control, `3` Medium DoS/input/SSRF/headers, `4` Low defense-in-depth — see [`VULNERABILITY_REPORT.md`](VULNERABILITY_REPORT.md)).
- **Accepted evaluation-mode risks (preserved to avoid breaking competition contract):** **3** (`SEC-01`, `SEC-02`, `SEC-12`) + **1** intentional contract trade-off (`SEC-13`).
- **Needs-validation / external operational items:** **3** (`SEC-16` DB/Redis TLS, `SEC-17` proxy/direct Railway bypass, `SEC-18` missing local Trivy/OSV image/SBOM scan).
- **Verified Post-Hardening Gate:** `118/118` Maven tests (`81` Surefire + `37` Failsafe, zero deprecation warnings), `tomato-live:hardened` Docker build exit `0` (`sha256:7ba0cf8bf12362308e05d8251239f225f912691aa44d7724cb69a1c1bb1b353e`), local isolated `prod`-profile Docker smoke `live19.py --require-gemini` **`27 PASS, 0 FAIL, 0 NOT RUN`** (real `gemini-3.1-flash-lite`, both tools `router=gemini`), `limit20.py` **`PASS limit20`**, and manual Chrome Swagger UI verification **passed** (rendering, CSP, authorization, authenticated API execution).

## 2. Attack Surface Inventory

| Surface | Method & Path | Auth | Primary Controls |
|---|---|---|---|
| Health | `GET /api/health`, `GET /actuator/health` | Public | Lightweight UP status; `show-details: never` in prod |
| API Docs | `GET /docs`, `/docs/**`, `/swagger-ui/**`, `/v3/api-docs/**` | Public | UI-specific CSP, `persist-authorization: false` |
| Eval Actors | `POST /api/eval/actors` | Public when `EVAL_ENABLED=true` | Disabled by default (`false`); never mints `ADMIN`; bounds `<= 1000` per actor type |
| Identity | `GET /api/me`, `GET /api/admin/me` | JWT / `ROLE_ADMIN` | HS256 JWT + DB `users.enabled` & role check |
| Orders | `POST /api/orders`, `GET /api/orders/{id}`, `POST /api/orders/{id}/status` | JWT (`CUSTOMER` create; owner/assigned read & transition) | `RequestSizeLimitFilter`, `OrderTransitionPolicy`, `IdempotencyService`, DB `enabled` check |
| Payment Webhook | `POST /api/payments/webhook` | HMAC-SHA256 `X-Signature` | `64 KB` body cap, raw-body constant-time HMAC, ±300s skew, strict Jackson parser, PK replay ledger |
| Rider Location | `POST /api/riders/{id}/location` | JWT (`ROLE_RIDER`, self) | Owner check, DB `r.enabled && u.enabled`, finite Mercator bounds, Redis Lua server `TIME` |
| Rider Offers | `GET /api/riders/{id}/offers`, `POST /api/riders/{id}/offers/{offerId}/accept` | JWT (`ROLE_RIDER`, self) | Owner check, DB `r.enabled && u.enabled`, Redis online check outside TX, global lock order, `V5` trigger |
| Live Tracking | `GET /api/orders/{id}/track` | JWT (`ROLE_CUSTOMER`, owner) | Owner + DB `cu.enabled` check (initial & refresh), per-customer SSE cap (`25`), global cap (`500`), JWT-capped deadline |
| AI Support | `POST /api/support/ask` | JWT (`ROLE_CUSTOMER`, owner) | Per-customer Redis limit (`10/30s`), oracle-free `404`, strict 2-tool allowlist, HTTPS-only external Gemini URL |
| Admin Delay | `GET /api/admin/orders/{id}/delay` | JWT (`ROLE_ADMIN`) | Role + DB `users.enabled` check, read-only PG + Redis |

## 3. Deliverable Index

1. [`SECURITY_AUDIT.md`](SECURITY_AUDIT.md) — Executive summary & attack surface
2. [`THREAT_MODEL.md`](THREAT_MODEL.md) — Mermaid architecture & STRIDE analysis
3. [`VULNERABILITY_REPORT.md`](VULNERABILITY_REPORT.md) — Complete finding inventory
4. [`REMEDIATION_REPORT.md`](REMEDIATION_REPORT.md) — Exact diffs, rationale & verification
5. [`SECURITY_TEST_RESULTS.md`](SECURITY_TEST_RESULTS.md) — Baseline vs post-hardening tests & smoke evidence
6. [`CLOUDFLARE_HARDENING_GUIDE.md`](CLOUDFLARE_HARDENING_GUIDE.md) — Optional edge WAF/cache/SSE/API Shield proposal
7. [`DEPENDENCY_SECURITY_REPORT.md`](DEPENDENCY_SECURITY_REPORT.md) — Runtime JAR inventory, CVE triage & scanner gaps
8. [`DEPLOYMENT_SECURITY_CHECKLIST.md`](DEPLOYMENT_SECURITY_CHECKLIST.md) — Pre/post-deploy & post-competition lockdown
9. [`RESIDUAL_RISKS.md`](RESIDUAL_RISKS.md) — Accepted eval-mode & operational residual risks
10. [`ROLLBACK_PLAN.md`](ROLLBACK_PLAN.md) — Zero-downtime rollback steps
