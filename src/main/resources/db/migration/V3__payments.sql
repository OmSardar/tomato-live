-- V3__payments.sql
-- Tomato Live Phase 07: Order payment state and immutable provider webhook event deduplication ledger.
-- Hardened vs. reference package:
--   1. Added currency (default 'INR' — provisional) and composite FK (order_id, amount, currency) -> orders(id, total, currency)
--      so both monetary amount AND currency match the order.
--   2. Added optional provider_ref and updated_at on payments (aligned with Phase 06 LLD).
--   3. Scoped payment_events primary key by (provider, event_id) with default 'mock-pay' so multiple providers cannot collide on event IDs.
--   4. Added non-blank checks on provider, event_id, event_type, and payload_hash.
-- Note: Duplicate event IDs are blocked by PRIMARY KEY (provider, event_id).
--       Repeated successful business effects under *different* event IDs are prevented by locking/updating payments conditionally
--       (only PENDING/FAILED -> SUCCEEDED) in the PaymentService transaction.

CREATE TABLE payments (
    id           uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id     uuid        NOT NULL UNIQUE,
    amount       bigint      NOT NULL CHECK (amount > 0),
    currency     text        NOT NULL DEFAULT 'INR' CHECK (currency ~ '^[A-Z]{3}$'),
    status       text        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    provider_ref text        CHECK (provider_ref IS NULL OR btrim(provider_ref) <> ''),
    paid_at      timestamptz,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CHECK ((status = 'SUCCEEDED') = (paid_at IS NOT NULL)),
    FOREIGN KEY (order_id, amount, currency) REFERENCES orders (id, total, currency)
);

CREATE TABLE payment_events (
    provider     text        NOT NULL DEFAULT 'mock-pay' CHECK (btrim(provider) <> ''),
    event_id     text        NOT NULL CHECK (btrim(event_id) <> ''),
    order_id     uuid        NOT NULL REFERENCES payments (order_id),
    event_type   text        NOT NULL CHECK (btrim(event_type) <> ''),
    payload_hash text        NOT NULL CHECK (btrim(payload_hash) <> ''),
    processed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (provider, event_id)
);
