# Algorithm 02 — Concurrency Control, Invariants & Capacity Safety

> **Status:** Phase 09 implementation-ready specification. Aligned with **`V5__assignments.sql` (`assignment_load` trigger)**, **`ADR-005`**, **`ADR-015`**, and **`API-04`/`API-08`**. **Zero Spring Boot code exists yet; multi-connection concurrency tests remain PENDING Phase 10+.**

Covers **Section 5 (12 Invariants), Tasks 9.5, 9.6, 9.11, and 9.20**.

---

## 1. Fundamental System Invariants (`INV-01` – `INV-12`)

| ID | Invariant | DB-Enforced Guarantee | App-Enforced Responsibility | Race Condition Prevented | Planned Test |
|---|---|---|---|---|---|
| `INV-01` | Order has `≤ 1` active assignment | `uq_active_order` (`delivery_assignments(order_id) WHERE ended_at IS NULL`) | Lock `Order` first; map `23505` → `409 ORDER_ALREADY_ASSIGNED` | Two riders accepting same order | `50` concurrent accepts |
| `INV-02` | `rider.active_orders <= capacity` | `CHECK (active_orders BETWEEN 0 AND capacity)` + `V5` trigger (`P7001`) | Never update `active_orders` in Java; map `P7001` → `409` | Final-slot race across orders | `50` orders / cap `2` & 2-way final slot |
| `INV-03` | `rider.active_orders >= 0` | `CHECK (active_orders BETWEEN 0 AND capacity)` + `V5` `UPDATE ... WHERE active_orders > 0` (`P7002`) | Conditional close `WHERE ended_at IS NULL` | Double decrement / underflow | `20` duplicate deliveries |
| `INV-04` | Order has `≤ 1` `PENDING` offer | `uq_pending_offer` (`delivery_offers(order_id) WHERE status = 'PENDING'`) | Expire old offer before creating retry | Duplicate worker offer creation | Concurrent dispatch workers |
| `INV-05` | Expired offer cannot be accepted | `V4` `CHECK (accepted_at >= created_at AND accepted_at < expires_at)` | Evaluate `clock_timestamp() < expires_at` **after** lock wait | Lock-wait slipping past `30 s` | Late accept after lock wait |
| `INV-06` | Unpaid order cannot be `ACCEPTED` | *App-enforced* (DB checks status enum values only) | Lock `Order`, require `payments.status == 'SUCCEEDED'` | Unpaid acceptance racing webhook | Unpaid `POST /status` (`409`) |
| `INV-07` | Cancelled order gets no assignment | *App-enforced* (`OrderTransitionPolicy` + lock) | Lock `Order` first in cancel & accept; check `status == 'READY'` | Cancel racing offer accept | Cancel vs accept race |
| `INV-08` | Delivered order cannot re-deliver | *App-enforced* (`OrderTransitionPolicy` + lock) | Idempotent `200` no-op if already `DELIVERED` by same rider | Duplicate terminal transition | `20` duplicate deliveries |
| `INV-09` | Payment event applied at most once | `payment_events PK (provider, event_id)` + `payments UNIQUE(order_id)` | Conditional `UPDATE payments WHERE status <> 'SUCCEEDED'`; check `payload_hash` | Webhook replay & distinct `event_id` dup | `100` concurrent webhooks |
| `INV-10` | Idempotent request creates `≤ 1` order | `idempotency_records UNIQUE(customer_id, idempotency_key)` + deferred FK | `INSERT ... ON CONFLICT DO NOTHING`, hash compare | `100` duplicate `POST /api/orders` | `100` concurrent requests |
| `INV-11` | Assignment releases capacity once | `V5` trigger checks `OLD.ended_at IS NULL -> NEW.ended_at IS NOT NULL` (`P7004`) | Conditional `UPDATE ... WHERE ended_at IS NULL` | Duplicate delivery/cancellation | `20` duplicate deliveries |
| `INV-12` | Abandoned dispatch job recovers | `V4` `PENDING` cleared-claim & `PROCESSING` lease `CHECK`s | Lease recovery sweep + `claim_token` fencing | Worker crash mid-job | Expired-lease + stale-token test |

**Counter Reconciliation Audit Query** (must always return `0` rows; read-only — never auto-repair counters without an authorized recovery runbook):
```sql
SELECT r.id, r.capacity, r.active_orders, count(a.id) AS actual_active
FROM riders r
LEFT JOIN delivery_assignments a
  ON a.rider_id = r.id AND a.ended_at IS NULL
GROUP BY r.id, r.capacity, r.active_orders
HAVING count(a.id) <> r.active_orders OR count(a.id) > r.capacity;
```

---

## 2. Global Lock Ordering Hierarchy

Every overlapping PostgreSQL transaction acquires row locks strictly in this order (`READ COMMITTED`):

```text
1. orders
2. delivery_offers
3. riders                 (also updated implicitly by V5 assignment_load trigger — already locked!)
4. delivery_assignments
5. dispatch_jobs          (only inside TX-2b / cancel; TX-2a claiming locks dispatch_jobs ALONE via SKIP LOCKED)
```

- `payments` is locked **after** `orders` during webhook confirmation (`Order → Payment`).
- `idempotency_records` claims only its own `(customer_id, idempotency_key)` row before inserting a brand-new `orders` row (no cross-order contention).
- Residual PG deadlocks (`40P01`) from future ad-hoc queries are wrapped with bounded transaction retry (max `2` attempts outside the TX proxy).

---

## 3. Task 9.5 — Concurrent Delivery Offer Acceptance (Highest Priority)

### Exact 17-Step Flow (`POST /api/riders/{id}/offers/{offerId}/accept`)
1. Authenticate JWT (`RIDER`).
2. Verify `path.id == JWT.actor_id` (else `403 ACCESS_DENIED`).
3. Lookup `offer.order_id` (non-locking read; `404 OFFER_NOT_FOUND` if missing).
4. Fetch rider freshness from Redis `riders:last_seen` **outside any DB transaction** (`age < 60000 ms`; else `409 RIDER_OFFLINE`). *(Optional pre-check repeated around acceptance without holding locks across Redis.)*
5. Open PostgreSQL transaction (`READ COMMITTED`).
6. Acquire locks in global order: `SELECT orders ... FOR UPDATE` → `SELECT delivery_offers ... FOR UPDATE` → `SELECT riders ... FOR UPDATE`.
7. Verify `offer.rider_id == authRiderId` (`403 ACCESS_DENIED` otherwise).
8. Check duplicate already-accepted retry: if `offer.status == 'ACCEPTED'` and active assignment exists for `(orderId, authRiderId, offerId)`, commit no-op & return **`200 OK`** (`{order_id, rider_id, offer_id}`).
9. Verify `order.status == 'READY'` (`409 INVALID_ORDER_TRANSITION` if `CANCELLED` or other).
10. Verify no active `delivery_assignments` row (`ended_at IS NULL`) for `orderId` (`409 ORDER_ALREADY_ASSIGNED`).
11. Verify `offer.status == 'PENDING'` (`409 OFFER_EXPIRED` / `INVALID_ORDER_TRANSITION`).
12. Verify `rider.enabled == true` and `rider.active_orders < rider.capacity` (`409 RIDER_CAPACITY_EXCEEDED`).
13. Sample **`clock_timestamp()` ONCE** into `:acceptTs` **after** all locks are held! Assert `:acceptTs >= offer.created_at AND :acceptTs < offer.expires_at` (strict `<`, **never** `NOW()`!).
14. Execute conditional offer update:
    ```sql
    UPDATE delivery_offers
    SET status = 'ACCEPTED', accepted_at = :acceptTs
    WHERE id = :offerId
      AND rider_id = :authRiderId
      AND status = 'PENDING'
      AND :acceptTs >= created_at
      AND :acceptTs < expires_at;
    ```
    Require `rowsUpdated == 1` (else rollback + `409 OFFER_EXPIRED`).
15. Insert `delivery_assignments (order_id, rider_id, offer_id)` (`ended_at = NULL`).
    - **`V5` `assignment_load` `AFTER INSERT` trigger** executes atomic `UPDATE riders SET active_orders = active_orders + 1 WHERE id = NEW.rider_id AND enabled AND active_orders < capacity;` (raises **`SQLSTATE P7001`** if unavailable).
    - **If insert fails (`P7001` / `23505`):** roll back the entire TX (reverts step 14's `ACCEPTED` update too!).
16. Commit transaction (`orders.status` **stays `READY`** until physical pickup!).
17. Publish `RiderAssignedEvent` via `@TransactionalEventListener(AFTER_COMMIT)`.

### Post-Rollback Separate Transaction Pattern
If persisting `EXPIRED` or `REJECTED` + enqueueing a retry job is required after `P7001` or deadline failure, execute it in a **brand-new transaction (`REQUIRES_NEW`)** *after* the acceptance TX rolls back (never continue inside an aborted PostgreSQL `25P02` transaction!).

### Seven Mandatory Concurrency Dry Runs

| Scenario | Timeline & Race | Winner | Loser & Final DB State |
|---|---|---|---|
| **1. Same offer, 2 concurrent accepts** | Rider calls accept twice simultaneously | T1 locks `Order → Offer → Rider`, commits `ACCEPTED` + assignment (`active+1`) | T2 waits on `Order`, sees `ACCEPTED` + matching active assignment → returns idempotent `200` (**1 assignment, 1 slot**) |
| **2. Two riders, same order** | Rider A (Offer 1) & Rider B (Offer 2) race | Winner acquires `Order` lock, inserts assignment | Loser sees `order` already has active assignment (`uq_active_order` backup) → `409 ORDER_ALREADY_ASSIGNED` |
| **3. Two orders, final capacity slot** | Rider (`1/2`) accepts Order A & Order B | T1 locks Order A → Offer A → Rider, inserts (`active=2`) | T2 locks Order B → Offer B → waits on Rider → sees `active=2 == cap` (`P7001`) → rolls back (`409 RIDER_CAPACITY_EXCEEDED`), Offer B stays `PENDING` for fresh TX reject+retry |
| **4. Lock wait crosses deadline** | Created `10:00:00`, exp `10:00:30`, req `10:00:29`, lock acquired `10:00:31` | None | `clock_timestamp()` = `10:00:31 >= 10:00:30` → step 14 updates `0` rows → full rollback, `409 OFFER_EXPIRED` |
| **5. Accept vs Cancel** | Both lock `Order` first | If Cancel wins: order `CANCELLED`, offers `CANCELLED` → Accept rolls back (`409`). If Accept wins: assignment created → Cancel rechecks policy (`READY` allowed), closes assignment (`CANCELLED`), `V5` trigger releases slot once. | Consistent terminal state, `0` leaked slots |
| **6. Accept vs Expiration sweeper** | Both lock `Order → Offer` | Whichever locks first runs against `clock_timestamp()` (`< exp` → Accept; `>= exp` → Expire) | Loser observes terminal offer state (`ACCEPTED` or `EXPIRED`), commits no-op or `409` |
| **7. Duplicate accept after commit** | Client retries timed-out `200` | Already committed | Step 8 matches existing assignment → `200 OK` (**0 extra assignments/slots**) |

*Sequence diagram:* See [02-concurrent-acceptance.drawio](../../diagrams/algorithms/02-concurrent-acceptance.drawio).

---

## 4. Task 9.6 — Atomic Rider Capacity Management (`V5` Trigger Single Ownership)

Verified against actual [V5__assignments.sql](../../src/main/resources/db/migration/V5__assignments.sql):
- **`assignment_load`** (`AFTER INSERT OR UPDATE OR DELETE ON delivery_assignments`) invokes `maintain_rider_load()` (`SET search_path = public, pg_temp`).
- **Single-owner rule (`ADR-015`):** Java **never** executes `UPDATE riders SET active_orders = ...`. Map `Rider.activeOrders` read-only (`@Column(insertable = false, updatable = false)`) and refresh/clear Hibernate context if reading post-trigger values in the same session.
- **SQLSTATEs raised by `V5`:**
  - `P7001`: `RIDER_CAPACITY_UNAVAILABLE` (disabled or `active_orders >= capacity`) → `409 RIDER_CAPACITY_EXCEEDED`.
  - `P7002`: `RIDER_CAPACITY_CONSISTENCY_ERROR` (decrement hit `active_orders == 0`) → `500 INTERNAL_SERVER_ERROR` + alert.
  - `P7003`: Attempted `DELETE` of assignment history → `500` / forbidden.
  - `P7004`: Non-active insert, non-`ACCEPTED` offer, closed-row edit, reopen, or immutable-column mutation → `500` / forbidden.
- **Exactly-once release:** Conditional `UPDATE delivery_assignments SET ended_at = clock_timestamp(), end_reason = :reason WHERE order_id = :id AND ended_at IS NULL`. Repeated calls match `0` rows so the trigger never fires twice; direct edits to closed rows fail with `P7004`.

---

## 5. Task 9.11 — Order State Transition Validation (`OrderTransitionPolicy`)

Implemented via immutable `EnumMap<OrderStatus, EnumSet<OrderStatus>>` (no scattered `if/else` strings):

```java
static final Map<OrderStatus, Set<OrderStatus>> ALLOWED = new EnumMap<>(OrderStatus.class);
static {
    ALLOWED.put(OrderStatus.PLACED,    EnumSet.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
    ALLOWED.put(OrderStatus.ACCEPTED,  EnumSet.of(OrderStatus.READY, OrderStatus.CANCELLED));
    ALLOWED.put(OrderStatus.READY,     EnumSet.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
    ALLOWED.put(OrderStatus.PICKED_UP, EnumSet.of(OrderStatus.DELIVERED));
    ALLOWED.put(OrderStatus.DELIVERED, EnumSet.noneOf(OrderStatus.class));
    ALLOWED.put(OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));
}
```

| From | To | Authorized Role | Extra Preconditions | Transactional Side Effects |
|---|---|---|---|---|
| `PLACED` | `ACCEPTED` | Owner `RESTAURANT` | `payments.status == 'SUCCEEDED'` (`409 PAYMENT_REQUIRED_FOR_ACCEPTANCE`) | Set `accepted_at`, write history |
| `ACCEPTED` | `READY` | Owner `RESTAURANT` | Valid state | Set `ready_at`, write history, **insert `dispatch_jobs (PENDING)`** |
| `READY` | `PICKED_UP` | Assigned `RIDER` | Active assignment owned by caller | Set `picked_up_at`, write history *(accepting an offer alone never advances `READY → PICKED_UP`!)* |
| `PICKED_UP` | `DELIVERED` | Assigned `RIDER` | Active assignment owned by caller | Set `delivered_at`, conditional close (`DELIVERED` → `V5` releases slot once), history, post-commit `delivered` SSE |
| `PLACED` | `CANCELLED` | Owner `CUSTOMER` / `RESTAURANT` / `ADMIN` *(Proposed)* | Pre-pickup (`FR-024`) | Cancel pending offers & jobs, close active assignment if any (`CANCELLED`), history, post-commit `cancelled` SSE |
| `ACCEPTED` / `READY` | `CANCELLED` | Owner `RESTAURANT` / `ADMIN` *(Proposed)* | Pre-pickup | Same atomic cleanup |
| `DELIVERED` | `DELIVERED` | Same historically assigned `RIDER` | Idempotent retry | `200 OK` no-op (`0` capacity changes, `0` duplicate events) |

Every other transition rejects with `409 INVALID_ORDER_TRANSITION` under an `orders FOR UPDATE` lock.

## 6. Complexity, Testing & References

- **State policy validation:** `O(1)` in-memory `EnumMap`/`EnumSet` lookup (separate from PostgreSQL row-lock acquisition wait time).
- **Testing:** Testcontainers PostgreSQL 17 + `ExecutorService` + `CountDownLatch` matrix in [03-idempotency-and-recovery.md](03-idempotency-and-recovery.md#6-task-920--consolidated-concurrency-testing-strategy).
- **References:** `V1`–`V6`, `ADR-005`, `ADR-015`, `01-api-contract.md`, `02-error-specification.md`.
