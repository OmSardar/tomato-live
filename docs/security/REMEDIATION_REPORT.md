# Tomato Live — Remediation Report

## 1. Summary of Changes Applied Locally

All fixes strictly preserved existing API contracts, HTTP status codes, JSON response structures, database invariants, Flyway migrations (`V1`–`V6`), concurrency protections, and competition evaluation behavior. Zero dependencies were added to `pom.xml`.

| File | Method / Section | Finding | Summary of Fix |
|---|---|---|---|
| `src/main/java/tech/omslabs/tomatolive/config/RequestSizeLimitFilter.java` *(new)* | `doFilterInternal`, `resolveLimitBytes`, `normalizePath`, `BufferedBodyRequestWrapper` | `SEC-05` | Rejects `Content-Length` and chunked bodies exceeding `64 KB` (`/api/payments/webhook` including matrix/double-slash variants) or `256 KB` (`/api/**`) with `413 CONTENT_TOO_LARGE` + defensive headers before controller heap allocation; overrides `read(b, off, len)`. |
| `src/main/java/tech/omslabs/tomatolive/config/SecurityConfig.java` | `securityFilterChain`, `escapeJson` | `SEC-04`, `SEC-09` | Configured `nosniff`, `DENY`, `no-referrer`, `Permissions-Policy`, HSTS (1 yr + `includeSubDomains`), `CORP: same-origin`, split API/Swagger CSP; escaped all `< 0x20` and `0x7F` control chars as `\u00xx`. |
| `src/main/java/tech/omslabs/tomatolive/common/exception/GlobalExceptionHandler.java` | `handleDependencyFailure`, `handleResponseStatus`, `handleAsyncDisconnect`, `handleUnexpected`, `sanitizeForLog` | `SEC-09` | Added SSE/committed response guard + explicit `application/json` on 503; mapped `429`/`401`/`403` cleanly; sanitized logged request URIs. |
| `src/main/java/tech/omslabs/tomatolive/config/JwtConfig.java` | `buildValidator` | `SEC-10b` | Enforced `0s <= clock-skew <= 5m`. |
| `src/main/java/tech/omslabs/tomatolive/auth/service/JwtService.java` | constructor | `SEC-10b` | Enforced `0s < ttl <= 24h`. |
| `src/main/java/tech/omslabs/tomatolive/payment/PaymentEvent.java` | `STRICT_MAPPER`, `requireNonBlankString` | `SEC-05` | Added `StreamReadConstraints` (`maxNestingDepth=16`, `maxStringLength=1024`, `maxNumberLength=32`); rejected control chars in event strings. |
| `src/main/java/tech/omslabs/tomatolive/support/GeminiRouter.java` | `STRICT_MAPPER`, `buildEndpointUri`, `isLoopbackHost`, `buildHttpClient` | `SEC-07` | Restricted production origin strictly to `https://generativelanguage.googleapis.com` (default/`:443`); rejected `userInfo`, query/fragment, and redirects (`Redirect.NEVER`); gated loopback HTTP behind opt-in `tomato.ai.allow-loopback=false`; bounded nesting depth (`32`). |
| `src/main/java/tech/omslabs/tomatolive/rider/location/RiderLocationStore.java` | `NEARBY_ONLINE_SCRIPT`, `nearby`, `nearbyBounded` | `SEC-08` | Added bounded `COUNT maxCount` (default `2000`) + truncation flag + progressive expansion up to `HARD_MAX_SEARCH_RESULTS` (`10000`). |
| `src/main/java/tech/omslabs/tomatolive/rider/location/RiderCandidateService.java` | `nearestEligible` | `SEC-08` | Expands search window up to `HARD_MAX_SEARCH_RESULTS` (`10000`) when a truncated slice yields zero eligible riders, using a `checkedIds` set immune to concurrent movement. |
| `src/main/java/tech/omslabs/tomatolive/tracking/TrackingHub.java` | constructor, `subscribe`, `releaseCustomerSlot`, `destroy` | `SEC-10a` | Added race-free atomic `ConcurrentHashMap.compute` per-customer SSE cap (`25`, returns `429 RATE_LIMITED`). |
| `src/main/java/tech/omslabs/tomatolive/order/CreateOrderRequest.java` | `OrderItemRequest` | `SEC-10b` | Added `@Max(100_000)` on `quantity` and `@Pattern(regexp = "^[^\\p{Cntrl}]+$")` on `name`. |
| `src/main/java/tech/omslabs/tomatolive/order/OrderRepository.java` | `isActorEnabled` | `SEC-03` | Indexed DB check verifying `enabled = TRUE` and role match for `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`. |
| `src/main/java/tech/omslabs/tomatolive/order/OrderService.java` | `createOrder`, `getOrder`, `updateStatus` | `SEC-03` | Enforces `isActorEnabled(identity)` before order read/write operations. |
| `src/main/java/tech/omslabs/tomatolive/dispatch/OfferService.java` | `getActiveOffers` | `SEC-03` | Filters out offers for disabled riders/users (`r.enabled = TRUE AND u.enabled = TRUE`). |
| `src/main/java/tech/omslabs/tomatolive/rider/location/LocationController.java` | `updateLocation` | `SEC-03` | Rejects disabled riders/users (`r.enabled && u.enabled`) with `403`. |
| `src/main/java/tech/omslabs/tomatolive/tracking/TrackingReader.java` | `BATCH_QUERY_SQL`, `loadForCustomer`, `loadBatch` | `SEC-03` | Rejects disabled customers on SSE subscribe and omits them on refresh (closing active streams within `1s`). |
| `src/main/java/tech/omslabs/tomatolive/support/OrderTools.java` | `CUSTOMER_QUERY_SQL`, `authorize` | `SEC-03` | Requires `cu.enabled = TRUE` (returns oracle-free `404` before calling Gemini). |
| `src/main/java/tech/omslabs/tomatolive/auth/controller/IdentityController.java` | `me`, `adminMe`, `requireActiveUser` | `SEC-03` | Checks `UserRepository.findByIdAndEnabledTrue` + role match when repository bean is present. |
| `src/main/java/tech/omslabs/tomatolive/support/SupportController.java` | `delayDiagnostics` | `SEC-03` | Checks `UserRepository.findByIdAndEnabledTrue` + `Role.ADMIN` when repository bean is present. |
| `src/main/resources/application.yml` | `server`, `tomato.dispatch`, `tomato.tracking` | `SEC-05`, `SEC-08`, `SEC-10a` | Added `max-http-request-header-size: 16KB`, `tomcat.max-swallow-size: 64KB`, `tomcat.max-http-form-post-size: 64KB`, `max-search-results: 2000`, `max-connections-per-customer: 25`. |

## 2. Compiler Warning Status

- Replaced deprecated `HttpStatus.PAYLOAD_TOO_LARGE` with Spring Framework 7's `HttpStatus.CONTENT_TOO_LARGE` in `RequestSizeLimitFilter.java`. Final Docker build (`javac release 21`) compiled `68` main and `33` test sources with **zero deprecation warnings**.

## 3. Items Intentionally Left Unchanged (Competition / Architecture)

- `PAYMENT_WEBHOOK_SECRET` mock secret behavior (`SEC-01`) — required by evaluator.
- `POST /api/eval/actors` open contract when `EVAL_ENABLED=true` (`SEC-02`) — required by evaluator.
- Client-supplied `unit_price` in `POST /api/orders` (`SEC-12`) — no menu catalog exists.
- `GET /api/orders/{id}` returning `403` vs `404` (`SEC-13`) — required by `live19.py` check `09` and API spec.
- `GEMINI_MODEL` deployment configuration (`gemini-3.1-flash-lite`) — unchanged.
- Flyway migrations `V1`–`V6` — untouched.
- `pom.xml` dependencies — untouched (no speculative major/minor bumps).
