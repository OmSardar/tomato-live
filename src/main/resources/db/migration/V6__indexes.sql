-- V6__indexes.sql
-- Tomato Live Phase 07: Partial unique invariants and targeted query-path performance indexes.
-- Note: Avoids redundant indexes on columns already covered by PK or UNIQUE constraints
--       (e.g., payments.order_id, idempotency_records(customer_id, idempotency_key), idempotency_records.order_id,
--        delivery_offers(order_id, attempt_number), delivery_assignments.offer_id).

-- Case-insensitive unique email index (replaces inline case-sensitive UNIQUE on users.email in V1)
CREATE UNIQUE INDEX uq_users_email_lower
    ON users (lower(email))
    WHERE email IS NOT NULL;

-- Required partial unique business invariants
CREATE UNIQUE INDEX uq_active_order
    ON delivery_assignments (order_id)
    WHERE ended_at IS NULL;

CREATE UNIQUE INDEX uq_pending_offer
    ON delivery_offers (order_id)
    WHERE status = 'PENDING';

CREATE UNIQUE INDEX uq_live_job
    ON dispatch_jobs (order_id)
    WHERE status IN ('PENDING', 'PROCESSING');

-- Dispatch queue & worker lease recovery indexes
CREATE INDEX ix_queue
    ON dispatch_jobs (available_at, id)
    WHERE status = 'PENDING';

CREATE INDEX ix_recovery
    ON dispatch_jobs (claim_expires_at)
    WHERE status = 'PROCESSING';

-- Rider polling, offer expiration & active-delivery lookup indexes
CREATE INDEX ix_rider_offers
    ON delivery_offers (rider_id, expires_at)
    WHERE status = 'PENDING';

CREATE INDEX ix_expiration
    ON delivery_offers (expires_at)
    WHERE status = 'PENDING';

CREATE INDEX ix_active_rider
    ON delivery_assignments (rider_id)
    WHERE ended_at IS NULL;

-- Order dashboards & foreign-key lookup indexes
CREATE INDEX ix_customer_orders
    ON orders (customer_id, created_at DESC);

CREATE INDEX ix_restaurant_orders
    ON orders (restaurant_id, status, created_at);

CREATE INDEX ix_history
    ON order_status_history (order_id, changed_at);

CREATE INDEX ix_items
    ON order_items (order_id);

CREATE INDEX ix_events
    ON payment_events (order_id);
