-- V4__dispatch.sql
-- Tomato Live Phase 07: Durable PostgreSQL dispatch job queue and time-limited delivery offers.
-- Hardened vs. reference package:
--   1. Added CHECK enforcing that PENDING dispatch jobs have cleared claim fields (claimed_at, claim_token, claim_expires_at IS NULL),
--      guaranteeing clean state after retry scheduling or expired-claim recovery.
--   2. Added CHECK requiring attempt_count > 0 when status = 'PROCESSING'.
-- Note: delivery_offers uses statement_timestamp() (not now() and not clock_timestamp()) for BOTH created_at and expires_at defaults.
--       - now() freezes for the whole transaction, skewing multi-statement retries.
--       - clock_timestamp() advances between column default evaluations, which can violate expires_at = created_at + 30 seconds.
--       - statement_timestamp() is fresh per statement yet identical across both defaults in a single INSERT.
-- Note: In PostgreSQL, CHECK (accepted_at >= created_at AND accepted_at < expires_at) evaluates to UNKNOWN (passes) when accepted_at IS NULL,
--       while CHECK ((status = 'ACCEPTED') = (accepted_at IS NOT NULL)) strictly forbids ACCEPTED without a valid timestamp and non-ACCEPTED with one.

CREATE TABLE dispatch_jobs (
    id               uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id         uuid        NOT NULL REFERENCES orders (id),
    status           text        NOT NULL DEFAULT 'PENDING'
                         CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    attempt_count    integer     NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    available_at     timestamptz NOT NULL DEFAULT now(),
    claimed_at       timestamptz,
    claim_expires_at timestamptz,
    claim_token      uuid,
    last_error       text,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CHECK (
        status <> 'PENDING'
        OR (claimed_at IS NULL AND claim_token IS NULL AND claim_expires_at IS NULL)
    ),
    CHECK (
        status <> 'PROCESSING'
        OR (
            claimed_at IS NOT NULL
            AND claim_token IS NOT NULL
            AND claim_expires_at IS NOT NULL
            AND claim_expires_at > claimed_at
            AND attempt_count > 0
        )
    )
);

CREATE TABLE delivery_offers (
    id              uuid             PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id        uuid             NOT NULL REFERENCES orders (id),
    rider_id        uuid             NOT NULL REFERENCES riders (id),
    status          text             NOT NULL DEFAULT 'PENDING'
                        CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'CANCELLED')),
    distance_meters double precision NOT NULL CHECK (distance_meters >= 0),
    attempt_number  integer          NOT NULL CHECK (attempt_number > 0),
    created_at      timestamptz      NOT NULL DEFAULT statement_timestamp(),
    expires_at      timestamptz      NOT NULL DEFAULT statement_timestamp() + interval '30 seconds',
    accepted_at     timestamptz,
    CHECK (expires_at = created_at + interval '30 seconds'),
    CHECK ((status = 'ACCEPTED') = (accepted_at IS NOT NULL)),
    CHECK (accepted_at >= created_at AND accepted_at < expires_at),
    UNIQUE (id, order_id, rider_id),
    UNIQUE (order_id, attempt_number)
);
