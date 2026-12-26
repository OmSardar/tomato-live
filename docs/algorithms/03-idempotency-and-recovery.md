# Algorithm 03 — Idempotency, Worker Crash Recovery & Concurrency Testing

> **Status:** Phase 09 specification (application tests planned; live DB execution pending Docker Desktop startup). Aligned with `V2__orders.sql`, `V4__dispatch.sql`, `V6__indexes.sql`, and `API-02`.

Covers **Tasks 9.9, 9.10, and 9.20**.

---

## 1. Task 9.10 — Customer-Scoped Idempotent Order Creation

### Objective & Preconditions
Ensure `POST /api/orders` creates **at most one order** per `(customer_id, idempotency_key)` even under `100` concurrent identical retries, replays the original `201` response on equivalent retries, rejects changed payloads with `409 IDEMPOTENCY_CONFLICT`, and never leaves unusable keys after rolled-back failures (`INV-10`).

### Canonical Request Fingerprint vs. Raw-Body Webhook HMAC
- **Order idempotency:** Hash the **validated, canonicalized request DTO** (normalized UTF-8 strings, exact `restaurant_id`, ordered/normalized `items`, coordinates rounded/formatted canonically) with SHA-256 — equivalent JSON payloads with different whitespace or key order produce the **same** fingerprint!
- **Payment webhook HMAC (Task 9.12):** Must hash the **exact original raw HTTP bytes** (`t.<rawBody>`) — never canonicalize or re-serialize!

### Algorithm (Claim-Before-Order with Deferred Foreign Key — NO Read-Before-Insert!)
```sql
-- Inside TX-1 (READ COMMITTED):
-- Step A: Generate orderId = UUID.randomUUID() in Java first.
INSERT INTO idempotency_records (customer_id, idempotency_key, request_hash, order_id)
VALUES (:customerId, :idempotencyKey, :requestHash, :orderId)
ON CONFLICT (customer_id, idempotency_key) DO NOTHING
RETURNING order_id;
```
1. **If 1 row returned (winner):**
   - Insert `orders` (using the exact same `:orderId`, `total` computed via `Math.multiplyExact`/`Math.addExact`), `order_items` (`>= 1`), `payments (status='PENDING', amount=total, currency='INR')`, and `order_status_history (NULL → PLACED)`.
   - Serialize original `OrderResponse` (`201`) to `response_body` (`jsonb`) and `response_status = 201` on `idempotency_records`.
   - `COMMIT` — deferred FK `(order_id, customer_id) → orders(id, customer_id)` (`V2`) is verified at commit! If anything throws beforehand, **both** order and claimed key roll back cleanly.
2. **If 0 rows returned (conflict):**
   - PostgreSQL blocks `ON CONFLICT` until an uncommitted winner either commits or rolls back.
   - Read committed row (`SELECT request_hash, response_body, response_status FROM idempotency_records WHERE customer_id = :c AND idempotency_key = :k`). *(Note: if the concurrent winner rolled back, retry the claim once!)*
   - If `existing.request_hash == requestHash` → return `existing.response_body` with `existing.response_status` (`201`).
   - Else → throw `409 IDEMPOTENCY_CONFLICT`.

### Behavior Matrix
| Scenario | Outcome |
|---|---|
| New `(customer, key)` | Creates 1 order + 1 payment + stores `201` response |
| Same `(customer, key)`, equivalent payload | Replays stored `201` response (`same order.id`) |
| Same `(customer, key)`, different payload | `409 IDEMPOTENCY_CONFLICT` |
| `100` concurrent identical requests | `1` winner commits; `99` replay winner's `201` |
| First TX rolls back | Claimed key rolls back too; subsequent valid request succeeds |
| Customer A & B use same key | Independent (`UNIQUE(customer_id, idempotency_key)`) |

### Java 21 Reference Snippet (Canonical Hash)
```java
String computeOrderFingerprint(UUID restaurantId, List<OrderItemInput> items, double lat, double lng) {
    StringBuilder canonical = new StringBuilder();
    canonical.append(restaurantId).append('|')
             .append(String.format(Locale.ROOT, "%.7f,%.7f", lat, lng));
    // Preserve item order or sort canonically if order is semantically irrelevant (documented: sort by name+unitPrice+qty).
    items.stream()
         .sorted(Comparator.comparing(OrderItemInput::name)
                           .thenComparingLong(OrderItemInput::unitPrice)
                           .thenComparingInt(OrderItemInput::quantity))
         .forEach(i -> canonical.append('|').append(i.name().trim())
                                .append(':').append(i.quantity())
                                .append(':').append(i.unitPrice()));
    byte[] hash = sha256(canonical.toString().getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(hash);
}
```
*Note: `jsonb` preserves semantic JSON equivalence, not original client whitespace.*

---

## 2. Task 9.9 — Lease-Based Worker Crash Recovery & Claim-Token Fencing

### Delivery Guarantee
```text
At-least-once job processing
  +
Idempotent, claim-token-fenced transactional business effects
```
*(Never claim exactly-once infrastructure-level delivery.)*

### Schema Columns Verified (`V4__dispatch.sql`)
`id`, `order_id`, `status`, `attempt_count`, `available_at`, `claimed_at`, `claim_expires_at`, `claim_token`, `last_error`, `created_at`, `updated_at`.

- `PENDING` `CHECK`: requires `claimed_at IS NULL AND claim_token IS NULL AND claim_expires_at IS NULL`.
- `PROCESSING` `CHECK`: requires all three non-null, `claim_expires_at > claimed_at`, and `attempt_count > 0`.

### Recovery Sweeper SQL (`ix_recovery`: `claim_expires_at WHERE status = 'PROCESSING'`)
```sql
WITH expired AS (
    SELECT id
    FROM dispatch_jobs
    WHERE status = 'PROCESSING'
      AND claim_expires_at < clock_timestamp()
    ORDER BY claim_expires_at
    LIMIT 50
    FOR UPDATE SKIP LOCKED
)
UPDATE dispatch_jobs AS jobs
SET status           = 'PENDING',
    claimed_at       = NULL,
    claim_expires_at = NULL,
    claim_token      = NULL,
    available_at     = clock_timestamp(),
    last_error       = 'LEASE_EXPIRED_RECOVERED',
    updated_at       = clock_timestamp()
FROM expired
WHERE jobs.id = expired.id
RETURNING jobs.id;
```

### Failure Recovery Matrix (All 6 Crash Points)
| Crash Point | Database State | Recovery Outcome |
|---|---|---|
| Immediately after job claim (`TX-2a`) | `PROCESSING`, lease expires in `15 s` | Sweeper resets to `PENDING` (clears token); Worker B reclaims |
| During Redis rider discovery | `PROCESSING`, no DB lock held | Sweeper resets to `PENDING`; Worker B runs fresh discovery |
| During offer creation (pre-commit) | Uncommitted PG TX auto-rolled back | Sweeper recovers job; zero orphan offer |
| Right before `TX-2b` commit | Uncommitted offer & completion rolled back | Sweeper recovers job cleanly |
| After `TX-2b` commit, before worker ack/log | Offer `PENDING` + job `COMPLETED` already committed | Safe! Sweeper ignores `COMPLETED` jobs; offer waits for accept/expire |
| Old Worker A resumes after Worker B reclaims | Worker B holds `claim_token = T2`; A holds stale `T1` | A's guarded `UPDATE ... WHERE claim_token = T1 AND status = 'PROCESSING' AND claim_expires_at > clock_timestamp()` returns **`0` rows** → **A rolls back offer insert too!** |

---

## 3. Complexity Analysis

- **Canonical SHA-256 fingerprint:** `O(k log k + b)` where `k` = item count (sorted canonically) and `b` = canonical byte length.
- **Recovery sweep:** `O(L log P)` index scan over `ix_recovery` where `P` = in-flight `PROCESSING` rows (tiny) and `L` = batch limit (`50`).

## 4. Edge Cases

- `claim_token` uniqueness uses `gen_random_uuid()` (122-bit CSPRNG) — negligible collision probability.
- Re-sending an `Idempotency-Key` **while** the first TX is still uncommitted pauses the duplicate on PostgreSQL's unique index lock rather than throwing a spurious error.
- Never catch `DataIntegrityViolationException` (`23505`) and keep executing SQL in the same aborted PG transaction (`25P02`); use `ON CONFLICT DO NOTHING` or a fresh transaction.

---

## 5. Task 9.20 — Consolidated Concurrency Testing Strategy

Use **JUnit 5 + Testcontainers (real `postgres:17` & `redis:7.4-alpine`) + `ExecutorService` + `CountDownLatch` start barriers + bounded timeouts** — never rely solely on mocked repositories!

| Test Scenario | Workload / Threads | Required Assertion (Zero Violations) | Status |
|---|---|---|---|
| Duplicate order creation | `100` concurrent requests, same `(customer, key)` | Exactly `1` order row, `1` payment row, all return same `id` | **Planned (Phase 10+)** |
| Duplicate payment webhook | `100` concurrent signed identical events | Exactly `1` `payment_events` row, `1` payment effect | **Planned (Phase 10+)** |
| Same-offer acceptance | `50` concurrent attempts | Exactly `1` assignment row, `active_orders == 1` | **Planned (Phase 10+)** |
| Multiple orders, one rider | `50` orders, rider `capacity = 2` | `active_orders <= 2`, consistency audit = `0` rows | **Planned (Phase 10+)** |
| Final capacity slot | `2` competing acceptances (`1/2`) | `1` succeeds (`2/2`), `1` fails (`P7001`/`409`) | **Planned (Phase 10+)** |
| Acceptance vs expiration | Coordinated barrier around `expires_at` | Exactly `1` legal state (`ACCEPTED` OR `EXPIRED`) | **Planned (Phase 10+)** |
| Acceptance vs cancellation | Coordinated barrier on `Order` | Consistent terminal state, `0` leaked slots | **Planned (Phase 10+)** |
| Late accept after lock wait | Hold `Order` lock past `expires_at` | Rejected (`409 OFFER_EXPIRED`), zero assignment | **Planned (Phase 10+)** |
| Duplicate delivery | `20` concurrent `DELIVERED` calls | Exactly `1` capacity release, `active_orders >= 0` | **Planned (Phase 10+)** |
| Concurrent dispatch workers | `10` workers polling `dispatch_jobs` | Disjoint claims, `0` duplicate live offers/jobs | **Planned (Phase 10+)** |
| Worker crash recovery | Expire `claim_expires_at` on `PROCESSING` | Sweeper clears claim fields (`PENDING`), job reclaimed | **Planned (Phase 10+)** |
| Stale worker execution | Reclaim `T2`, then run `T1` write TX | `T1` affects `0` rows & rolls back offer insert | **Planned (Phase 10+)** |
| Evaluation simulation | `300` orders, `100` riders | `0` violations across `INV-01`–`INV-12` + audit query `0` rows | **Planned (Phase 10+)** |

**Deterministic Unit Tests (Planned):** `59 s` vs `60 s` freshness boundary, candidate filtering & tie-break, backoff overflow/cap, `OrderTransitionPolicy` matrix, Haversine test vectors, ETA dry runs, HMAC-SHA256 verification vectors, delay classification priority, and SSE BOLA/reconnect behavior.

*Current execution note:* Docker Desktop daemon is stopped locally and no Spring Boot project exists yet, so all application-dependent and multi-connection tests above are honestly marked **Planned / Blocked**.

## 6. References
`V2__orders.sql`, `V4__dispatch.sql`, `V6__indexes.sql`, `checks/smoke.sql`, `ADR-004`, `ADR-005`, `ADR-014`, `01-api-contract.md`.
