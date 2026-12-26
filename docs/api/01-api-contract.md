# Tomato Live — REST API Specification

> **Document Status:** Phase 08 contract specification (local working tree). **No Spring Boot controllers, services, DTO classes, or live HTTP/SSE/AI endpoints exist yet.** Runtime API verification is **PENDING** Phase 09+ implementation.
>
> **Reference Files Notice:** The three supplied reference filenames listed in the roadmap (`tomato-openapi.yaml`, `Tomato-Live.postman_collection.json`, `Phase-08-API-Guide.md`) and the original competition brief PDF/Markdown were **not present** in this repository during Phase 08 audit. Contracts below are authored directly from the Phase 08 specification and Phases 01–07 (`ADR-001`–`ADR-015`, `V1`–`V6` SQL schema). All mandatory competition items vs. proposed assumptions are explicitly labeled; unresolved evaluator details are tracked in the completion report.

## 1. Introduction

This document defines the authoritative, evaluator-compatible REST, webhook, and Server-Sent Events (SSE) API contract for **Tomato Live**, aligned with the hardened **PostgreSQL 17** schema (`V1`–`V6`), **Redis 7.4** geospatial store, and **`ADR-015`** trigger-based rider capacity accounting.

- **OpenAPI 3.0.3 Specification:** [tomato-openapi.yaml](tomato-openapi.yaml)
- **Error Specification:** [02-error-specification.md](02-error-specification.md)
- **Payment Webhook Specification:** [03-webhook-specification.md](03-webhook-specification.md)
- **SSE Live Tracking Specification:** [04-sse-specification.md](04-sse-specification.md)
- **Postman Collection (v2.1):** [Tomato-Live.postman_collection.json](../../postman/Tomato-Live.postman_collection.json)

### Complete Endpoint Inventory

| ID | Method | Endpoint | Classification | Authorization | Related FR |
|---|---|---|---|---|---|
| `API-01` | `POST` | `/api/eval/actors` | **Mandatory (Eval)** | `EVAL_ENABLED=true` | `FR-087`, `FR-088` |
| `API-02` | `POST` | `/api/orders` | **Mandatory** | `CUSTOMER` | `FR-009`–`FR-015` |
| `API-03` | `GET` | `/api/orders/{id}` | **Mandatory** | Authorized actor (`Own`/`Assigned`/`ADMIN`) | `FR-016`, `FR-017` |
| `API-04` | `POST` | `/api/orders/{id}/status` | **Mandatory** | Role-dependent transition matrix | `FR-018`–`FR-025` |
| `API-05` | `POST` | `/api/payments/webhook` | **Mandatory** | HMAC-SHA256 (`X-Signature`, no JWT) | `FR-026`–`FR-037` |
| `API-06` | `POST` | `/api/riders/{id}/location` | **Mandatory** | `RIDER` (`id == actor_id`) | `FR-038`–`FR-046` |
| `API-07` | `GET` | `/api/riders/{id}/offers` | **Mandatory** | `RIDER` (`id == actor_id`) | `FR-053`, `FR-054` |
| `API-08` | `POST` | `/api/riders/{id}/offers/{offerId}/accept` | **Mandatory** | `RIDER` (`id == actor_id`) | `FR-055`–`FR-062` |
| `API-09` | `GET` | `/api/orders/{id}/track` | **Mandatory** | `CUSTOMER` owner (`ADMIN` monitor optional) | `FR-068`–`FR-076` |
| `API-10` | `POST` | `/api/support/ask` | **Mandatory** | `CUSTOMER` owner | `FR-077`–`FR-086` |
| `DOC-01` | `GET` | `/docs` | Supporting | Public read-only Swagger UI *(planned)* | `FR-089` |
| `DOC-02` | `GET` | `/v3/api-docs` | Supporting | Public read-only OpenAPI JSON *(planned)* | `FR-089` |
| `OPS-01` | `GET` | `/actuator/health` | Supporting | Public minimal health probe *(planned)* | `NFR-036`, `NFR-041` |

> **No `/v1` prefix:** Exact unversioned routes (`/api/...`) are preserved for evaluator compatibility.

---

## 2. Base URL

| Environment | Base URL | Notes |
|---|---|---|
| Local development | `http://localhost:8080` | Default Spring Boot port; Compose DB/Redis stay on loopback |
| Production / Evaluation | `https://<deployment-domain>` | TLS-terminated public HTTPS endpoint *(hosting provider provisional per `ADR-013`)* |

---

## 3. Authentication

Selected approach: **Spring Security `7.2.0` + Bearer JWT + RBAC + object-level ownership (`ADR-009`)**.

### Proposed JWT Claims
```json
{
  "sub": "<user-uuid>",
  "role": "CUSTOMER",
  "actor_id": "<customer-profile-uuid>",
  "iss": "tomato-live",
  "iat": 1798099200,
  "exp": 1798102800
}
```

### Verification Rules
- **Algorithm:** Explicit allowlisted signing algorithm (proposed `HS256` with ≥256-bit env secret `JWT_SECRET`, or `RS256` keypair — never `none`). Never reuse the public webhook evaluation secret for JWT signing.
- **Issuer (`iss`):** Must equal `tomato-live`.
- **Expiration (`exp`):** Strictly enforced with bounded clock skew (e.g., `30 s`).
- **Role (`role`):** Must be one of `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.
- **Actor Profile (`actor_id`):** Identifies the profile row (`customers.id`, `restaurants.id`, or `riders.id`) distinct from `users.id` (`sub`).
- **Disabled accounts:** Users/riders with `enabled = false` are rejected (`401`/`403` on protected operations).
- **Zero client trust:** Never accept `customer_id`, `restaurant_id`, or `rider_id` from request bodies as authoritative caller identity. On all `/api/riders/{id}/...` routes, `path.id` **must equal** `JWT.actor_id` (else `403 ACCESS_DENIED`).
- **Non-JWT endpoints:**
  - `POST /api/payments/webhook` uses **HMAC-SHA256** (`X-Signature`), **not** JWT.
  - `POST /api/eval/actors` is gated by **`EVAL_ENABLED=false`** (default off; `403` or `404` when disabled — proposed `403 ACCESS_DENIED`).

---

## 4. API Conventions

| Property | Convention |
|---|---|
| API prefix | `/api` (no `/v1` prefix) |
| Endpoint naming | Lowercase plural nouns |
| External JSON keys | `snake_case` |
| Java fields / variables | `camelCase` |
| Java classes / records | `PascalCase` |
| PostgreSQL columns | `snake_case` |
| Enum values | `UPPER_SNAKE_CASE` |
| Identifiers | UUID v4 strings |
| Timestamps | ISO 8601 UTC (`YYYY-MM-DDTHH:MM:SSZ`) |
| Monetary representation | Internal `BIGINT` minor currency units (**paise** proposed, e.g., `35000` = ₹350.00; *Needs Brief Verification*) |
| Distance | Metres (`distance_meters >= 0`) |
| ETA | Seconds (`eta_seconds >= 0`, `null` when unknown) |

### Standard & Operation-Specific Headers
```http
Content-Type: application/json
Accept: application/json
Authorization: Bearer <JWT_TOKEN>
```
Operation-specific:
```http
Idempotency-Key: <key>                              # Required on POST /api/orders
X-Signature: t=<unix_seconds>,v1=<hex_signature>    # Required on POST /api/payments/webhook
Accept: text/event-stream                           # Required on GET /api/orders/{id}/track
X-Request-Id: <optional-correlation-id>             # Echoed in ApiError.request_id
```

---

## 5. Evaluation API

### `API-01` — `POST /api/eval/actors` *(Mandatory for Evaluation)*

- **Authorization:** Controlled solely by environment flag **`EVAL_ENABLED`** (default `false`). No JWT required when enabled for evaluation; **never** leave enabled in unrestricted production.
- **Request (`application/json`):**
```json
{
  "riders": 2,
  "restaurants": 1,
  "customers": 2,
  "near": { "lat": 22.5726, "lng": 88.3639 },
  "rider_capacity": 2
}
```
- **Validation:** `riders`, `restaurants`, `customers` integers `>= 0` (configurable upper bounds sized for `>= 300` orders / `>= 100` riders); `rider_capacity >= 1` (`integer`); `near` valid finite coordinates inside Redis GEO range (`lat ∈ [-85.05112878, 85.05112878]`, `lng ∈ [-180, 180]`).
- **Response (`200 OK` — exact top-level keys, NO wrapper!):**
```json
{
  "riders": [
    { "id": "<rider-uuid>", "token": "<rider-jwt>", "capacity": 2 },
    { "id": "<rider-uuid>", "token": "<rider-jwt>", "capacity": 2 }
  ],
  "restaurants": [
    { "id": "<restaurant-uuid>", "token": "<restaurant-jwt>" }
  ],
  "customers": [
    { "id": "<customer-uuid>", "token": "<customer-jwt>" },
    { "id": "<customer-uuid>", "token": "<customer-jwt>" }
  ]
}
```
  The response returns the **exact requested counts**. Every generated identity is unique (`users`, role profile) and paired with a valid signed JWT containing its `actor_id`.
- **PostgreSQL + Redis Partial-Failure Behavior:** Actor creation commits in **one PostgreSQL transaction**. Initial rider locations (if seeded near `near`) are written to Redis **after** DB commit — PostgreSQL and Redis do **not** share one atomic transaction. If Redis seeding fails, return `503 SERVICE_UNAVAILABLE` (riders already exist in PG and become online as soon as they send fresh location pings).
- **Errors:** `400 VALIDATION_ERROR` / `INVALID_COORDINATES`, `403 ACCESS_DENIED` (when `EVAL_ENABLED=false`), `503 SERVICE_UNAVAILABLE`.

---

## 6. Order API

### `API-02` — `POST /api/orders` *(Mandatory)*

- **Authorization:** `CUSTOMER` Bearer JWT (`customer_id` derived strictly from `JWT.actor_id`).
- **Required headers:** `Authorization: Bearer <CUSTOMER_JWT>`, `Content-Type: application/json`, `Idempotency-Key: <non-blank, max 255 chars>`.
- **Request:**
```json
{
  "restaurant_id": "<restaurant-uuid>",
  "items": [
    { "name": "Chicken Biryani", "quantity": 2, "unit_price": 15000 },
    { "name": "Cold Drink", "quantity": 1, "unit_price": 5000 }
  ],
  "delivery_location": { "lat": 22.5800, "lng": 88.3700 }
}
```
  > **Mock-ordering assumption:** Accepting client-supplied `unit_price` is documented strictly for evaluator compatibility without a menu catalog service — **not** appropriate for a commercial storefront.
- **Validation:** Existing enabled restaurant (`404` if missing), `items` non-empty (`>= 1`), non-blank `name`, `quantity > 0`, `unit_price >= 0`, safe `Math.multiplyExact` / `Math.addExact` overflow checks, positive `total > 0`, finite `delivery_location` within Redis GEO bounds, non-blank `Idempotency-Key` `<= 255` chars (matches `V2` `varchar(255)`).
- **Response (`201 Created`, header `Location: /api/orders/<order-uuid>`):**
```json
{
  "id": "<order-uuid>",
  "status": "PLACED",
  "total": 35000,
  "payment_status": "PENDING",
  "rider_id": null
}
```
  **Mandatory top-level properties:** `id`, `status`, `total`.
- **Transaction & Idempotency:** Generates `orderId`, claims `(customer_id, idempotency_key)` using `INSERT ... ON CONFLICT DO NOTHING` (`V2` deferred FK), inserts `orders`, `order_items`, `payments (PENDING)`, `order_status_history`, and stores `response_body`/`response_status` in one TX. See Section 16.
- **Errors:** `400 IDEMPOTENCY_KEY_REQUIRED` / `VALIDATION_ERROR` / `INVALID_COORDINATES`, `401 INVALID_TOKEN`, `403 ACCESS_DENIED`, `404` (restaurant missing — `VALIDATION_ERROR` or `RESOURCE_NOT_FOUND` documented in `02-error-specification.md`), `409 IDEMPOTENCY_CONFLICT`.

### `API-03` — `GET /api/orders/{id}` *(Mandatory)*

- **Authorization Matrix (BOLA-enforced):**

| Actor | Permitted? | Rule |
|---|---|---|
| Owning `CUSTOMER` | **Yes** | `order.customer_id == JWT.actor_id` |
| Different `CUSTOMER` | **No** (`403`) | Cross-customer blocked |
| Associated `RESTAURANT` | **Yes** | `order.restaurant_id == JWT.actor_id` |
| Active assigned `RIDER` | **Yes** | Active `delivery_assignments.rider_id == JWT.actor_id` |
| Historically assigned `RIDER` | **Yes** *(Proposed)* | Read-only access to orders previously assigned to them *(verify against brief)* |
| Unassigned `RIDER` | **No** (`403`) | No active/historical link |
| `ADMIN` | **Yes** | Operational oversight |

- **Response (`200 OK`):**
```json
{
  "id": "<order-uuid>",
  "status": "READY",
  "total": 35000,
  "payment_status": "SUCCEEDED",
  "rider_id": "<rider-uuid>"
}
```
  Reads committed transactional state; never leaks credentials, internal claim tokens, or unrelated customer PII.
- **Errors:** `401 INVALID_TOKEN`, `403 ACCESS_DENIED`, `404 ORDER_NOT_FOUND`.

### `API-04` — `POST /api/orders/{id}/status` *(Mandatory — NOT `PUT`/`PATCH`)*

- **Request:** `{ "status": "ACCEPTED" }` (enum: `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`).
- **Response (`200 OK`):** Returns updated `OrderResponse` (`id`, `status`, `total`, `payment_status`, `rider_id`).
- **Transition Matrix:**

| Transition | Authorized Actor | Preconditions | Atomic DB Effects |
|---|---|---|---|
| `PLACED → ACCEPTED` | Associated `RESTAURANT` | `payment_status == SUCCEEDED` (`409 PAYMENT_REQUIRED_FOR_ACCEPTANCE` otherwise) | Lock order, verify payment, update status + `accepted_at`, write history |
| `ACCEPTED → READY` | Associated `RESTAURANT` | Current `ACCEPTED` | Lock order, set `READY` + `ready_at`, write history, **insert `dispatch_jobs (PENDING)` in same TX** (zero rider discovery in HTTP call!) |
| `READY → PICKED_UP` | Active assigned `RIDER` | Active assignment owned by caller | Lock order, set `PICKED_UP` + `picked_up_at`, write history |
| `PICKED_UP → DELIVERED` | Active assigned `RIDER` | Active assignment owned by caller | Lock order, set `DELIVERED` + `delivered_at`, conditional `UPDATE delivery_assignments ... WHERE ended_at IS NULL` (**`V5` trigger releases `active_orders` once — NO Java decrement!**), write history, post-commit `delivered` SSE |
| `PLACED → CANCELLED` | Owner `CUSTOMER` / `RESTAURANT` / `ADMIN` *(Proposed)* | Pre-pickup (`FR-024`) | Cancel pending offers & jobs, close active assignment if any (`V5` trigger releases once), write history, post-commit `cancelled` SSE |
| `ACCEPTED / READY → CANCELLED` | Associated `RESTAURANT` / `ADMIN` *(Proposed)* | Pre-pickup (`FR-024`) | Same atomic cleanup; refund policy unresolved |

- **Repeated `DELIVERED`:** Idempotent no-op returning `200 OK` when already `DELIVERED` by the same historically assigned rider — **never** decrements capacity twice!
- **All other transitions** (e.g., `PLACED → READY`, `PICKED_UP → CANCELLED`, `DELIVERED → *`): rejected with `409 INVALID_ORDER_TRANSITION`.
- **Errors:** `400 VALIDATION_ERROR`, `401 INVALID_TOKEN`, `403 ACCESS_DENIED`, `404 ORDER_NOT_FOUND`, `409 INVALID_ORDER_TRANSITION` / `PAYMENT_REQUIRED_FOR_ACCEPTANCE`.

---

## 7. Payment API

### `API-05` — `POST /api/payments/webhook` *(Mandatory)*

- **Full specification:** [03-webhook-specification.md](03-webhook-specification.md).
- **Auth:** `X-Signature: t=<unix_seconds>,v1=<hex_signature>` over `timestamp + "." + rawBody` using `PAYMENT_WEBHOOK_SECRET` (mock eval secret: `whsec_aiopen_r2_test`; **never** reused in production). No JWT required.
- **Replay policy (selected consistently across docs, OpenAPI, Postman):**
  - Identical retry (`same provider + event_id + same payload_hash`) → **`200 OK` idempotent acknowledgement** with current `order_id` & `payment_status` (zero repeated business effect).
  - Conflicting reuse (`same provider + event_id + different payload_hash`) → **`409 DUPLICATE_PAYMENT_EVENT`**.
  - Different `event_id` for an already-`SUCCEEDED` order → **`200 OK` no-op** (payment remains `SUCCEEDED`, no duplicate event emission). *(See unresolved evaluator question on `409` vs `200` for identical replay.)*
- **Invariants:** Cannot reopen a `CANCELLED` order (`409 INVALID_ORDER_TRANSITION`); never auto-marks `ACCEPTED`.

---

## 8. Rider Location API

### `API-06` — `POST /api/riders/{id}/location` *(Mandatory)*

- **Authorization:** `RIDER` Bearer JWT with `path.id == JWT.actor_id` (else `403 ACCESS_DENIED`).
- **Request:** `{ "lat": 22.5726, "lng": 88.3639 }` *(server ignores/forbids client timestamp as authoritative freshness)*.
- **Validation:** Finite IEEE-754 numbers (reject `NaN`/`Infinity`); `lng ∈ [-180, 180]`; **`lat ∈ [-85.05112878, 85.05112878]`** (Redis GEO Web Mercator limit — reconciled with PostgreSQL WGS84 `[-90, 90]`).
- **Response (`200 OK`):** `{ "updated_at": "2026-12-24T10:30:00Z" }` (trusted server UTC time).
- **Operational constants:** Update interval **`5 s`**; offline cutoff **`age >= 60 s` (`60000 ms`)**. Coordinates (`riders:geo`, **`lon` before `lat`**) and freshness (`riders:last_seen`) update atomically via Redis Lua script. Availability requires **both** fresh ping **and** `enabled && active_orders < capacity` in PostgreSQL.
- **Errors:** `400 INVALID_COORDINATES` / `VALIDATION_ERROR`, `401 INVALID_TOKEN`, `403 ACCESS_DENIED`, `404 RIDER_NOT_FOUND`, `503 SERVICE_UNAVAILABLE` (Redis down).

---

## 9. Delivery Offer API

### `API-07` — `GET /api/riders/{id}/offers` *(Mandatory)*

- **Authorization:** `RIDER` Bearer JWT with `path.id == JWT.actor_id`.
- **Filtering:** Returns only `delivery_offers` where `rider_id = :id AND status = 'PENDING' AND expires_at > clock_timestamp()`. Expired offers are **excluded immediately** even before the expiration sweeper marks them `EXPIRED`.
- **Response (`200 OK` — exact mandatory keys `offers`, `offer_id`, `order_id`):**
```json
{
  "offers": [
    { "offer_id": "<offer-uuid>", "order_id": "<order-uuid>" }
  ]
}
```
  When no valid offers exist, return `200 OK` with **`{ "offers": [] }`** (never `404`).
- **Errors:** `401 INVALID_TOKEN`, `403 ACCESS_DENIED`, `404 RIDER_NOT_FOUND`.

### `API-08` — `POST /api/riders/{id}/offers/{offerId}/accept` *(Mandatory)*

- **Authorization:** `RIDER` Bearer JWT with `path.id == JWT.actor_id` and `offer.rider_id == path.id`.
- **Request body:** None required.
- **Response (`200 OK`):**
```json
{
  "order_id": "<order-uuid>",
  "rider_id": "<rider-uuid>",
  "offer_id": "<offer-uuid>"
}
```
- **Nine acceptance checks (inside TX locking `Order → Offer → Rider`):**
  1. Valid rider JWT. 2. `path.id == JWT.actor_id`. 3. `offer.rider_id == path.id`. 4. `offer.status == 'PENDING'`. 5. **`clock_timestamp() < offer.expires_at`** *(post-lock wall-clock check — NOT `NOW()`!)*. 6. `order.status == 'READY'`. 7. Rider enabled & fresh (`last_seen < 60 s` checked prior/around lock; never hold lock across Redis I/O!). 8. Capacity available. 9. Zero active assignment (`uq_active_order`).
- **Capacity ownership (`ADR-015`):** Updating offer → `ACCEPTED` and inserting `delivery_assignments` invokes the **`V5` `assignment_load` trigger**, which atomically increments `riders.active_orders` or raises `SQLSTATE P7001` (`409 RIDER_CAPACITY_EXCEEDED`). **No Java-side capacity increment.**
- **Order status:** Accepting an offer leaves `orders.status = 'READY'` until physical pickup.
- **Duplicate acceptance:** If the same rider retries an already-`ACCEPTED` offer with its existing active assignment, return **`200 OK`** with the same `{ order_id, rider_id, offer_id }` — **zero** second assignment or slot allocation.
- **Errors:** `401`, `403 ACCESS_DENIED`, `404 OFFER_NOT_FOUND` / `RIDER_NOT_FOUND`, `409 OFFER_EXPIRED` / `RIDER_CAPACITY_EXCEEDED` / `RIDER_OFFLINE` / `ORDER_ALREADY_ASSIGNED` / `INVALID_ORDER_TRANSITION`.

---

## 10. Live Tracking API

### `API-09` — `GET /api/orders/{id}/track` *(Mandatory)*

- **Full specification:** [04-sse-specification.md](04-sse-specification.md).
- **Auth:** `CUSTOMER` owner (`order.customer_id == JWT.actor_id`; `ADMIN` monitoring optional per ACM). Tokens in `Authorization` header only — **never** query strings.
- **Stream:** `200 OK`, `Content-Type: text/event-stream`, `Cache-Control: no-cache`, immediate `snapshot`, 8 event types, zero pinned DB connections, reconnect restores fresh `snapshot`.

---

## 11. AI Support API

### `API-10` — `POST /api/support/ask` *(Mandatory)*

- **Authorization:** `CUSTOMER` Bearer JWT owning `order_id` (checked in PostgreSQL **before** invoking AI provider — never delegate authorization to the model!).
- **Request:**
```json
{
  "order_id": "<order-uuid>",
  "question": "Where is my order?"
}
```
- **Validation:** Valid UUID `order_id`, non-blank `question` (bounded length, e.g., `1..500` chars).
- **Response (`200 OK`):**
```json
{
  "order_id": "<order-uuid>",
  "status": "PICKED_UP",
  "answer": "Your order has been picked up. The estimated remaining delivery time is 8 minutes.",
  "delay_reason": "UNKNOWN"
}
```
  Example assumes actual DB records confirm `PICKED_UP` and `480 s` ETA.
- **Authorized Read-Only Tool Contracts** (strict allowlist, server-bound `order_id`, zero arbitrary SQL, bounded tool-call loop e.g. `<= 3` iterations):
  - `getOrderStatus()` — `orders.status`, lifecycle timestamps, `payments.status`
  - `getDeliveryDetails()` — active `delivery_assignments`, rider presence state (no private rider PII)
  - `getEstimatedArrival()` — current `HaversineEtaCalculator` seconds (if assigned & fresh)
  - `getDispatchHistory()` — `dispatch_jobs` / `delivery_offers` counts & terminal statuses
  - `getDelayReason()` — deterministic evidence-based `DelayReason` classification
- **Delay Reason Evidence Mapping:**

| `delay_reason` | Required Confirmed Evidence | Available in `V1`–`V6` / Redis? |
|---|---|---|
| `PAYMENT_PENDING` | `payments.status = 'PENDING'` | Yes (`payments`) |
| `RESTAURANT_PREPARATION` | `ACCEPTED` duration exceeds configured threshold | Yes (`orders.accepted_at`, `order_status_history`) |
| `NO_AVAILABLE_RIDER` | Recorded `NO_AVAILABLE_RIDER` in `dispatch_jobs.last_error` | Yes *(requires worker error convention)* |
| `RIDER_ACCEPTANCE_TIMEOUT` | `delivery_offers` rows with `status = 'EXPIRED'` | Yes (`delivery_offers`) |
| `RIDER_OFFLINE` | Active rider `last_seen` age `>= 60000 ms` | Yes (`riders:last_seen`) |
| `DELIVERY_DELAY` | `PICKED_UP` duration exceeds configured delivery threshold | Yes (`orders.picked_up_at`) |
| `UNKNOWN` | Insufficient / ambiguous evidence | Default fallback (never fabricate!) |

- **Provider Outage / Grounding Fallback:** Timeout (`e.g., 10 s`), HTTP `429`/`5xx`, or `GroundingValidator` mismatch discards AI prose and returns a deterministic evidence-based `200 OK` answer built strictly from verified DB state (or `503 SERVICE_UNAVAILABLE` if PostgreSQL itself is unreachable).
- **Errors:** `400 VALIDATION_ERROR`, `401 INVALID_TOKEN`, `403 ACCESS_DENIED`, `404 ORDER_NOT_FOUND`, `503 SERVICE_UNAVAILABLE`.

---

## 12. Request Validation

Proposed Java `record` DTOs (all external JSON serialized as `snake_case`, Java fields `camelCase`; **no Java DTO files created in Phase 08**):

| Java Record DTO | Key Validated Fields |
|---|---|
| `Coordinates` | `@NotNull Double lat` (`[-85.05112878, 85.05112878]`, finite), `@NotNull Double lng` (`[-180, 180]`, finite) |
| `CreateActorsRequest` | `@Min(0) int riders`, `restaurants`, `customers`; `@Valid @NotNull Coordinates near`; `@Min(1) int riderCapacity` |
| `CreateActorsResponse` | `List<RiderActorResponse> riders`, `List<ActorResponse> restaurants`, `List<ActorResponse> customers` |
| `OrderItemRequest` | `@NotBlank @Size(max=200) String name`, `@Min(1) int quantity`, `@Min(0) long unitPrice` |
| `CreateOrderRequest` | `@NotNull UUID restaurantId`, `@NotEmpty @Valid List<OrderItemRequest> items`, `@Valid @NotNull Coordinates deliveryLocation` |
| `OrderResponse` | `UUID id`, `OrderStatus status`, `long total`, `PaymentStatus paymentStatus`, `UUID riderId` *(nullable)* |
| `UpdateOrderStatusRequest` | `@NotNull OrderStatus status` *(rejects `PLACED` as target)* |
| `LocationRequest` | `@Valid` / `lat`, `lng` finite & Redis GEO bounded |
| `LocationResponse` | `Instant updatedAt` |
| `DeliveryOfferResponse` | `UUID offerId`, `UUID orderId` |
| `OfferListResponse` | `List<DeliveryOfferResponse> offers` |
| `AcceptOfferResponse` | `UUID orderId`, `UUID riderId`, `UUID offerId` |
| `PaymentWebhookRequest` | `@NotBlank String id`, `@NotBlank String type`, `@Valid @NotNull PaymentWebhookData data` (`orderId`, `amount > 0`) |
| `PaymentWebhookResponse` | `UUID orderId`, `PaymentStatus paymentStatus` |
| `TrackingResponse` | `orderId`, `status`, nullable `riderId`, `lat`, `lng`, `etaSeconds`, `delayReason`, `updatedAt` |
| `SupportRequest` | `@NotNull UUID orderId`, `@NotBlank @Size(max=500) String question` |
| `SupportResponse` | `UUID orderId`, `OrderStatus status`, `String answer`, `DelayReason delayReason` |
| `ApiError` | `Instant timestamp`, `int status`, `String code`, `String message`, `String path`, `String requestId` (`request_id` JSON) |

Reject unknown/non-finite numeric values (`NaN`, `Infinity`), integer overflow (`Math.addExact`/`Math.multiplyExact`), malformed UUIDs (`400`), oversized collections/strings, and server-controlled mass-assignment fields.

---

## 13. Response Structure

All successful responses return **bare JSON objects matching exact evaluator top-level properties** — **never** wrap responses in `{ "success": true, "data": ... }` or `{ "result": ... }`. Nullable fields (`rider_id`, `eta_seconds`) serialize explicitly as `null` where specified.

---

## 14. HTTP Status Codes

| Status | Meaning | Typical Tomato Live Usage |
|---:|---|---|
| `200` | OK | Retrieval, status update, offer list (`[]`), offer accept, location ping, webhook ok/identical replay, AI answer, SSE open |
| `201` | Created | New order created via `POST /api/orders` (with `Location` header) |
| `400` | Bad Request | Validation failure, missing `Idempotency-Key`, invalid coords, malformed JSON/UUID |
| `401` | Unauthorized | Missing/invalid/expired JWT, missing/invalid webhook signature, stale webhook timestamp |
| `403` | Forbidden | Role mismatch, cross-user BOLA, `EVAL_ENABLED=false` |
| `404` | Not Found | Order, rider, offer, or restaurant not found |
| `405` | Method Not Allowed | e.g., `PUT`/`PATCH` on `/api/orders/{id}/status` |
| `409` | Conflict | Illegal transition, unpaid acceptance, idempotency hash mismatch, amount mismatch, conflicting event ID, expired offer, full capacity, already assigned, rider offline |
| `415` | Unsupported Media Type | Non-`application/json` on JSON endpoints |
| `429` | Too Many Requests | Optional rate limiting (`B3`) |
| `500` | Internal Server Error | Unexpected unhandled exception |
| `503` | Service Unavailable | Transient PostgreSQL / Redis / dependency outage |

---

## 15. Error Handling

All pre-stream HTTP errors use the uniform `ApiError` JSON contract (`request_id` in external JSON, **never** `requestId`). Full code-to-status mapping, Spring Security handlers, and SSE post-stream error behavior live in [02-error-specification.md](02-error-specification.md).

---

## 16. Idempotency

| Scenario | Behavior | Status |
|---|---|---:|
| First request (`customer A`, key `K`, body `B1`) | Claims key via `INSERT ... ON CONFLICT DO NOTHING`, creates order/payment/history, saves `response_body` + `response_status=201` in one TX (`V2` deferred FK) | `201` |
| Same `customer A`, key `K`, equivalent `B1` | Returns stored `response_body` with original `order.id` and `201` (zero second order) | `201` |
| Same `customer A`, key `K`, different `B2` | Detects SHA-256 `request_hash` mismatch | `409 IDEMPOTENCY_CONFLICT` |
| Different `customer B`, same key `K`, any body | Completely independent (`UNIQUE (customer_id, idempotency_key)`) | `201` |
| Failed creation TX | PostgreSQL rolls back both order and claimed key — key remains usable | `4xx`/`5xx` |

`jsonb` storage preserves **semantic JSON equivalence** (not exact original whitespace).

---

## 17. API Testing

- **Postman v2.1 Collection:** [Tomato-Live.postman_collection.json](../../postman/Tomato-Live.postman_collection.json) preserves the 21-request end-to-end workflow (incl. bounded async dispatch polling, matching-offer rider selection, dynamic HMAC-SHA256 pre-request signing, separate SSE note) plus a dedicated **Edge & Negative Cases** folder.
- **SSE CLI check (Windows PowerShell):** See [04-sse-specification.md](04-sse-specification.md#5-manual-windows-verification-pending-implementation).
- **Runtime execution status:** **PENDING** — no Spring Boot server exists yet.

---

## 18. Technical Walkthrough Preparation

Concise answers grounded strictly in the implemented Phase 07 DB foundation and proposed Phase 08 API contracts:

1. **Why define API contracts before implementation?** Locks exact paths, headers, JSON fields, and status codes across backend code, OpenAPI, and Postman before writing controllers, avoiding rework against the evaluator.
2. **Why preserve exact unversioned evaluator paths?** Automated graders call fixed routes like `/api/orders/{id}/status`; adding `/v1` or renaming `POST` to `PATCH` breaks evaluation immediately.
3. **Why `snake_case` externally and `camelCase` internally?** Follows idiomatic REST/JSON conventions (`order_id`, `request_id`) and matches PostgreSQL column names while preserving Java naming standards via Jackson mapping.
4. **Why customer-scoped idempotency keys?** Prevents cross-customer key collisions or order enumeration (`customer_id` comes from JWT, enforced by `UNIQUE(customer_id, idempotency_key)`).
5. **How does `/api/eval/actors` create authenticated actors?** Gated by `EVAL_ENABLED`, persists unique users/profiles in one PostgreSQL TX, optionally seeds Redis after commit, and mints role-scoped JWTs containing each profile's `actor_id`.
6. **Why must payment succeed before restaurant acceptance?** Enforces `BR-03` so restaurants never cook unpaid orders (`409 PAYMENT_REQUIRED_FOR_ACCEPTANCE`).
7. **Why does `READY` return before rider assignment?** Marking `READY` atomically commits the status and a `dispatch_jobs` row; async workers match riders off the HTTP thread (`BR-05`, `BR-06`).
8. **Why return `{ "offers": [] }` (`200`) instead of `404`?** The rider resource exists and is authorized; having zero currently active offers is a normal empty collection state.
9. **How is offer expiration enforced?** `delivery_offers` enforces `expires_at = created_at + 30s` and `accepted_at < expires_at` in PostgreSQL; acceptance checks `clock_timestamp()` **after** acquiring row locks so lock waits cannot slip past expiry.
10. **Why verify webhook signatures against raw bytes?** Re-serializing JSON alters whitespace/key order/numbers, breaking HMAC-SHA256 verification and exposing the parser to unauthenticated payloads.
11. **Why do JWT roles not replace resource ownership?** A valid `CUSTOMER` or `RIDER` token still must not access another user's order, offer, or location (`BOLA` defense, `NFR-028`).
12. **Why HTTP `409` for business-state conflicts?** Distinguishes valid authenticated requests colliding with current server state (expired offer, full capacity, unpaid accept, payload mismatch) from syntax errors (`400`) or auth failures (`401`/`403`).
13. **How does SSE recover after disconnection?** Clients reconnect with Bearer auth (`fetch()` streaming) and receive a fresh authoritative `snapshot` from PostgreSQL + Redis rather than relying on an unbacked durable `Last-Event-ID` log.
14. **How does AI support prevent hallucination?** Enforces ownership before calling the model, exposes strictly allowlisted read-only tools, validates claims via `GroundingValidator`, classifies unknown causes as `UNKNOWN`, and falls back deterministically on outages.
15. **Why keep OpenAPI, backend code, and Postman synchronized?** Prevents drift across automated grading, interactive `/docs` exploration, and regression testing — one contract, three verified views.
