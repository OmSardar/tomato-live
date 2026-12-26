# Tomato Live — Error Specification

> **Status:** Phase 08 contract specification (proposed; Spring Boot `GlobalExceptionHandler` not yet implemented).

## 1. Standard Error Payload (`ApiError`)

Every pre-stream HTTP error (`4xx`/`5xx`) returns JSON using **`snake_case` external keys** (`request_id`, **not** `requestId`):

```json
{
  "timestamp": "2026-12-24T10:30:00Z",
  "status": 409,
  "code": "OFFER_EXPIRED",
  "message": "The delivery offer has expired.",
  "path": "/api/riders/<rider-id>/offers/<offer-id>/accept",
  "request_id": "req-102"
}
```

| Field | Type | Required | Description |
|---|---|---|---|
| `timestamp` | `string` (`date-time` UTC) | Yes | Server time error was generated |
| `status` | `integer` | Yes | Matching HTTP status code |
| `code` | `string` (`UPPER_SNAKE_CASE`) | Yes | Stable machine-readable error identifier |
| `message` | `string` | Yes | Safe, human-readable message (no internals) |
| `path` | `string` | Yes | Request URI path |
| `request_id` | `string` | Yes | Correlation ID from `X-Request-Id` or server-generated UUID |

---

## 2. Complete Error Code Inventory

| Error Code | HTTP Status | Trigger / Scenario | Safe Client Message Example |
|---|---:|---|---|
| `VALIDATION_ERROR` | `400` | Invalid JSON, missing required field, blank name, non-positive qty, oversized question, bad enum/UUID | `"One or more request fields are invalid."` |
| `IDEMPOTENCY_KEY_REQUIRED` | `400` | Missing or blank `Idempotency-Key` header on `POST /api/orders` | `"Idempotency-Key header is required."` |
| `INVALID_COORDINATES` | `400` | `NaN`/`Infinity`, `lng` outside `[-180, 180]`, or `lat` outside Redis GEO `[-85.05112878, 85.05112878]` | `"Coordinates must be finite and within supported geographic bounds."` |
| `INVALID_TOKEN` | `401` | Missing, malformed, wrong-issuer, wrong-algorithm, or expired Bearer JWT | `"Authentication token is missing or invalid."` |
| `INVALID_SIGNATURE` | `401` | Missing, malformed, or mismatched `X-Signature` HMAC-SHA256 header | `"Webhook signature verification failed."` |
| `STALE_WEBHOOK` | `401` | Webhook timestamp `t` outside configured replay tolerance window (proposed `±5 min`) | `"Webhook timestamp is outside the accepted tolerance window."` |
| `ACCESS_DENIED` | `403` | Role mismatch, BOLA cross-customer/rider/restaurant access, or `EVAL_ENABLED=false` | `"Access to this resource is denied."` |
| `ORDER_NOT_FOUND` | `404` | Order UUID does not exist | `"Order not found."` |
| `RIDER_NOT_FOUND` | `404` | Rider UUID does not exist | `"Rider not found."` |
| `OFFER_NOT_FOUND` | `404` | Delivery offer UUID does not exist | `"Delivery offer not found."` |
| `RESTAURANT_NOT_FOUND` | `404` | Restaurant UUID does not exist on order creation | `"Restaurant not found."` |
| `METHOD_NOT_ALLOWED` | `405` | Unsupported HTTP verb (e.g., `PUT`/`PATCH` on `/api/orders/{id}/status`) | `"HTTP method is not supported for this endpoint."` |
| `INVALID_ORDER_TRANSITION` | `409` | Illegal status transition, cancelled order action, or late webhook on cancelled order | `"The requested order status transition is not allowed."` |
| `IDEMPOTENCY_CONFLICT` | `409` | Same customer reused `Idempotency-Key` with a different canonical request hash | `"Idempotency-Key was already used with a different request payload."` |
| `PAYMENT_REQUIRED_FOR_ACCEPTANCE` | `409` | Restaurant attempted `PLACED → ACCEPTED` while payment is not `SUCCEEDED` | `"Order payment must succeed before restaurant acceptance."` |
| `PAYMENT_AMOUNT_MISMATCH` | `409` | Webhook `data.amount` does not match `orders.total` | `"Payment amount does not match the expected order total."` |
| `DUPLICATE_PAYMENT_EVENT` | `409` | Same `(provider, event_id)` replayed with a **different `payload_hash`** *(identical retries return `200 OK`; see [03-webhook-specification.md](03-webhook-specification.md))* | `"Event identifier was already processed with a conflicting payload."` |
| `OFFER_EXPIRED` | `409` | Offer acceptance arrived after or acquired DB lock at/after `expires_at` (`30 s`) | `"The delivery offer has expired."` |
| `RIDER_CAPACITY_EXCEEDED` | `409` | `V5` trigger raised `SQLSTATE P7001` (`active_orders == capacity` or rider disabled) | `"Rider has no available delivery capacity."` |
| `RIDER_OFFLINE` | `409` | Rider `last_seen` is missing or `>= 60 s` old during offer acceptance eligibility check | `"Rider location is stale or offline."` |
| `ORDER_ALREADY_ASSIGNED` | `409` | Competing rider already holds active assignment (`uq_active_order` / `23505`) | `"Order already has an active rider assignment."` |
| `UNSUPPORTED_MEDIA_TYPE` | `415` | Request missing `Content-Type: application/json` on JSON endpoints | `"Content-Type must be application/json."` |
| `RATE_LIMIT_EXCEEDED` | `429` | Optional rate limiter tripped (`B3`) | `"Too many requests. Please retry later."` |
| `INTERNAL_SERVER_ERROR` | `500` | Unhandled application defect or unexpected DB consistency error (`P7002`/`P7003`/`P7004`) | `"An unexpected error occurred."` |
| `SERVICE_UNAVAILABLE` | `503` | Transient PostgreSQL, Redis, or external dependency failure | `"A required dependency is temporarily unavailable."` |

---

## 3. Security Filter & Handler Alignment

- `CustomAuthenticationEntryPoint` returns `401` with `ApiError` (`INVALID_TOKEN`) for missing/invalid JWTs before entering controllers.
- `CustomAccessDeniedHandler` returns `403` with `ApiError` (`ACCESS_DENIED`) for RBAC denials.
- `GlobalExceptionHandler` (`@RestControllerAdvice`) translates validation errors, domain exceptions, `DataIntegrityViolationException`, and `P7001` (`409 RIDER_CAPACITY_EXCEEDED`) safely.
- **Database exception hygiene:** Never return raw SQL text, PostgreSQL constraint names, stack traces, secrets, API keys, or existence of another customer's private data.

---

## 4. Errors During Active SSE Streams

Once `GET /api/orders/{id}/track` sends `HTTP/1.1 200 OK` (`Content-Type: text/event-stream`), **HTTP status codes and JSON `ApiError` bodies cannot replace the response**.
- **Pre-stream failures** (missing JWT, invalid order ID, BOLA denial) return normal `401`/`403`/`404` `ApiError` JSON **before** opening the stream.
- **Mid-stream failures** (internal error, slow client, server shutdown, proxy timeout) close the emitter cleanly without appending corrupted JSON; clients detect disconnection and reconnect via `GET /api/orders/{id}/track` to receive a fresh authoritative `snapshot`.
- **Stale rider location** emits a valid SSE event (`event: rider_offline`) rather than tearing down the stream.
