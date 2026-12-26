-- V5__assignments.sql
-- Tomato Live Phase 07: Confirmed delivery assignments and SINGLE authoritative rider capacity trigger.
-- Architectural decision (supersedes explicit Java active_orders UPDATEs in earlier Phase 06 draft; see ADR-005 amendment & ADR-015):
--   ONLY the assignment_load trigger below increments and decrements riders.active_orders.
--   Java services MUST NOT update riders.active_orders directly (map active_orders read-only in JPA).
-- Hardened vs. reference package:
--   1. Added SET search_path = public, pg_temp on maintain_rider_load() to prevent search_path hijacking.
--   2. Guarded decrement with AND active_orders > 0 and raised explicit SQLSTATE P7002 if no row updated (consistency safeguard).
--   3. Assigned explicit SQLSTATE P7003 on disallowed DELETE of historical assignment rows.
--   4. Assigned explicit SQLSTATE P7004 on invalid INSERT/UPDATE lifecycle mutations.
-- Permitted lifecycle operations on delivery_assignments:
--   - INSERT: active row (ended_at IS NULL) referencing an ACCEPTED delivery_offer with matching (offer_id, order_id, rider_id).
--   - UPDATE: closing an active row (OLD.ended_at IS NULL -> NEW.ended_at IS NOT NULL) without mutating immutable identity columns.
--   - DELETE: forbidden (history is preserved).

CREATE TABLE delivery_assignments (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id    uuid        NOT NULL REFERENCES orders (id),
    rider_id    uuid        NOT NULL REFERENCES riders (id),
    offer_id    uuid        NOT NULL UNIQUE,
    assigned_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ended_at    timestamptz,
    end_reason  text        CHECK (end_reason IN ('DELIVERED', 'CANCELLED', 'REASSIGNED')),
    CHECK ((ended_at IS NULL) = (end_reason IS NULL)),
    CHECK (ended_at >= assigned_at),
    FOREIGN KEY (offer_id, order_id, rider_id) REFERENCES delivery_offers (id, order_id, rider_id)
);

-- AFTER trigger avoids incrementing counters for rows skipped by ON CONFLICT DO NOTHING.
CREATE FUNCTION maintain_rider_load()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = public, pg_temp
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.ended_at IS NOT NULL OR NOT EXISTS (
            SELECT 1
            FROM delivery_offers
            WHERE id = NEW.offer_id
              AND status = 'ACCEPTED'
        ) THEN
            RAISE EXCEPTION 'Expected a new active assignment referencing an accepted offer'
                USING ERRCODE = 'P7004';
        END IF;

        UPDATE riders
        SET active_orders = active_orders + 1,
            updated_at    = clock_timestamp()
        WHERE id = NEW.rider_id
          AND enabled = TRUE
          AND active_orders < capacity;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'RIDER_CAPACITY_UNAVAILABLE'
                USING ERRCODE = 'P7001';
        END IF;

    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.ended_at IS NOT NULL
           OR NEW.ended_at IS NULL
           OR (OLD.id, OLD.order_id, OLD.rider_id, OLD.offer_id, OLD.assigned_at)
              IS DISTINCT FROM (NEW.id, NEW.order_id, NEW.rider_id, NEW.offer_id, NEW.assigned_at)
        THEN
            RAISE EXCEPTION 'Only closing an active assignment is allowed'
                USING ERRCODE = 'P7004';
        END IF;

        UPDATE riders
        SET active_orders = active_orders - 1,
            updated_at    = clock_timestamp()
        WHERE id = OLD.rider_id
          AND active_orders > 0;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'RIDER_CAPACITY_CONSISTENCY_ERROR'
                USING ERRCODE = 'P7002';
        END IF;

    ELSE
        RAISE EXCEPTION 'Close assignments instead of deleting history'
            USING ERRCODE = 'P7003';
    END IF;

    RETURN NULL;
END;
$$;

CREATE TRIGGER assignment_load
AFTER INSERT OR UPDATE OR DELETE ON delivery_assignments
FOR EACH ROW EXECUTE FUNCTION maintain_rider_load();
