# Tomato Live — Payment Webhook Specification

> **Status:** Phase 08 contract specification (no Spring Boot controller implemented yet).

## 1. Endpoint Overview

- **Method & Path:** `POST /api/payments/webhook` (`API-05`)
- **Caller:** External Mock Payment Provider
- **Authentication:** **HMAC-SHA256 signature only** (no Bearer JWT required or inherited!)
- **Secret Environment Variable:** `PAYMENT_WEBHOOK_SECRET`
- **Competition Mock Test Secret:** `whsec_aiopen_r2_test` *(public evaluation secret only — **never** reuse in production or for JWT signing!)*

---

## 2. Headers & Request Body

```http
POST /api/payments/webhook HTTP/1.1
Content-Type: application/json
X-Signature: t=1798099200,v1=<64-lowercase-hex-chars>
```

```json
{
  "id": "evt_payment_001",
  "type": "payment.succeeded",
  "data": {
    "order_id": "<order-uuid>",
    "amount": 35000
  }
}
```

| Field | Type | Required | Constraints |
|---|---|---|---|
| `id` | `string` | Yes | Non-blank provider event ID (scoped per `provider` in `payment_events` PK) |
| `type` | `string` | Yes | `payment.succeeded` (mandatory); `payment.failed` (optional/provider-dependent) |
| `data.order_id` | `string` (`uuid`) | Yes | Existing order UUID |
| `data.amount` | `integer` (`int64`) | Yes | Strictly positive minor currency units (`> 0`); must equal `orders.total` |

---

## 3. HMAC-SHA256 Signature Algorithm

1. **Preserve exact raw HTTP body bytes** (`byte[]`) *before* any JSON parsing or re-serialization.
2. **Parse `X-Signature`:** Require exactly `t=<unix_seconds>` and `v1=<hex_signature>` components (reject missing/duplicate/malformed components with `401 INVALID_SIGNATURE`).
3. **Validate timestamp (`t`):** Parse as integer Unix epoch seconds (UTC). Reject if `|serverNowSeconds - t| > toleranceSeconds` (proposed tolerance: **`300` seconds / `5 minutes`** — catches both stale replays and excessively future-dated timestamps) with `401 STALE_WEBHOOK`.
4. **Compute expected digest:**
   ```text
   signedPayload = utf8(t_raw + ".") || rawBodyBytes
   expectedMac   = HMAC-SHA256(utf8(PAYMENT_WEBHOOK_SECRET), signedPayload)
   ```
5. **Decode `v1` as hexadecimal bytes** (64 hex chars → 32 bytes; invalid hex → `401 INVALID_SIGNATURE`).
6. **Compare using constant-time equality** (`MessageDigest.isEqual(expectedMac, providedMac)` — never `String.equals()`).

---

## 4. Processing Sequence

1. Read original raw `byte[]` request body.
2. Parse `X-Signature` header (`401 INVALID_SIGNATURE` if missing/malformed).
3. Validate timestamp `t` tolerance (`401 STALE_WEBHOOK`).
4. Verify HMAC-SHA256 in constant time (`401 INVALID_SIGNATURE`).
5. Parse JSON body (`400 VALIDATION_ERROR` if malformed — untrusted JSON is never parsed before step 4!).
6. Validate event `type`, `id`, `order_id`, and `amount > 0` (`400 VALIDATION_ERROR`).
7. Begin PostgreSQL transaction (`READ COMMITTED`).
8. Look up/claim `(provider, event_id)` in `payment_events` (`INSERT ... ON CONFLICT DO NOTHING`):
   - **Row already exists with identical `payload_hash`:** Commit no-op and return **`200 OK`** idempotent acknowledgement (see Section 5).
   - **Row already exists with different `payload_hash`:** Roll back and return **`409 DUPLICATE_PAYMENT_EVENT`**.
9. Lock `orders` (`FOR UPDATE`) and `payments` (`FOR UPDATE`):
   - Order missing → `404 ORDER_NOT_FOUND`.
   - Order `CANCELLED` → `409 INVALID_ORDER_TRANSITION` (late payment **cannot** reopen cancelled orders!).
   - `data.amount != orders.total` → `409 PAYMENT_AMOUNT_MISMATCH` (also backed by `V3` composite FK!).
10. Apply conditional payment transition:
    - If `payments.status` is already `SUCCEEDED` *(different `event_id` replay!)* → keep `SUCCEEDED`, record audit event, commit, return `200 OK` without duplicate `PaymentSucceededEvent`.
    - Otherwise update `status = 'SUCCEEDED'`, `paid_at = clock_timestamp()` (optional `payment.failed`: `PENDING → FAILED` only).
11. Commit and publish `PaymentSucceededEvent` (`AFTER_COMMIT`). Does **NOT** auto-transition `orders.status` to `ACCEPTED`!

---

## 5. Response & Replay Policy

### Success Response (`200 OK`)
```json
{
  "order_id": "<order-uuid>",
  "payment_status": "SUCCEEDED"
}
```

### Status Matrix & Consistent Replay Decision

| Scenario | HTTP Status | Error Code | Notes |
|---|---:|---|---|
| Valid new `payment.succeeded` | `200` | — | Transitions payment `PENDING/FAILED → SUCCEEDED` |
| **Identical replay** (`same event_id` + `same payload_hash`) | **`200`** | — | **Selected policy:** Idempotent ack matching real webhook semantics; zero side effects. *(Flagged as unresolved evaluator question vs. roadmap's alternative `409` proposal.)* |
| **Conflicting replay** (`same event_id` + `different payload_hash`) | **`409`** | `DUPLICATE_PAYMENT_EVENT` | Tampered/conflicting reuse rejected |
| Different `event_id` on already-`SUCCEEDED` order | **`200`** | — | Records event row; zero repeated `PaymentSucceededEvent` |
| Missing or invalid signature | `401` | `INVALID_SIGNATURE` | JSON not parsed; state unchanged |
| Stale or far-future timestamp (`|now - t| > 300s`) | `401` | `STALE_WEBHOOK` | Replay window protection |
| Malformed JSON / invalid event fields | `400` | `VALIDATION_ERROR` | Checked only after HMAC pass |
| Unknown `order_id` | `404` | `ORDER_NOT_FOUND` | Rolls back |
| `data.amount != orders.total` | `409` | `PAYMENT_AMOUNT_MISMATCH` | Rolls back; backed by `V3` composite FK |
| Order already `CANCELLED` | `409` | `INVALID_ORDER_TRANSITION` | Never reopens cancelled order |
