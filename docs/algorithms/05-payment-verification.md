# Algorithm 05 — Payment Webhook HMAC-SHA256 Verification

> **Status:** Phase 09 implementation-ready specification. Aligned strictly with `V3__payments.sql`, [03-webhook-specification.md](../api/03-webhook-specification.md), and `INV-09`. Zero Spring Boot code implemented yet.

Covers **Task 9.12**.

---

## 1. Objective, Inputs & Outputs

Authenticate incoming `POST /api/payments/webhook` calls cryptographically against their **original raw HTTP bytes**, prevent replay tampering and double payment processing, and atomically commit `payment_events` and `payments` updates without reopening cancelled orders or automatically marking orders `ACCEPTED`.

- **Inputs:** Original `byte[] rawBody`, header `X-Signature: t=<unix_seconds>,v1=<64-hex>`, env var `PAYMENT_WEBHOOK_SECRET` (public mock eval secret `whsec_aiopen_r2_test`; **never** hardcoded or reused in production!), configurable `timestampToleranceSeconds` (`300 s` proposed).
- **Outputs:** `200 OK` (`{"order_id": ..., "payment_status": "SUCCEEDED"}`) or structured `ApiError` (`400`, `401`, `404`, `409`).

## 2. Algorithm Steps

1. Read original raw HTTP body bytes (`byte[]`) — **never** parse or re-serialize JSON first!
2. Parse `X-Signature`: require **exactly** `t=<digits>` and `v1=<64 hex chars>` (no duplicate/missing keys → `401 INVALID_SIGNATURE`).
3. Parse `t` safely as `long` epoch seconds; reject if `Math.abs(nowEpochSeconds - t) > toleranceSeconds` → `401 STALE_WEBHOOK` (blocks both stale and far-future timestamps).
4. Compute `signedPayload = utf8(tRaw + ".") || rawBodyBytes`, `HMAC-SHA256(utf8(secret), signedPayload)`.
5. Strictly decode `v1` hex string to `32` bytes (reject non-hex or wrong length).
6. Compare with `MessageDigest.isEqual(expectedMac, providedMac)` (constant time — prevents timing side-channels).
7. Only now parse JSON and validate `id` (non-blank), `type` (`payment.succeeded` mandatory; `payment.failed` optional), `data.order_id` (`UUID`), `data.amount` (`> 0`).
8. Compute SHA-256 `payloadHash` over `rawBodyBytes`.
9. Open PostgreSQL transaction (`READ COMMITTED`):
   - `INSERT INTO payment_events (provider, event_id, order_id, event_type, payload_hash) VALUES ('mock-pay', :id, :orderId, :type, :hash) ON CONFLICT (provider, event_id) DO NOTHING RETURNING event_id`.
   - **If `0` rows inserted (existing event ID):** read existing `payload_hash`. Same hash → commit no-op & return **`200 OK`** idempotently (selected Phase 08 policy!). Different hash → rollback & return **`409 DUPLICATE_PAYMENT_EVENT`**.
   - **If new event ID:** lock `orders` (`FOR UPDATE`), then `payments` (`FOR UPDATE`).
     - Order missing → rollback, `404 ORDER_NOT_FOUND`.
     - `orders.status == 'CANCELLED'` → rollback, `409 INVALID_ORDER_TRANSITION` (never reopens cancelled order!).
     - `data.amount != orders.total` → rollback, `409 PAYMENT_AMOUNT_MISMATCH` (also backed by `V3` composite FK!).
     - If `payments.status == 'SUCCEEDED'` *(distinct `event_id` for already-paid order)* → keep `SUCCEEDED`, commit audit event, return **`200 OK`** (zero duplicate `PaymentSucceededEvent`!).
     - Else update `payments SET status = 'SUCCEEDED', paid_at = clock_timestamp(), updated_at = clock_timestamp()` (optional `payment.failed`: `PENDING → FAILED` only).
10. Commit and publish `PaymentSucceededEvent` (`AFTER_COMMIT`). Does **not** transition `orders.status` to `ACCEPTED`.

## 3. Java 21 Reference Implementation

```java
public final class WebhookVerifier {
    private static final Pattern HEADER_PATTERN =
        Pattern.compile("^t=([0-9]{1,18}),v1=([0-9a-fA-F]{64})$");

    public static void verify(
            byte[] rawBody, String signatureHeader, String secret,
            long nowEpochSeconds, long toleranceSeconds) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new InvalidSignatureException("Missing X-Signature");
        }
        Matcher m = HEADER_PATTERN.matcher(signatureHeader.trim());
        if (!m.matches()) {
            throw new InvalidSignatureException("Malformed X-Signature");
        }
        long timestamp = Long.parseLong(m.group(1));
        if (Math.abs(nowEpochSeconds - timestamp) > toleranceSeconds) {
            throw new StaleWebhookException("Timestamp outside tolerance window");
        }
        byte[] provided = HexFormat.of().parseHex(m.group(2)); // strict 32-byte decode
        byte[] prefix = (m.group(1) + ".").getBytes(StandardCharsets.UTF_8);
        byte[] expected = computeHmacSha256(secret.getBytes(StandardCharsets.UTF_8), prefix, rawBody);
        if (!MessageDigest.isEqual(expected, provided)) {
            throw new InvalidSignatureException("HMAC mismatch");
        }
    }

    private static byte[] computeHmacSha256(byte[] key, byte[] prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(prefix);
            mac.update(body);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
```

## 4. Verification Sequence Diagram

```mermaid
sequenceDiagram
    participant P as Payment Provider
    participant C as Webhook Controller
    participant V as WebhookVerifier
    participant S as PaymentService
    participant DB as PostgreSQL (V3)

    P->>C: POST /api/payments/webhook (rawBody + X-Signature)
    C->>V: verify(rawBody, X-Signature, secret, now, 300s)
    alt Missing / malformed / bad HMAC / stale t
        V-->>P: 401 INVALID_SIGNATURE or STALE_WEBHOOK (JSON not parsed!)
    else Valid signature & timestamp
        C->>S: processVerifiedEvent(rawBody)
        S->>DB: BEGIN + INSERT payment_events ON CONFLICT DO NOTHING
        alt Duplicate (provider, event_id)
            DB-->>S: Existing payload_hash
            S-->>P: 200 OK (same hash) OR 409 DUPLICATE_PAYMENT_EVENT (diff hash)
        else New event_id
            S->>DB: SELECT order FOR UPDATE, payment FOR UPDATE
            S->>DB: Validate not CANCELLED & amount == orders.total
            S->>DB: UPDATE payments SET status='SUCCEEDED', paid_at=clock_timestamp()
            S->>DB: COMMIT (+ AFTER_COMMIT PaymentSucceededEvent)
            S-->>P: 200 OK (order_id, payment_status=SUCCEEDED)
        end
    end
```

## 5. Deterministic Test Vectors *(Non-Production Secret: `whsec_aiopen_r2_test`)*

Payload: `{"id":"evt_payment_001","type":"payment.succeeded","data":{"order_id":"66666666-6666-4666-8666-666666666666","amount":35000}}`

| Case | `t` | Modified? | Expected Hex `v1` (Python-Verified) |
|---|---|---|---|
| Valid | `1798099200` | No | `ab0e68cf4b0aca94f2aab35c2f5b48b024c42cfa43519c33b3e6e450709eca1d` |
| Tampered amount (`100`) | `1798099200` | Yes | `1abb23ba7aa1437a6c4a3c10494ff27f0e1cd16badedbd789aff2420ced3d6a1` |
| Timestamp shifted `+1 s` | `1798099201` | `t` only | `69566c7ce37ec2e23e225e589762eb4cef9d494f57cd1c374ef1e26bf772cb59` |

## 6. Complexity, Edge Cases & Testing

- **Complexity:** `O(n)` time and `O(1)` auxiliary space over `n = rawBody.length` (HMAC streaming via `mac.update`). PostgreSQL `payment_events PK` lookup/insert is separate index cost.
- **Edge cases:** `Long.MIN_VALUE` or overflow timestamp rejected by `{1,18}` regex; `PAYMENT_WEBHOOK_SECRET` missing/blank fails app startup; duplicate distinct `event_id` returns `200` without emitting duplicate `PaymentSucceededEvent`; note `payment_events.order_id` FK requires order/payment existence so an unknown order fails cleanly before commit (log safely without exposing secrets!).
- **Planned tests:** All 13 invalid/boundary cases (missing, malformed, bad hex, bad timestamp, expired `-301 s`, future `+301 s`, modified byte, unsupported type, unknown order, amount mismatch, duplicate identical, conflicting hash, distinct `event_id` on `SUCCEEDED`) + `100`-way concurrent webhook replay IT.

## 7. References
`V3__payments.sql`, `03-webhook-specification.md`, `02-error-specification.md`, `INV-09`, `BR-03`, `BR-14`.
