# Tomato Live — Security Test & Verification Results

## 1. Baseline vs Post-Hardening Summary

| Check | Pre-Audit Baseline | Post-Hardening Result |
|---|---|---|
| Maven Surefire (unit + WebMvc + `TomatoLiveApplicationTests`) | `74/74` pass | **`81/81` pass** (`+7` `SecurityHardeningTest`), `0` fail, `0` err, `0` skip |
| Maven Failsafe (integration tests, PG 17 + Redis 7.4) | `34/34` pass | **`37/37` pass** (`+3` `SecurityHardeningIT`), `0` fail, `0` err, `0` skip |
| Total Automated Maven Tests | `108/108` pass | **`118/118` pass** (`BUILD SUCCESS`, zero deprecation warnings, `user.timezone=UTC`) |
| Production Docker Build (`Dockerfile`) | `tomato-live:security-verified` exit `0` | **`tomato-live:hardened` exit `0`** (`User=10001:10001`, Java `21.0.13.1+2`, digest `sha256:7ba0cf8bf12362308e05d8251239f225f912691aa44d7724cb69a1c1bb1b353e`) |
| Isolated Local Docker `live19.py --require-gemini` (`prod` profile, `gemini-3.1-flash-lite`) | N/A (prior run was remote) | **`27 PASS, 0 FAIL, 0 NOT RUN`** (exit `0`; **both tools `router=gemini`**) |
| Isolated Local Docker `limit20.py` (30s window) | N/A | **`PASS limit20`** (`admitted=10`, `limited=2`, B unaffected, post-expiry `404`) |
| Swagger UI browser verification | N/A | **PASS (owner-verified in Chrome)** — rendering, CSP, authorization, and authenticated API execution passed; all 7 same-origin assets verified `HTTP 200` (`validatorUrl: ""`) |
| Gitleaks Git history (`2` commits) | `0` leaks | **`0` leaks** (`exit 0`) |
| Gitleaks working directory | `1` (`.env:27`) | **`1` (Git-ignored `.env:27` only)** |

## 2. New Security Regression Tests Added

### `SecurityHardeningTest` (`src/test/java/tech/omslabs/tomatolive/security/SecurityHardeningTest.java`, 7 tests)
1. `requestSizeLimitFilterRejectsOversizedFixedAndChunkedPayloads` — `413` on >64 KB webhook, exact 64 KB passes filter, `413` on chunked >256 KB API body.
2. `paymentEventRejectsControlCharsExcessiveNestingAndOversizedStrings` — rejects `\n` in event ID, depth `20` JSON, and `1200`-char ID string.
3. `geminiRouterRejectsExternalPlaintextHttpUserInfoAndAllowsLoopbackOrHttps` — disables routing on external `http://`, metadata `http://169.254.169.254`, and `userInfo` URL; permits `127.0.0.1` loopback and `https://generativelanguage.googleapis.com` (`gemini-3.1-flash-lite`).
4. `jwtConfigAndServiceEnforceTtlAndClockSkewBounds` — rejects `0s`, `25h` TTL, `-1s`, `6m` clock skew.
5. `riderLocationStoreBoundsMaxSearchResults` — rejects `0` and `10_001`.
6. `trackingHubEnforcesPerCustomerConnectionCapAndAllowsOtherCustomers` — rejects `(max + 1)`-th stream for Customer A with `429`, allows Customer B.
7. `createOrderRequestRejectsExcessiveQuantityAndControlCharacters` — rejects `quantity = 100_001` and `\r\n` in item name; accepts valid name & quantity.

### `SecurityHardeningIT` (`src/test/java/tech/omslabs/tomatolive/security/SecurityHardeningIT.java`, 3 tests)
1. `disabledAccountsCannotUseUnexpiredJwtsAcrossProtectedEndpoints` — disables CUSTOMER, RESTAURANT, RIDER, and ADMIN in PostgreSQL after issuing valid JWTs; confirms `403` on `/api/me`, `/api/orders`, `/api/orders/{id}`, `/api/orders/{id}/status` (customer & restaurant), `/api/orders/{id}/track`, `/api/riders/{id}/location`, `/api/admin/me`, `/api/admin/orders/{id}/delay`; empty `[]` on `GET /api/riders/{id}/offers`; `409` on `POST /api/riders/{id}/offers/{offerId}/accept`; oracle-free `404` on `/api/support/ask`; `TrackingReader.loadBatch` omits disabled customer's order.
2. `enforcesSecurityHeadersOnApiAndSwaggerAndRejectsOversizedWebhookWith413` — verifies all 6 security headers on `/api/health`, Swagger-compatible CSP on `/docs`, and `413 PAYLOAD_TOO_LARGE` on oversized webhook POST.
3. `preservesRawBytesForChunkedSignedWebhookAndExpandsGeoSearchPast2000StaleRiders` — verifies chunked (`Transfer-Encoding: chunked`) signed webhook preserves exact raw bytes (spaces/formatting) for HMAC-SHA256 (`200 SUCCEEDED`), and verifies `RiderCandidateService.nearestEligible` progressively expands past `2,000` closer stale riders + `1` closer online orphan to find the eligible rider.

## 3. Isolated Local Docker Smoke Evidence (`tomato-live:hardened`)

- Container network: ephemeral `tomato-sec-smoke-net` (destroyed in `finally`), loopback `127.0.0.1:18080`, `postgres:17` (`tmpfs`), `redis:7.4-alpine` (`--requirepass` with ephemeral CSPRNG password), ephemeral 32-byte Base64 `JWT_SECRET`, `GEMINI_ENABLED=false` (zero live API quota consumed).
- Verified headers on `GET /api/health`:
  - `X-Content-Type-Options: nosniff`
  - `X-Frame-Options: DENY`
  - `Referrer-Policy: no-referrer`
  - `Permissions-Policy: geolocation=(), camera=(), microphone=(), payment=(), usb=()`
  - `Cross-Origin-Resource-Policy: same-origin`
  - `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'; base-uri 'none'`
- Verified headers on `GET /docs` (`302 -> 200`): `X-Frame-Options: DENY` and UI-compatible CSP (`default-src 'self'; script-src 'self' 'unsafe-inline'; ...`).
- `live19.py http://127.0.0.1:18080 --require-gemini`: **`27 PASS, 0 FAIL, 0 NOT RUN`** (`GEMINI_ENABLED=true`, `GEMINI_MODEL=gemini-3.1-flash-lite`, API key loaded silently from `.env` and never printed).
  - `15 AI progress tool`: `HTTP 200 router=gemini tool=get_order_progress`
  - `16 AI delay tool`: `HTTP 200 router=gemini tool=diagnose_delay`
  - `18 Asynchronous dispatch`: `offer_found=True wait=547ms`
  - `19/20 Offer acceptance & duplicate rejection`: `codes=[200, 409]`
  - `22 SSE subscription`: `events=['location', 'snapshot', 'status'] spread=4.49s err=None`
  - `24 ETA recalculation`: `etas=[511, 35, 0]`
  - `26 Terminal tracking event`: `terminal=True closed=True`
- `limit20.py http://127.0.0.1:18080 --window-seconds 30`: **`PASS limit20`**.
- Startup logs: `Successfully applied 6 migrations to schema "public", now at version v6 (execution time 00:00.131s)`, `Started TomatoLiveApplication in 7.12 seconds`, zero `ERROR`, `Exception`, or Gemini fallback warnings.
- Temporary Docker containers (`tomato-gate-app`, `tomato-gate-pg`, `tomato-gate-rd`) and network (`tomato-gate-net`) destroyed cleanly after verification.
- Performance impact: Negligible — disabled-user check uses indexed PK/FK lookups (`< 0.1 ms` local); `live19.py` dispatch wait remained `551ms`.

## 4. Pending Remote Verification (Requires Owner Approval & Deploy)

Live deployment has **not** been modified or actively scanned. After deploying the hardened commit, rerun:

```powershell
.\.venv\Scripts\python.exe .\simulator\live19.py https://tomato-live.omslabs.tech --confirm-remote --require-gemini
```

Expected target result: **`27 PASS, 0 FAIL, 0 NOT RUN`**.
