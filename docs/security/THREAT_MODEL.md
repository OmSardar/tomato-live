# Tomato Live — Threat Model (STRIDE)

> **Scope:** Local source-level and architecture threat model for commit `603fb6b` plus the working-tree security hardening applied in this audit. Deployed Railway/Cloudflare edge settings are explicitly noted as external/needs-validation where absent from source control.

## 1. System Architecture & Trust Boundaries

```mermaid
flowchart LR
    subgraph EXT["Untrusted External Zone"]
        CUST["Customer Client"]
        REST["Restaurant Client"]
        RIDER["Rider Client"]
        ADMIN["Admin Client"]
        EVAL["Competition Evaluator"]
        PAY["Mock Payment Provider"]
    end

    subgraph EDGE["Public HTTPS Edge"]
        DOMAIN["tomato-live.omslabs.tech"]
    end

    subgraph APP["Application Trust Zone (Non-root UID 10001)"]
        FILTERS["RequestSizeLimitFilter + Spring Security + JwtDecoder"]
        API["REST Controllers + SSE TrackingHub"]
        SVC["Order / Payment / Dispatch / Support Services"]
        WORKER["DispatchWorker + LocationCleanup"]
    end

    subgraph DATA["Private Data Zone"]
        PG["PostgreSQL 17 (Authoritative State)"]
        REDIS["Redis 7.4 (GEO + Heartbeat + Rate Limit)"]
    end

    subgraph AI["External AI Provider"]
        GEM["Google Gemini API (HTTPS)"]
    end

    CUST & REST & RIDER & ADMIN & EVAL & PAY --> DOMAIN --> FILTERS --> API --> SVC
    SVC --> PG
    SVC --> REDIS
    WORKER --> PG
    WORKER --> REDIS
    SVC -. "Question + 2 zero-arg tool schemas only" .-> GEM
```

## 2. Assets & Security Objectives

| Asset | Confidentiality | Integrity | Availability | Authoritative Control |
|---|---|---|---|---|
| HS256 JWT signing key (`JWT_SECRET`) | Critical | Critical | High | Env var, >= 256-bit Base64 validation |
| Payment webhook secret (`PAYMENT_WEBHOOK_SECRET`) | High (prod) / Public (eval) | Critical | High | Env var; accepted mock secret in eval mode |
| Gemini API key (`GEMINI_API_KEY`) | Critical | High | Medium | Env var, `x-goog-api-key` header only, HTTPS enforced |
| Orders, items, status history | Medium (per-actor) | Critical | High | PostgreSQL `orders` + `OrderTransitionPolicy` |
| Payment status & replay ledger | Medium | Critical | High | PostgreSQL `payments` + `payment_events` PK |
| Rider active capacity (`active_orders`) | Low | Critical | High | PostgreSQL `V5` `assignment_load` trigger |
| Rider live coordinates | High (assigned customer only) | Medium | High | Redis GEO + Lua server `TIME` |
| Dispatch jobs & delivery offers | Low | Critical | High | PostgreSQL `SKIP LOCKED` + claim-token fencing |
| Admin diagnostics (`/api/admin/**`) | High | High | Medium | `ROLE_ADMIN` + DB `users.enabled` check |

## 3. Trust Boundaries

1. **B1 — Public Internet ↔ Spring Boot Edge:** Unauthenticated callers, forged JWTs, oversized JSON payloads, forged webhooks, Swagger requests.
2. **B2 — Authenticated Actor ↔ Another Actor (Horizontal/Vertical):** Customer A vs Customer B, Rider A vs Rider B, Restaurant A vs Restaurant B, non-ADMIN vs ADMIN, disabled user with unexpired JWT.
3. **B3 — Payment Provider ↔ Webhook Endpoint:** Unauthenticated endpoint relying exclusively on raw-body HMAC-SHA256 signature + timestamp tolerance + replay ledger.
4. **B4 — Application ↔ Google Gemini API (Untrusted LLM Output):** Prompt injection, unexpected function calls, non-empty tool arguments, malformed/oversized responses, SSRF via base URL, plaintext HTTP key leakage.
5. **B5 — Application ↔ PostgreSQL / Redis (Private Data Plane):** SQL injection, Lua script interleaving, race conditions, Redis outage fail-open vs fail-closed trade-offs.
6. **B6 — Concurrent Workers & HTTP Threads:** Offer acceptance races, stale dispatch workers, rider capacity overshoot, SSE subscriber exhaustion.

## 4. STRIDE Analysis

| Category | Threat | Boundary | Mitigation Present / Added | Residual Risk |
|---|---|---|---|---|
| **S**poofing | Forged HS256 JWT or `alg: none` confusion | B1 | `MacAlgorithm.HS256` pinned, >= 32-byte key, `iss`/`aud`/`exp`/`sub`/`actor_id`/`role` validated | No `jti` revocation list (mitigated by 1h TTL + DB `enabled` check) |
| **S**poofing | Forged payment webhook signature | B3 | Raw-body HMAC-SHA256, `MessageDigest.isEqual`, ±300s tolerance | Public eval secret `whsec_aiopen_r2_test` known in eval mode (`SEC-01`) |
| **S**poofing | Disabled user replaying unexpired JWT | B2 | **Added:** DB `users.enabled` + role checks across orders, tracking, support, offers, location, identity, admin | `LocationController` checks rider+user by `rider_id` to keep existing test compatibility |
| **T**ampering | Order status jump / unpaid acceptance / price negative | B2 | `OrderTransitionPolicy` + `orders FOR UPDATE` + checked arithmetic + `V2`/`V3` constraints | Client-supplied `unit_price` accepted per mock-ordering eval assumption (`SEC-12`) |
| **T**ampering | JSON duplicate keys / float coercion / deep nesting | B1/B3 | `STRICT_DUPLICATE_DETECTION`, `FAIL_ON_TRAILING_TOKENS`, `ACCEPT_FLOAT_AS_INT=false`, **added** `StreamReadConstraints` + control-char rejection | Spring global mapper uses Boot defaults (records only, no polymorphic typing) |
| **T**ampering | Stale dispatch worker committing offer | B6 | Claim-token fencing (`claim_token` + `claim_expires_at > clock_timestamp()`) + `V4` constraints | None identified |
| **T**ampering | Double rider assignment / capacity overshoot | B6 | `V6` partial unique indexes (`uq_active_order`, `uq_pending_offer`, `uq_live_job`) + `V5` `assignment_load` trigger | None identified |
| **R**epudiation | Missing audit trail of status transitions / payments | B5 | `order_status_history` (`changed_by`, `changed_at`) + immutable `payment_events` | No centralized tamper-evident SIEM log forwarding |
| **I**nformation Disclosure | Cross-customer order/tracking/support reads | B2 | Ownership checks in `OrderTransitionPolicy`, `TrackingReader`, `OrderTools` (`404` oracle-free on support) | `GET /api/orders/{id}` returns `403` vs `404` per required competition contract (`live19.py`) |
| **I**nformation Disclosure | API key / JWT / secret leakage in logs or LLM payload | B4/B5 | Log audit confirmed zero secret logging; Gemini receives only question + 2 zero-arg tool schemas; **added** HTTPS-only external URL & `Redirect.NEVER` | `.env` exists locally (Git-ignored & Docker-ignored) |
| **D**enial of Service | Oversized webhook/API bodies (heap exhaustion) | B1 | **Added:** `RequestSizeLimitFilter` (64 KB webhook, 256 KB `/api/**`) + Tomcat limits | Unauthenticated `POST /api/eval/actors` flood risk when `EVAL_ENABLED=true` (`SEC-02`) |
| **D**enial of Service | Single customer exhausting all 500 SSE slots | B2/B6 | **Added:** Atomic per-customer SSE cap (`25`) in `TrackingHub` | Global 500-slot cap still shared across distinct customers |
| **D**enial of Service | Unbounded Redis `GEOSEARCH` inside Lua script | B5 | **Added:** `COUNT` cap (`2000`) in `NEARBY_ONLINE_SCRIPT` | Global rider write flooding relies on edge/proxy rate limiting |
| **D**enial of Service | Gemini quota/thread exhaustion | B4 | Per-customer Redis rate limit (`10/30s`) + `Semaphore(8)` + `2s`/`4s` timeouts | Redis outage fails open for rate limit (semaphore + timeouts stay active) |
| **E**levation of Privilege | Prompt injection executing admin/DB mutations | B4 | Strict allowlist of 2 zero-arg read-only tools, Java renders all facts, ownership enforced pre- and post-routing | None identified |
| **E**levation of Privilege | Minting `ADMIN` via `/api/eval/actors` | B1 | `EvaluationService` never issues `ADMIN` tokens; DB composite FK `(user_id, role)` prevents role swapping | Disabled by default (`EVAL_ENABLED=false`) outside competition judging |
