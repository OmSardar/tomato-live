# Indexing Strategy — Tomato Live

> **Status:** Phase 07 completed locally (`V6__indexes.sql`). No representative dataset or `EXPLAIN ANALYZE` plans have been executed yet (Docker Desktop daemon stopped locally). Zero measured latency claims are made.

## 1. Design Principles

1. **Zero redundant indexes:** Do not duplicate indexes already automatically created by PostgreSQL for `PRIMARY KEY` and `UNIQUE` constraints.
2. **Partial indexes for hot working sets:** Completed deliveries, expired offers, and finished dispatch jobs dominate storage over time; partial predicates keep active dispatch/polling indexes tiny in memory.
3. **Key-order matches query pattern:** Equality columns first (or selective filter), range/sort columns next (`ORDER BY` / `LIMIT`).
4. **Measured before expanding:** Add further indexes only when real `EXPLAIN (ANALYZE, BUFFERS)` output demonstrates a bottleneck.

---

## 2. Partial Unique Indexes (Correctness Invariants)

| Index Name | Table & Columns | Partial Predicate | Business Invariant / Query | Write & Storage Overhead |
|---|---|---|---|---|
| `uq_users_email_lower` | `users (lower(email))` | `WHERE email IS NOT NULL` | Case-insensitive unique login emails (`V1` omitted inline `UNIQUE` to avoid duplication) | Minimal (low write volume on `users`) |
| `uq_active_order` | `delivery_assignments (order_id)` | `WHERE ended_at IS NULL` | `≤ 1` active assignment per order (`BR-07`, `NFR-020`). Historical closed rows allowed. | Very small (only active orders indexed) |
| `uq_pending_offer` | `delivery_offers (order_id)` | `WHERE status = 'PENDING'` | `≤ 1` `PENDING` offer per order. Retry offers require expiring/closing the prior offer first. | Very small (only live 30s offers indexed) |
| `uq_live_job` | `dispatch_jobs (order_id)` | `WHERE status IN ('PENDING', 'PROCESSING')` | `≤ 1` live dispatch job per order (`ADR-004`). Prevents duplicate retry enqueues while keeping historical jobs. | Very small (shrinks as jobs complete) |

---

## 3. Performance Indexes (`V6__indexes.sql`)

| Index Name | Table & Columns | Partial Predicate | Target Query & Expected Benefit | Write / Storage Overhead |
|---|---|---|---|---|
| `ix_queue` | `dispatch_jobs (available_at, id)` | `WHERE status = 'PENDING'` | Worker claim query: `ORDER BY available_at, id LIMIT 4 FOR UPDATE SKIP LOCKED` — index scan avoids sorting historical rows | Low; hot entries churn quickly (monitor bloat / autovacuum) |
| `ix_recovery` | `dispatch_jobs (claim_expires_at)` | `WHERE status = 'PROCESSING'` | Recovery sweep for expired worker leases (`claim_expires_at < clock_timestamp()`) | Tiny; only in-flight jobs |
| `ix_rider_offers` | `delivery_offers (rider_id, expires_at)` | `WHERE status = 'PENDING'` | Rider offer polling (`GET /api/riders/{id}/offers`, ~`20–2,000 RPS` in Phase 03) | Tiny; only unexpired `PENDING` offers |
| `ix_expiration` | `delivery_offers (expires_at)` | `WHERE status = 'PENDING'` | Offer expiration sweeper (`expires_at <= clock_timestamp()`) | Tiny; index-only scan on due offers |
| `ix_active_rider` | `delivery_assignments (rider_id)` | `WHERE ended_at IS NULL` | Active deliveries for rider (5s tracking fan-out lookup + capacity audit) | Tiny; `≤ capacity` entries per online rider |
| `ix_customer_orders` | `orders (customer_id, created_at DESC)` | *(none)* | Customer order history sorted newest-first without external sort | Moderate (grows with total orders; ~`50k/day`) |
| `ix_restaurant_orders` | `orders (restaurant_id, status, created_at)` | *(none)* | Restaurant dashboard filtered by status (`PLACED`/`ACCEPTED`/`READY`) ordered by arrival | Moderate (grows with orders) |
| `ix_history` | `order_status_history (order_id, changed_at)` | *(none)* | Order timeline & grounded AI support tool retrieval in chronological order | Moderate (`~5–6` rows/order) |
| `ix_items` | `order_items (order_id)` | *(none)* | FK join loading line items for order detail (`~3` items/order) | Low–moderate |
| `ix_events` | `payment_events (order_id)` | *(none)* | FK lookup for payment audit & AI evidence (since PK is `(provider, event_id)`) | Low |

---

## 4. Redundancy Audit (Constraints Already Providing Indexes)

PostgreSQL automatically creates unique B-tree indexes for these PK/`UNIQUE` declarations, so **no duplicate indexes** were added in `V6`:

| Constraint | Automatic Index Covers |
|---|---|
| `payments UNIQUE (order_id)` | Payment lookup by `order_id` |
| `orders UNIQUE (id, customer_id)` | Deferred idempotency FK target |
| `orders UNIQUE (id, total, currency)` | Composite payment FK target |
| `idempotency_records UNIQUE (customer_id, idempotency_key)` | Key claim lookup (leading `customer_id` covers FK too) |
| `idempotency_records UNIQUE (order_id)` | Order lookup on `idempotency_records` |
| `delivery_offers UNIQUE (id, order_id, rider_id)` | Composite assignment FK target |
| `delivery_offers UNIQUE (order_id, attempt_number)` | Leading `order_id` covers offer lookups by order |
| `delivery_assignments UNIQUE (offer_id)` | Assignment lookup by offer |
| `customers|restaurants|riders UNIQUE (user_id)` | Profile lookup by `user_id` |
| `payment_events PRIMARY KEY (provider, event_id)` | Replay deduplication lookup |

---

## 5. Planned Verification via `EXPLAIN (ANALYZE, BUFFERS)` *(PENDING)*

Once Docker PostgreSQL 17 is running and seeded with representative data (e.g., `10,000+` historical orders / `500` active jobs), inspect:
1. Dispatch claim query → expect `Index Scan using ix_queue` (no sequential scan or external sort).
2. Expired lease sweep → expect `Index Scan using ix_recovery`.
3. Rider polling → expect `Index Scan using ix_rider_offers`.
4. Offer expiration sweep → expect `Index Scan using ix_expiration`.
5. Active assignments per rider (tracking fan-out) → expect `Index Scan using ix_active_rider`.
6. Customer order history & restaurant dashboard → expect `ix_customer_orders` / `ix_restaurant_orders`.
7. Monitor `pg_stat_user_tables` (`n_dead_tup`) on `dispatch_jobs` and `delivery_offers` because frequent status updates create dead tuples; tune autovacuum scale factor only if bloat appears.
