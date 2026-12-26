# Database Design — Tomato Live

> **Status:** Phase 07 completed locally (DDL migrations, Compose config, smoke script, ER `.drawio` source, and design docs). **Live PostgreSQL 17, Redis 7.4, Flyway `12.11.0`, `smoke.sql`, Concurrency Tests A–G, and DBeaver GUI execution are currently BLOCKED** because Docker Desktop daemon is stopped locally and `psql`/`redis-cli`/`flyway`/`dbeaver` are not installed on PATH. ER `.svg` export is also pending manual VS Code export (`hediet.vscode-drawio`). No Spring Boot Java code or JPA entities exist yet.

## 1. Introduction

This document defines the authoritative **PostgreSQL 17** relational schema and hybrid persistence design for **Tomato Live** (`tomato_live`), derived from Phases 01–06 (`BR-01`–`BR-18`, `FR-001`–`FR-099`, `NFR-001`–`NFR-042`, `AC-01`–`AC-16`, `ADR-001`–`ADR-015`) and an independent engineering audit of the supplied Phase 07 reference package (`Tomato-Live-Phase-07 zip`, removed after audit completion).

- **Migrations:** Six forward-only Flyway SQL files under `src/main/resources/db/migration/` (`V1__actors.sql` – `V6__indexes.sql`).
- **Tables:** `13` application tables in `public` (+ Flyway-managed `flyway_schema_history`).
- **Key Architectural Change (Phase 07):** Rider capacity accounting (`riders.active_orders`) is moved **exclusively** into the PostgreSQL `assignment_load` trigger (`V5__assignments.sql`, see Section 11 & `ADR-015`). Java services must **never** increment or decrement `active_orders`.

---

## 2. Database Architecture

Tomato Live splits state across four storage tiers according to durability, consistency, and update frequency (`ADR-002`, `ADR-003`, `ADR-004`, `ADR-006`):

| Tier | Stored State | Why This Tier |
|---|---|---|
| **PostgreSQL 17** *(Authoritative)* | `users`, `customers`, `restaurants`, `riders` (capacity & `active_orders`), `orders`, `order_items`, `order_status_history`, `idempotency_records`, `payments`, `payment_events`, `dispatch_jobs`, `delivery_offers`, `delivery_assignments` | ACID transactions, composite FKs, partial unique indexes, `CHECK` constraints, `FOR UPDATE SKIP LOCKED`, trigger-enforced capacity, durable audit trail |
| **Redis 7.4** *(Operational / Ephemeral)* | `riders:geo` (GEO sorted set), `riders:last_seen` (ms timestamps), optional `ratelimit:*`, optional future `tracking:*` Pub/Sub | High-frequency 5-second updates (`20–2,000 RPS`), sub-millisecond `GEOSEARCH` without write-amplifying PostgreSQL WAL (~`57.6M` updates/day at city scale) |
| **Application Memory** | Active SSE `SseEmitter` subscriptions & connection registry | Single-instance MVP low-latency push; zero pinned DB connections; restored via authoritative `snapshot` on reconnect |
| **Derived / Ephemeral** | Calculated ETA (`HaversineEtaCalculator`), `DelayReason` classifications, grounded AI support responses | Recomputed on demand from authoritative PostgreSQL + Redis state |

**Non-negotiable rule:** Confirmed rider capacity and assignment uniqueness are **never** stored exclusively in Redis.

---

## 3. Entity Identification

| No. | Table | Phase 06 Entity | Migration | Responsibility |
|---:|---|---|---|---|
| 1 | `users` | `User` | `V1__actors.sql` | Authentication identities across all 4 roles |
| 2 | `customers` | `Customer` | `V1__actors.sql` | Customer role profile |
| 3 | `restaurants` | `Restaurant` | `V1__actors.sql` | Restaurant profile and coordinates |
| 4 | `riders` | `Rider` | `V1__actors.sql` | Rider capacity, `active_orders`, availability |
| 5 | `orders` | `Order` | `V2__orders.sql` | Central order lifecycle and total |
| 6 | `order_items` | `OrderItem` | `V2__orders.sql` | Ordered line items |
| 7 | `order_status_history` | `OrderStatusHistory` | `V2__orders.sql` | Append-only lifecycle audit log |
| 8 | `idempotency_records` | `IdempotencyRecord` | `V2__orders.sql` | Customer-scoped duplicate request protection |
| 9 | `payments` | `Payment` | `V3__payments.sql` | Order payment state (separate from order status) |
| 10 | `payment_events` | `PaymentEvent` | `V3__payments.sql` | Provider webhook deduplication ledger |
| 11 | `dispatch_jobs` | `DispatchJob` | `V4__dispatch.sql` | Persistent asynchronous dispatch queue |
| 12 | `delivery_offers` | `DeliveryOffer` | `V4__dispatch.sql` | Time-limited 30-second rider offers |
| 13 | `delivery_assignments` | `DeliveryAssignment` | `V5__assignments.sql` | Confirmed rider delivery responsibility |
| — | `flyway_schema_history` | *(meta)* | Flyway | Migration version & checksum ledger |

---

## 4. Normalization

### 4.1 Progression from UNF → 3NF
- **UNF (Unnormalized Form):** A single wide order payload mixes customer profile, restaurant address/coords, repeating line items, multiple status transitions, payment retries/webhooks, repeated offer attempts, and rider assignments in one document.
- **1NF (First Normal Form):** Repeating groups are eliminated into atomic row tables: `order_items` (one row per item), `order_status_history` (one row per transition), `payment_events` (one row per webhook event), `delivery_offers` (one row per offer attempt), `delivery_assignments` (one row per confirmed assignment), `dispatch_jobs` (one row per job). All columns hold scalar values except `idempotency_records.response_body` (`jsonb` — intentional opaque HTTP response cache).
- **2NF (Second Normal Form):** All non-key attributes depend on the full primary key. Composite-keyed tables have no partial dependencies: in `payment_events` (`PK: (provider, event_id)`), `order_id`, `event_type`, `payload_hash`, and `processed_at` depend on the full `(provider, event_id)` pair. Every other table uses a single-column surrogate UUID `PK`.
- **3NF (Third Normal Form):** Transitive dependencies are removed:
  - Customer name/email live in `users` (not duplicated on `orders` or `customers`).
  - Restaurant name/coordinates live in `restaurants` (not duplicated on `orders`).
  - Rider capacity lives in `riders` (not copied into `delivery_offers` or `delivery_assignments`).
  - `order_status_history` references `users(id)` via `changed_by` instead of duplicating `actor_role` (which can be joined from `users.role`).
  - *Note on composite FK helper columns:* `customers.role`, `restaurants.role`, and `riders.role` carry constant single-value `CHECK` constraints purely to enforce database-level cross-table role consistency via `FOREIGN KEY (user_id, role) REFERENCES users(id, role)` — functional dependency `user_id → role` is intentionally pinned rather than freely variable.

### 4.2 Intentional Denormalization & Consistency Mechanisms

| Field | Table | Why Denormalized | Consistency Mechanism |
|---|---|---|---|
| `orders.total` | `orders` | Fast reads & composite FK anchor for `payments` without summing `order_items` on every read | Computed with checked integer arithmetic inside `createOrder` TX; immutable after creation (`App obligation`: validate `total == SUM(qty * unit_price)` before commit) |
| `riders.active_orders` | `riders` | Enables constant-time capacity check (`active_orders < capacity`) and lock contention minimization | Maintained **exclusively** by `V5` `assignment_load` `AFTER` trigger (`P7001`/`P7002`) + `CHECK (active_orders BETWEEN 0 AND capacity)` + periodic consistency audit query |
| `idempotency_records.response_body` & `response_status` | `idempotency_records` | Replays original HTTP response directly on duplicate retry without reconstructing historical payload | Written once inside the atomic `createOrder` TX; paired nullability `CHECK ((response_body IS NULL) = (response_status IS NULL))` |
| `payments.amount` & `payments.currency` | `payments` | Self-contained payment record matching provider webhook expectations | Composite FK `(order_id, amount, currency) REFERENCES orders(id, total, currency)` guarantees exact match |

---

## 5. Entity Relationship Diagram

![Tomato Live ER Diagram](../../diagrams/database/01-entity-relationship.svg)

*Editable source:* [01-entity-relationship.drawio](../../diagrams/database/01-entity-relationship.drawio) (`2880 × 1780`, Crow's Foot notation, 13 application tables matching `V1`–`V6`, 0 overlaps, 0 edge-through-table collisions; **manual VS Code SVG export pending**).

### 5.1 Relationship Matrix (Database-Enforced vs. Intended)

| Parent | Child | Intended Cardinality | Actual DB-Enforced Cardinality | Enforcement Detail |
|---|---|---|---|---|
| `users` | `customers` | `1 : 0..1` | `1 : 0..1` | `UNIQUE(user_id)` + `FK(user_id, role)` (`role='CUSTOMER'`) |
| `users` | `restaurants` | `1 : 0..1` | `1 : 0..1` | `UNIQUE(user_id)` + `FK(user_id, role)` (`role='RESTAURANT'`) |
| `users` | `riders` | `1 : 0..1` | `1 : 0..1` | `UNIQUE(user_id)` + `FK(user_id, role)` (`role='RIDER'`) |
| `customers` | `orders` | `1 : 0..N` | `1 : 0..N` | `FK orders.customer_id → customers.id` |
| `restaurants` | `orders` | `1 : 0..N` | `1 : 0..N` | `FK orders.restaurant_id → restaurants.id` |
| `orders` | `order_items` | `1 : 1..N` | `1 : 0..N` | DB allows 0 items; app TX ensures `≥ 1` |
| `orders` | `order_status_history` | `1 : 1..N` | `1 : 0..N` | DB allows 0 history rows; app TX writes initial `PLACED` row |
| `orders` | `payments` | `1 : 1` | `1 : 0..1` | `UNIQUE(payments.order_id)` prevents `>1`, **cannot force existence** — `createOrder` TX creates both together |
| `payments` | `payment_events` | `1 : 0..N` | `1 : 0..N` | `FK payment_events.order_id → payments.order_id` |
| `customers` | `idempotency_records` | `1 : 0..N` | `1 : 0..N` | `UNIQUE(customer_id, idempotency_key)` |
| `orders` | `idempotency_records` | `1 : 0..1` | `1 : 0..1` | `UNIQUE(order_id)` + deferred `FK(order_id, customer_id)` |
| `orders` | `dispatch_jobs` | `1 : 0..N` | `1 : 0..N` (`≤1` live) | `uq_live_job` partial unique index |
| `orders` | `delivery_offers` | `1 : 0..N` | `1 : 0..N` (`≤1` pending) | `uq_pending_offer` partial unique index + `UNIQUE(order_id, attempt_number)` |
| `riders` | `delivery_offers` | `1 : 0..N` | `1 : 0..N` | `FK delivery_offers.rider_id → riders.id` |
| `orders` | `delivery_assignments` | `1 : 0..N` historical (`≤1` active) | `1 : 0..N` (`≤1` active) | `uq_active_order` partial unique index |
| `riders` | `delivery_assignments` | `1 : 0..N` | `1 : 0..N` (capacity-bounded) | `V5` `assignment_load` trigger enforces `0 ≤ active_orders ≤ capacity` |
| `delivery_offers` | `delivery_assignments` | `1 : 0..1` | `1 : 0..1` | `UNIQUE(offer_id)` + composite `FK(offer_id, order_id, rider_id)` |

---

## 6. Table Specifications

### 6.1 Data Type Mapping Baseline

| Java Type | PostgreSQL Type | Notes |
|---|---|---|
| `UUID` | `uuid` | `gen_random_uuid()` default; **never** replaces BOLA ownership checks |
| `String` | `text` / `varchar(255)` | `idempotency_key` bounded at `255`; `btrim(...) <> ''` checks on required text |
| `int` | `integer` | `capacity`, `active_orders`, `quantity`, `attempt_count`, `attempt_number`, `response_status` |
| `long` | `bigint` | Internal integer minor currency units (`paise`/`cents`, max `~9.22 × 10^18`); public API denomination unresolved until Phase 08 |
| `boolean` | `boolean` | `enabled` flags |
| `double` | `double precision` | IEEE-754 WGS84 coords (`BETWEEN` rejects `NaN`, `Infinity`, `-Infinity` in PG) & `distance_meters` |
| `Instant` | `timestamptz` | Always UTC-stored; explicit `now()` vs `statement_timestamp()` vs `clock_timestamp()` semantics |
| Enum | `text` + `CHECK` | Explicit enum value sets matching Phase 06 Java enums |
| Structured JSON | `jsonb` | `idempotency_records.response_body` (semantic JSON equivalence, not byte-for-byte whitespace) |

### 6.2 Full Column Catalog (`V1`–`V5`)

- **`users` (`V1`):** `id uuid PK`, `name text NN`, `email text NULL` *(case-insensitive unique via `uq_users_email_lower`)*, `password_hash text NULL`, `role text NN CHECK(4 roles)`, `enabled boolean NN default true`, `created_at timestamptz NN default now()`, `updated_at timestamptz NN default now()`, `UNIQUE(id, role)`.
- **`customers` (`V1`):** `id uuid PK`, `user_id uuid NN UQ`, `role text NN default 'CUSTOMER' CHECK(= 'CUSTOMER')`, `phone text NULL`, `created_at timestamptz NN default now()`, `FK(user_id, role) → users(id, role)`.
- **`restaurants` (`V1`):** `id uuid PK`, `user_id uuid NN UQ`, `role text NN default 'RESTAURANT' CHECK(= 'RESTAURANT')`, `name text NN`, `latitude double precision NN [-90,90]`, `longitude double precision NN [-180,180]`, `enabled boolean NN default true`, `created_at`, `updated_at`, `FK(user_id, role) → users(id, role)`.
- **`riders` (`V1`):** `id uuid PK`, `user_id uuid NN UQ`, `role text NN default 'RIDER' CHECK(= 'RIDER')`, `capacity integer NN default 2 (>0)`, `active_orders integer NN default 0 CHECK(0..capacity)`, `enabled boolean NN default true`, `created_at`, `updated_at`, `FK(user_id, role) → users(id, role)`.
- **`orders` (`V2`):** `id uuid PK`, `customer_id uuid NN FK`, `restaurant_id uuid NN FK`, `status text NN default 'PLACED' CHECK(6 vals)`, `total bigint NN (>0)`, `currency text NN default 'INR' CHECK(^[A-Z]{3}$)` *(provisional)*, `delivery_latitude [-90,90]`, `delivery_longitude [-180,180]`, `created_at`, `updated_at`, nullable `accepted_at`, `ready_at`, `picked_up_at`, `delivered_at`, `cancelled_at`, `UNIQUE(id, customer_id)`, `UNIQUE(id, total, currency)`.
- **`order_items` (`V2`):** `id uuid PK`, `order_id uuid NN FK`, `name text NN`, `quantity integer NN (>0)`, `unit_price bigint NN (>=0)` *(allows zero-cost free add-on items while `orders.total > 0`)*.
- **`order_status_history` (`V2`):** `id uuid PK`, `order_id uuid NN FK`, `previous_status text NULL CHECK(6 vals)`, `new_status text NN CHECK(6 vals)`, `changed_by uuid NULL FK → users`, `changed_at timestamptz NN default clock_timestamp()`, `reason text NULL`.
- **`idempotency_records` (`V2`):** `id uuid PK`, `customer_id uuid NN FK`, `idempotency_key varchar(255) NN`, `request_hash text NN`, `order_id uuid NN UQ`, `response_body jsonb NULL`, `response_status integer NULL (100..599)`, `created_at`, `CHECK((response_body IS NULL) = (response_status IS NULL))`, `UNIQUE(customer_id, idempotency_key)`, deferred `FK(order_id, customer_id) → orders(id, customer_id)`.
- **`payments` (`V3`):** `id uuid PK`, `order_id uuid NN UQ`, `amount bigint NN (>0)`, `currency text NN default 'INR'`, `status text NN default 'PENDING' CHECK(3 vals)`, `provider_ref text NULL`, `paid_at timestamptz NULL`, `created_at`, `updated_at`, `CHECK((status='SUCCEEDED') = (paid_at IS NOT NULL))`, `FK(order_id, amount, currency) → orders(id, total, currency)`.
- **`payment_events` (`V3`):** `provider text NN default 'mock-pay'`, `event_id text NN`, `order_id uuid NN FK → payments(order_id)`, `event_type text NN`, `payload_hash text NN`, `processed_at timestamptz NN default clock_timestamp()`, `PK(provider, event_id)`.
- **`dispatch_jobs` (`V4`):** `id uuid PK`, `order_id uuid NN FK`, `status text NN default 'PENDING' CHECK(5 vals)`, `attempt_count integer NN default 0 (>=0)`, `available_at timestamptz NN default now()`, `claimed_at`, `claim_expires_at`, `claim_token uuid`, `last_error text`, `created_at`, `updated_at`, `PENDING` cleared-claim `CHECK`, `PROCESSING` populated-claim + `claim_expires_at > claimed_at` + `attempt_count > 0` `CHECK`.
- **`delivery_offers` (`V4`):** `id uuid PK`, `order_id uuid NN FK`, `rider_id uuid NN FK`, `status text NN default 'PENDING' CHECK(5 vals)`, `distance_meters double precision NN (>=0)`, `attempt_number integer NN (>0)`, `created_at default statement_timestamp()`, `expires_at default statement_timestamp() + 30s`, `accepted_at NULL`, `CHECK(expires_at = created_at + 30s)`, `CHECK((status='ACCEPTED') = (accepted_at IS NOT NULL))`, `CHECK(accepted_at >= created_at AND accepted_at < expires_at)`, `UNIQUE(id, order_id, rider_id)`, `UNIQUE(order_id, attempt_number)`.
- **`delivery_assignments` (`V5`):** `id uuid PK`, `order_id uuid NN FK`, `rider_id uuid NN FK`, `offer_id uuid NN UQ`, `assigned_at default clock_timestamp()`, `ended_at NULL`, `end_reason NULL CHECK('DELIVERED','CANCELLED','REASSIGNED')`, `CHECK((ended_at IS NULL) = (end_reason IS NULL))`, `CHECK(ended_at >= assigned_at)`, `FK(offer_id, order_id, rider_id) → delivery_offers(id, order_id, rider_id)`.

### 6.3 Changes vs. Supplied Reference Package (`phase07/`)
1. **`users` / `restaurants` / `customers` / `riders` (`V1`):** Added `updated_at` on `users`/`restaurants`, nullable `phone` on `customers`, case-insensitive `uq_users_email_lower` (replacing redundant inline `UNIQUE`), `btrim` non-blank checks, and `UNIQUE(id, role)` + composite `FK(user_id, role)` preventing cross-role/duplicate profiles.
2. **`orders` / `payments` (`V2`, `V3`):** Added provisional `currency` (`DEFAULT 'INR'`, `^[A-Z]{3}$`) with `UNIQUE(id, total, currency)` and composite payment FK; added `provider_ref`/`updated_at` on `payments`; scoped `payment_events` PK as `(provider, event_id)`; added `order_status_history` status `CHECK` constraints and `idempotency_records` paired response nullability + HTTP range check.
3. **`dispatch_jobs` (`V4`):** Added `CHECK` enforcing cleared claim fields on `PENDING` jobs and `attempt_count > 0` on `PROCESSING` jobs.
4. **`maintain_rider_load()` (`V5`):** Added `SET search_path = public, pg_temp`, `AND active_orders > 0` with `SQLSTATE P7002` on decrement, and explicit `P7003`/`P7004` error codes for disallowed mutations/deletes.
5. **`compose.phase07.yaml`:** Replaced `redgate/flyway:latest` with pinned `redgate/flyway:12.11.0-debian13` and added Redis healthcheck.
6. **`checks/smoke.sql`:** Replaced positional `INSERT INTO payment_events VALUES(...)`, fixed immediate-FK placeholder issue, and added missing assertions (live job uniqueness, composite FK mismatch, expired-offer assignment rejection, rollback of tentative trigger allocation, repeated closure, immutability/delete guards, historical records, role mismatch, currency mismatch, email case-insensitivity, and consistency audit).

---

## 7. Primary Keys and Foreign Keys

- **Surrogate UUIDs:** Every business table except `payment_events` (`PK: (provider, event_id)`) uses `uuid PRIMARY KEY DEFAULT gen_random_uuid()`.
- **Key Composite Foreign Keys:**
  1. `(customers|restaurants|riders).(user_id, role) → users(id, role)` — prevents assigning a `CUSTOMER` user to a `riders` row or giving one user two profiles.
  2. `idempotency_records.(order_id, customer_id) → orders(id, customer_id) DEFERRABLE INITIALLY DEFERRED` — guarantees the cached order belongs to the same customer who claimed the key, even though the key is inserted before the order row.
  3. `payments.(order_id, amount, currency) → orders(id, total, currency)` — guarantees payment amount and currency match the order.
  4. `delivery_assignments.(offer_id, order_id, rider_id) → delivery_offers(id, order_id, rider_id)` — guarantees assignment references the exact offer's order and rider. *(Note: does **not** alone verify `offer.status = 'ACCEPTED'` or deadline; `V5` trigger checks `status = 'ACCEPTED'`, and `V4` `CHECK` enforces `accepted_at < expires_at`.)*

---

## 8. Integrity Constraints

| Business Invariant | Database Protection | Application Obligation Still Required |
|---|---|---|
| Unique identities | Primary keys (`uuid` / `(provider, event_id)`) | Never expose internal claim tokens; validate caller identity |
| Case-insensitive unique emails | `uq_users_email_lower` (`V6`) | Normalize & verify auth credentials |
| Valid actor-role profiles | `UNIQUE(user_id)` + `FK(user_id, role)` (`V1`) | Role-based JWT authorization (`M1`) |
| Valid coordinates | `BETWEEN -90 AND 90` / `-180 AND 180` (rejects `NaN`/`Inf`) | Enforce Redis GEO Mercator `lat ∈ [-85.05112878, 85.05112878]` |
| Positive rider capacity | `CHECK (capacity > 0)` | Admin-only capacity mutation |
| Valid active-order counter | `CHECK (0..capacity)` + `V5` trigger (`P7001`/`P7002`) | **Do NOT update `active_orders` in Java!** |
| Positive order value / item qty | `CHECK (total > 0)`, `CHECK (quantity > 0)`, `CHECK (unit_price >= 0)` | Ensure `≥ 1` item and `total == SUM(qty * unit_price)` |
| Legal order status values | `CHECK (status IN (6 vals))` on `orders` & `order_status_history` | **`OrderTransitionPolicy`** enforces legal transition order & payment-before-acceptance |
| One payment per order | `UNIQUE(payments.order_id)` | Create `orders` + `payments` together in `createOrder` TX |
| Matching payment amount/currency | Composite `FK(order_id, amount, currency)` | Raw-body HMAC-SHA256 signature & replay verification (`M6`) |
| Duplicate payment event prevention | `PK(provider, event_id)` | Guard repeated `SUCCEEDED` across *different* `event_id`s via conditional `UPDATE`; reject mismatched `payload_hash` |
| Customer-scoped idempotency | `UNIQUE(customer_id, idempotency_key)` + deferred FK | Canonical SHA-256 request hash check (`409` on mismatch, replay on match) |
| One pending offer per order | `uq_pending_offer` (`V6`) | Expire old offer before creating retry offer; exclude timed-out riders |
| Valid offer TTL & acceptance time | `expires_at = created_at + 30s`; `accepted_at < expires_at` | Sample `clock_timestamp()` **after** acquiring locks (`Order → Offer → Rider`) |
| One live dispatch job per order | `uq_live_job` (`V6`) | Atomic `READY` + enqueue; `claim_token` check on offer insert |
| One active assignment per order | `uq_active_order` (`V6`) | Lock `Order` first; handle `23505` with rollback |
| Assignment matches offer | Composite `FK(offer_id, order_id, rider_id)` + trigger `status='ACCEPTED'` | Verify `offer.rider_id == authRiderId` & order `READY` |
| Exactly-once capacity release | `V5` `UPDATE` trigger (`OLD.ended_at IS NULL → NEW.ended_at IS NOT NULL`) | Execute conditional `UPDATE ... WHERE ended_at IS NULL` |

---

## 9. Idempotency Storage

1. Java generates a proposed `orderId = UUID.randomUUID()` before opening DB inserts.
2. Inside the `createOrder` transaction (`READ COMMITTED`):
   ```sql
   INSERT INTO idempotency_records (customer_id, idempotency_key, request_hash, order_id)
   VALUES (:customerId, :key, :requestHash, :orderId)
   ON CONFLICT (customer_id, idempotency_key) DO NOTHING
   RETURNING order_id;
   ```
3. **If conflict (0 rows returned):** Read the committed row in a fresh statement (waits if winner's TX is uncommitted). Matching `request_hash` → return stored `response_body`/`response_status`; mismatch → `409 IDEMPOTENCY_CONFLICT`.
4. **If won (1 row returned):** Insert `orders` (using the same `orderId`), `order_items`, `payments (PENDING)`, `order_status_history`, and update `response_body`/`response_status` in the **same transaction**.
5. **Commit safety:** Because `FOREIGN KEY (order_id, customer_id) REFERENCES orders(id, customer_id) DEFERRABLE INITIALLY DEFERRED` is checked at `COMMIT`, claiming the key before inserting `orders` succeeds legally while guaranteeing no orphan claim can survive commit or rollback.
6. **Request fingerprint:** Compute SHA-256 over canonicalized JSON (sorted keys, trimmed/normalized values, `restaurantId`, `items`, coordinates). Note: `jsonb` preserves **semantic JSON equivalence**, not original whitespace/key ordering.

---

## 10. Dispatch Queue Design

PostgreSQL `dispatch_jobs` implements the durable asynchronous queue (`ADR-004`).

### 10.1 Claim Query (`TX-2a` — short TX, batch ≤ processing slots)
```sql
WITH available_jobs AS (
    SELECT id
    FROM dispatch_jobs
    WHERE status = 'PENDING'
      AND available_at <= clock_timestamp()
    ORDER BY available_at, id
    LIMIT 4
    FOR UPDATE SKIP LOCKED
)
UPDATE dispatch_jobs AS jobs
SET status           = 'PROCESSING',
    claimed_at       = clock_timestamp(),
    claim_expires_at = clock_timestamp() + INTERVAL '15 seconds',
    claim_token      = gen_random_uuid(),
    attempt_count    = attempt_count + 1,
    updated_at       = clock_timestamp()
FROM available_jobs
WHERE jobs.id = available_jobs.id
RETURNING jobs.*;
```
- **15-second worker lease** is a preliminary assumption independent from the **30-second rider offer expiration**.
- **`LIMIT 4`** matches Phase 03's initial 4 processing slots so workers never hoard more jobs than they can finish before lease expiry (`15s`).

### 10.2 Claim Completion / Guarded Business Effect (`TX-2b`)
```sql
UPDATE dispatch_jobs
SET status     = 'COMPLETED',
    updated_at = clock_timestamp()
WHERE id = :jobId
  AND claim_token = :claimToken
  AND status = 'PROCESSING'
  AND claim_expires_at > clock_timestamp();
```
Run this check **inside the same transaction** as `INSERT INTO delivery_offers`. If `0` rows match (lease expired and Worker B reclaimed with a new token), throw and **roll back the entire `TX-2b`** so stale Worker A never creates a conflicting offer.

### 10.3 Retry & Expired-Claim Recovery
- **Retry / Recovery reset to `PENDING`** must clear `claimed_at = NULL`, `claim_token = NULL`, `claim_expires_at = NULL` (enforced by `V4` `CHECK` constraint!).
- Offer expiration (`PENDING → EXPIRED`) and retry job enqueue (`INSERT dispatch_jobs` or reschedule) commit atomically without violating `uq_live_job`.

---

## 11. Rider Capacity Management

**Decision (`ADR-005` Amendment & `ADR-015`):** Adopted **PostgreSQL trigger-based single ownership** via `assignment_load` (`V5__assignments.sql`).

- **On `INSERT`:** Rejects non-active rows or non-`ACCEPTED` offers (`P7004`). Atomically executes `UPDATE riders SET active_orders = active_orders + 1, updated_at = clock_timestamp() WHERE id = NEW.rider_id AND enabled = TRUE AND active_orders < capacity`. Zero rows updated → raises `SQLSTATE P7001` (`RIDER_CAPACITY_UNAVAILABLE`), aborting the statement and rolling back acceptance.
- **On `UPDATE`:** Permits **only** `OLD.ended_at IS NULL → NEW.ended_at IS NOT NULL` with `(id, order_id, rider_id, offer_id, assigned_at)` immutable (`P7004` otherwise). Atomically executes `UPDATE riders SET active_orders = active_orders - 1, updated_at = clock_timestamp() WHERE id = OLD.rider_id AND active_orders > 0` (`P7002` if inconsistent).
- **On `DELETE`:** Always forbidden (`P7003`) to preserve assignment history and prevent lost capacity adjustments.
- **Single-owner rule:** Java services **MUST NOT** call `UPDATE riders SET active_orders = ...`. Map `active_orders` read-only in JPA (`@Column(insertable = false, updatable = false)`), refresh stale managed entities when reading post-trigger values, and restrict runtime DB role `UPDATE (active_orders)` privileges in deployment.

---

## 12. Transactional Consistency

- **Isolation level:** PostgreSQL `READ COMMITTED` with explicit `FOR UPDATE` locking (`Order → DeliveryOffer → Rider → DeliveryAssignment`), `clock_timestamp()` post-lock checks, and `V5` trigger capacity lock (note: trigger locks `riders` row on `INSERT`/`UPDATE`, which aligns with locking `Rider` before inserting/closing if explicit lock is taken).
- **Error `P7001` handling:** Roll back the entire acceptance transaction first; open a fresh transaction only afterward to recheck eligibility and mark the offer `REJECTED` + enqueue retry.
- **Consistency audit query** (must always return `0` rows):
  ```sql
  SELECT r.id, r.capacity, r.active_orders, count(a.id) AS actual
  FROM riders r
  LEFT JOIN delivery_assignments a
    ON a.rider_id = r.id AND a.ended_at IS NULL
  GROUP BY r.id, r.capacity, r.active_orders
  HAVING count(a.id) <> r.active_orders OR count(a.id) > r.capacity;
  ```

---

## 13. Database Migration Strategy

- **Tool:** Flyway `12.11.0` (`redgate/flyway:12.11.0-debian13` locally; `spring-boot-starter-flyway` + `flyway-database-postgresql` in Phase 08+, with Hibernate `ddl-auto=validate`, `ADR-010`).
- **Baseline ordering:** `V1__actors.sql` → `V2__orders.sql` → `V3__payments.sql` → `V4__dispatch.sql` → `V5__assignments.sql` → `V6__indexes.sql`.
- **Immutability rule:** Once applied to any shared or deployed database, **never** edit an existing `V*` file; add `V7__*.sql`, etc. Never run `flyway clean` or use `flyway repair` to hide unexpected checksum drift.

---

## 14. Database Verification

### 14.1 Current Environment Status
- Docker CLI `29.6.1` & Compose `v5.1.4` installed; `compose.phase07.yaml` passed offline syntax validation (`exit 0`); static SQL syntax/structure checks passed for all 6 migrations + `checks/smoke.sql`.
- **BLOCKED locally:** Docker Desktop daemon is stopped (`//./pipe/dockerDesktopLinuxEngine` not found); `psql`, `redis-cli`, `flyway`, and `dbeaver` are not installed. Live container, Flyway, `smoke.sql`, concurrency, and Redis commands below are **ready for local execution** once Docker Desktop is started.

### 14.2 Local Startup, Migration & Smoke Runbook (PowerShell)
```powershell
$env:TOMATO_DB_PASSWORD = (Get-Credential -UserName tomato -Message 'Local database password').GetNetworkCredential().Password
docker compose -f compose.phase07.yaml up -d --wait db redis
docker compose -f compose.phase07.yaml run --rm flyway migrate
docker compose -f compose.phase07.yaml run --rm flyway validate
docker compose -f compose.phase07.yaml run --rm flyway info
docker compose -f compose.phase07.yaml run --rm flyway migrate   # Expect 0 pending migrations
Get-Content -Raw .\checks\smoke.sql | docker compose -f compose.phase07.yaml exec -T db psql -U tomato -d tomato_live -v ON_ERROR_STOP=1
docker compose -f compose.phase07.yaml exec redis redis-cli PING
```

### 14.3 DBeaver Connection Settings (GUI Not Verified Here)
- **Type:** PostgreSQL | **Host:** `127.0.0.1` | **Port:** `5432` | **Database:** `tomato_live` | **User:** `tomato` | **Password:** local `TOMATO_DB_PASSWORD`.
- Inspect `public` → Tables (13 business + `flyway_schema_history`), Indexes (14 explicit + PK/UNIQUE), Constraints, Functions (`maintain_rider_load`), and Triggers (`assignment_load`).

### 14.4 Concurrency Tests A–G Runbook *(PENDING Live PostgreSQL 17)*
Historical single-user PostgreSQL 16.2 checks reported in the reference package do **not** validate concurrent behavior on PostgreSQL 17. Run with **two independent connections** (distinct `pg_backend_pid()`) on a disposable test database (or via Phase 08+ Testcontainers `ExecutorService` + `CountDownLatch`):
- **Test A (Concurrent assignment of one order):** Two sessions insert active assignments for the same order using distinct `ACCEPTED` offers → expect 1 commit, 1 `23505` (`uq_active_order`), consistency query returns `0` rows.
- **Test B (Concurrent rider capacity):** Rider with `capacity = 2, active_orders = 1`; two sessions accept offers for distinct `READY` orders → expect 1 commit (`active_orders = 2`), 1 `P7001`.
- **Test C (Rollback after failed assignment):** Insert valid assignment (trigger increments `active_orders`), then raise an error or violate a constraint before `COMMIT` → verify `active_orders` reverts on `ROLLBACK`.
- **Test D (Concurrent assignment closure):** Two sessions run `UPDATE delivery_assignments SET ended_at = clock_timestamp(), end_reason = 'DELIVERED' WHERE order_id = :a AND ended_at IS NULL` → 1 updates 1 row (slot released once), 1 updates 0 rows (`active_orders` never negative).
- **Test E (Concurrent idempotency key):** Two sessions insert `(c, 'k1', hash, orderId)` with `ON CONFLICT DO NOTHING` → 1 wins, second blocks until winner commits/rolls back; if winner rolls back, key remains usable.
- **Test F (Concurrent queue claiming):** Two workers run `claimAvailableJobs` with `FOR UPDATE SKIP LOCKED` → disjoint job sets, distinct `claim_token`s, zero double claims.
- **Test G (Expired worker claim):** Worker A holds `T1`, lease expires, recovery clears claim fields (`PENDING`), Worker B reclaims with `T2`; Worker A executes guarded `UPDATE ... WHERE claim_token = T1` inside offer-insert TX → `0` rows matched → Worker A rolls back.

---

## 15. Future Improvements

- Restricted runtime PostgreSQL role (`GRANT SELECT/INSERT/UPDATE` excluding direct `UPDATE (active_orders)` on `riders`).
- Read replica for `admin` dashboards and AI support queries if load approaches city scale.
- Partitioning `order_status_history`, `payment_events`, and `dispatch_jobs` by month once row counts exceed tens of millions.
- Optional terminal-immutability trigger on `delivery_offers` (preventing `ACCEPTED → CANCELLED`) only if needed after integration tests.
- Automated retention/archival job for completed `dispatch_jobs` and expired `idempotency_records`.
- Reconcile `currency` default (`'INR'`) and public API monetary denomination against official competition brief.
