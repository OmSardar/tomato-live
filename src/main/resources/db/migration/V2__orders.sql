-- V2__orders.sql
-- Tomato Live Phase 07: Orders, items, lifecycle status history, and customer-scoped idempotency records.
-- Hardened vs. reference package:
--   1. Added provisional currency column (ISO 4217 3-letter code, default 'INR' — Needs Brief Verification) and UNIQUE (id, total, currency).
--   2. Added CHECK constraints validating order_status_history.previous_status and new_status against legal OrderStatus values.
--   3. Added non-blank checks on order_items.name and idempotency_records.request_hash.
--   4. Added response_status HTTP range check (100..599) and paired nullability CHECK ((response_body IS NULL) = (response_status IS NULL)).
-- Note: Status CHECK constraints validate individual enum values only; legal transition ordering is enforced by the application OrderTransitionPolicy.
-- Note: Internal monetary amounts use BIGINT minor currency units (e.g., paise/cents). Public API denomination remains unresolved pending competition brief.

CREATE TABLE orders (
    id                 uuid             PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id        uuid             NOT NULL REFERENCES customers (id),
    restaurant_id      uuid             NOT NULL REFERENCES restaurants (id),
    status             text             NOT NULL DEFAULT 'PLACED'
                           CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    total              bigint           NOT NULL CHECK (total > 0),
    currency           text             NOT NULL DEFAULT 'INR' CHECK (currency ~ '^[A-Z]{3}$'),
    delivery_latitude  double precision NOT NULL CHECK (delivery_latitude BETWEEN -90 AND 90),
    delivery_longitude double precision NOT NULL CHECK (delivery_longitude BETWEEN -180 AND 180),
    created_at         timestamptz      NOT NULL DEFAULT now(),
    updated_at         timestamptz      NOT NULL DEFAULT now(),
    accepted_at        timestamptz,
    ready_at           timestamptz,
    picked_up_at       timestamptz,
    delivered_at       timestamptz,
    cancelled_at       timestamptz,
    UNIQUE (id, customer_id),
    UNIQUE (id, total, currency)
);

CREATE TABLE order_items (
    id         uuid    PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id   uuid    NOT NULL REFERENCES orders (id),
    name       text    NOT NULL CHECK (btrim(name) <> ''),
    quantity   integer NOT NULL CHECK (quantity > 0),
    unit_price bigint  NOT NULL CHECK (unit_price >= 0)
);

CREATE TABLE order_status_history (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id        uuid        NOT NULL REFERENCES orders (id),
    previous_status text        CHECK (previous_status IS NULL OR previous_status IN
                                    ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    new_status      text        NOT NULL CHECK (new_status IN
                                    ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    changed_by      uuid        REFERENCES users (id),
    changed_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    reason          text
);

-- Generate the order UUID in Java before claiming the key.
-- DEFERRABLE INITIALLY DEFERRED allows claiming the key prior to inserting the order within the same transaction,
-- while guaranteeing the referenced (order_id, customer_id) row exists at COMMIT (failed TX rolls back the claim).
CREATE TABLE idempotency_records (
    id              uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id     uuid         NOT NULL REFERENCES customers (id),
    idempotency_key varchar(255) NOT NULL CHECK (btrim(idempotency_key) <> ''),
    request_hash    text         NOT NULL CHECK (btrim(request_hash) <> ''),
    order_id        uuid         NOT NULL UNIQUE,
    response_body   jsonb,
    response_status integer      CHECK (response_status IS NULL OR response_status BETWEEN 100 AND 599),
    created_at      timestamptz  NOT NULL DEFAULT now(),
    CHECK ((response_body IS NULL) = (response_status IS NULL)),
    UNIQUE (customer_id, idempotency_key),
    FOREIGN KEY (order_id, customer_id) REFERENCES orders (id, customer_id)
        DEFERRABLE INITIALLY DEFERRED
);
