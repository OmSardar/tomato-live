# Tomato Live — Optional Cloudflare Edge Hardening Guide

> **Status:** Proposal only. No DNS records, nameservers, Cloudflare rules, or Railway settings have been modified. First confirm whether `omslabs.tech` DNS is currently managed on Cloudflare (not verifiable from repository source alone).

## 1. Compatibility Requirements (Non-Negotiable)

Do **not** enable any Cloudflare feature that breaks:
- Machine-to-machine `POST /api/payments/webhook` (HMAC-SHA256 raw body; no cookies, no browser JS).
- Evaluation hook `POST /api/eval/actors` (automated HTTP client during competition judging).
- Long-lived SSE `GET /api/orders/{id}/track` (`text/event-stream`, 15-second keep-alive, up to 15 minutes).
- `GET /actuator/health` and `GET /docs` / `/v3/api-docs`.
- **Never** turn on Bot Fight Mode, Managed Challenge, JS Challenge, or CAPTCHA on `/api/**`.

## 2. DNS & SSL/TLS Configuration

1. **DNS:** Proxied (`Orange Cloud`) `CNAME` for `tomato-live.omslabs.tech` → your Railway custom domain target.
2. **SSL/TLS Mode:** **Full (strict)** (never Flexible or Full). Validates Railway's TLS certificate end-to-end.
3. **Edge Certificates:** Enable **Always Use HTTPS**, **Automatic HTTPS Rewrites**, **Minimum TLS Version: 1.2** (prefer 1.3 enabled).
4. **HSTS:** Optional at edge (the application already sends `Strict-Transport-Security: max-age=31536000; includeSubDomains` over HTTPS via Spring Security). Wait until HTTPS stability is confirmed before enabling `preload`.

## 3. Cache Rules (Critical for APIs, SSE & Webhooks)

Create a **Cache Rule** (*Caching → Cache Rules*):
- **Name:** `Bypass Cache for Tomato Live APIs and SSE`
- **Expression:**
  ```text
  (http.host eq "tomato-live.omslabs.tech" and starts_with(http.request.uri.path, "/api/"))
  or (http.host eq "tomato-live.omslabs.tech" and starts_with(http.request.uri.path, "/actuator/"))
  or (http.host eq "tomato-live.omslabs.tech" and starts_with(http.request.uri.path, "/v3/api-docs"))
  ```
- **Action:** **Bypass cache**.
- **Verify:** Response header `cf-cache-status: DYNAMIC` or `BYPASS` on `/api/health`, `/api/orders/{id}/track`, and `/api/payments/webhook`.

## 4. SSE Compatibility Notes

- Cloudflare's idle proxy timeout is **100 seconds** with no bytes transmitted. Tomato Live sends `: keep-alive` comments every **15 seconds**, keeping streams alive cleanly.
- Compression: Origin sets `server.compression.enabled: false`, `Cache-Control: no-store, no-transform`, and `X-Accel-Buffering: no`. Add a Cloudflare **Compression Rule** (if available on your plan) or confirm `no-transform` prevents edge buffering/gzip re-encoding on `/api/orders/*/track`.
- **Plan limit:** Railway enforces a **15-minute** maximum HTTP duration, which already matches `tomato.tracking.max-lifetime: 15m`.

## 5. WAF Managed Rules & Custom Rules

1. **Managed Rules (Pro+ plan):** Enable **Cloudflare Managed Ruleset** and **OWASP Core Ruleset**. Tune/monitor in **Log** mode first during evaluation so legitimate JSON or webhook requests are not false-positived.
2. **Custom Rule — Block unexpected methods on `/api/**`:**
   - Expression: `(http.host eq "tomato-live.omslabs.tech" and starts_with(http.request.uri.path, "/api/") and not http.request.method in {"GET" "POST" "OPTIONS"})`
   - Action: **Block** (returns 403). *(Only GET/POST are exposed by Tomato Live.)*
3. **Custom Rule — Protect `/api/eval/actors` post-competition:**
   - Once judging finishes, set `EVAL_ENABLED=false` on Railway **and** optionally block `/api/eval/actors` at Cloudflare.
4. **Bot Protection:** Do **not** enable Bot Fight Mode / Super Bot Fight Mode blocking on `/api/**` (blocks `aiohttp`, `curl`, `HttpClient`, and competition evaluators). Use a WAF Skip rule for `/api/payments/webhook` and `/api/eval/actors` only if Bot Management is enabled on an Enterprise/Pro plan.

## 6. Rate Limiting Rules (Conservative — Preserves Load Tests)

Do **not** set tight global limits that break 300-order / 100-rider bursts (`20+` req/s location pings from shared evaluator IP!).

| Path | Suggested Limit (Free/Pro-compatible) | Window | Action | Rationale |
|---|---|---|---|---|
| `POST /api/eval/actors` | 10 req / IP | 1 min | Block (429) | Evaluator typically provisions actors once or a few times |
| `POST /api/support/ask` | 60 req / IP | 1 min | Block (429) | Defense-in-depth above app's 10 req / 30s per-customer Redis limit |
| `POST /api/payments/webhook` | 300 req / IP | 10 s | Log first, then Block | Allows 300-order burst from evaluator IP without tripping |
| `POST /api/riders/*/location` | Do NOT tightly limit per IP during eval | — | App handles capacity | 100 riders share one evaluator NAT IP |

*(Note: Free plan includes 1 rate-limiting rule with 10-second counting period; Pro/Business unlock richer windows and dimensions.)*

## 7. API Shield, Trusted Proxies & Direct Origin Bypass

- **API Shield (Enterprise / API Shield add-on):** Upload `docs/api/tomato-openapi.yaml` (or live `/v3/api-docs`) for schema validation once verified against every evaluator payload. Start in **Log** mode only.
- **Direct Railway URL Bypass Risk:** Because Railway exposes `*.up.railway.app` directly unless disabled or protected, attackers can bypass Cloudflare WAF/rate limits by targeting the Railway hostname directly.
  - **Mitigation:** Disable the generated `*.up.railway.app` domain once custom domain `tomato-live.omslabs.tech` is confirmed working (keeping only the custom domain active), **or** require a secret origin-verification header injected by Cloudflare Transform Rules (note: Railway terminates TLS at its own proxy, so IP allowlisting of Cloudflare ranges is not directly configurable in standard Railway services).
- **Trusted Proxy / `X-Forwarded-For`:** `application-prod.yml` uses `server.forward-headers-strategy: framework`. Do **not** rely on `X-Forwarded-For` or `CF-Connecting-IP` for authorization or business-level rate limiting (app rate limiting uses verified JWT `actor_id`!).

## 8. Monitoring & Rollback

- **Monitoring:** Review **Security → Events** for unexpected `403`/`429` spikes on `/api/payments/webhook`, `/api/eval/actors`, and `/api/orders/*/track`.
- **Rollback:**
  1. Disable individual WAF/Rate-Limit/Cache rules in the Cloudflare dashboard (takes effect within seconds).
  2. If proxying itself breaks SSE or webhooks, toggle the DNS record from **Proxied (Orange)** to **DNS Only (Grey)** (requires `tomato-live.omslabs.tech` TLS cert issued directly on Railway — already present).
