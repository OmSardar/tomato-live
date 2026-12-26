-- Tomato Live Phase 18: Read-only Database Integrity & Historical Concurrency Audit
-- Safe to execute repeatedly (SELECT statements only; zero mutations).
-- Uses half-open assignment intervals [assigned_at, ended_at) where end (-1, sort_order 0)
-- precedes start (+1, sort_order 1) at equal timestamps.
-- Note: Timestamp tie ordering has microsecond resolution in PostgreSQL; keep deterministic
--       Java concurrency tests (DispatchIT) alongside this audit as primary proof.

-- 1. Duplicate active assignments per order (expected: 0)
SELECT 'duplicate_active_assignments' AS check_name, COUNT(*) AS violations
FROM (
    SELECT order_id
    FROM delivery_assignments
    WHERE ended_at IS NULL
    GROUP BY order_id
    HAVING COUNT(*) > 1
) x;

-- 2. Historical overlapping assignments for the same order (half-open sweep-line; expected: 0)
WITH order_events AS (
    SELECT order_id, assigned_at AS ts, 1 AS delta, 1 AS sort_order
    FROM delivery_assignments
    UNION ALL
    SELECT order_id, ended_at AS ts, -1 AS delta, 0 AS sort_order
    FROM delivery_assignments
    WHERE ended_at IS NOT NULL
),
order_running AS (
    SELECT order_id,
           SUM(delta) OVER (
               PARTITION BY order_id
               ORDER BY ts ASC, sort_order ASC
               ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
           ) AS concurrent_assignments
    FROM order_events
)
SELECT 'historical_overlapping_order_assignments' AS check_name, COUNT(*) AS violations
FROM (
    SELECT order_id
    FROM order_running
    GROUP BY order_id
    HAVING MAX(concurrent_assignments) > 1 OR MIN(concurrent_assignments) < 0
) x;

-- 3. Current rider capacity violations (expected: 0)
SELECT 'rider_capacity_violations' AS check_name, COUNT(*) AS violations
FROM riders
WHERE active_orders > capacity;

-- 4. Negative rider active_orders counters (expected: 0)
SELECT 'negative_rider_counters' AS check_name, COUNT(*) AS violations
FROM riders
WHERE active_orders < 0;

-- 5. Rider counter vs active assignment count mismatch (expected: 0)
SELECT 'rider_counter_mismatches' AS check_name, COUNT(*) AS violations
FROM (
    SELECT r.id
    FROM riders r
    LEFT JOIN delivery_assignments a ON a.rider_id = r.id AND a.ended_at IS NULL
    GROUP BY r.id, r.active_orders
    HAVING COUNT(a.id) <> r.active_orders
) x;

-- 6. Historical peak rider load violations (half-open sweep-line; expected: 0)
WITH rider_events AS (
    SELECT rider_id, assigned_at AS ts, 1 AS delta, 1 AS sort_order
    FROM delivery_assignments
    UNION ALL
    SELECT rider_id, ended_at AS ts, -1 AS delta, 0 AS sort_order
    FROM delivery_assignments
    WHERE ended_at IS NOT NULL
),
rider_running AS (
    SELECT rider_id,
           SUM(delta) OVER (
               PARTITION BY rider_id
               ORDER BY ts ASC, sort_order ASC
               ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
           ) AS running_load
    FROM rider_events
)
SELECT 'historical_rider_capacity_violations' AS check_name, COUNT(*) AS violations
FROM (
    SELECT r.id
    FROM riders r
    JOIN rider_running rr ON rr.rider_id = r.id
    GROUP BY r.id, r.capacity
    HAVING MAX(rr.running_load) > r.capacity OR MIN(rr.running_load) < 0
) x;

-- 7. Summary: global historical maximum rider load observed
WITH rider_events AS (
    SELECT rider_id, assigned_at AS ts, 1 AS delta, 1 AS sort_order
    FROM delivery_assignments
    UNION ALL
    SELECT rider_id, ended_at AS ts, -1 AS delta, 0 AS sort_order
    FROM delivery_assignments
    WHERE ended_at IS NOT NULL
),
rider_running AS (
    SELECT rider_id,
           SUM(delta) OVER (
               PARTITION BY rider_id
               ORDER BY ts ASC, sort_order ASC
               ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
           ) AS running_load
    FROM rider_events
)
SELECT 'max_database_load' AS check_name, COALESCE(MAX(running_load), 0) AS violations
FROM rider_running;

-- 8. Multiple pending delivery offers per order (expected: 0)
SELECT 'duplicate_pending_offers' AS check_name, COUNT(*) AS violations
FROM (
    SELECT order_id
    FROM delivery_offers
    WHERE status = 'PENDING'
    GROUP BY order_id
    HAVING COUNT(*) > 1
) x;

-- 9. Multiple live dispatch jobs per order (expected: 0)
SELECT 'duplicate_live_dispatch_jobs' AS check_name, COUNT(*) AS violations
FROM (
    SELECT order_id
    FROM dispatch_jobs
    WHERE status IN ('PENDING', 'PROCESSING')
    GROUP BY order_id
    HAVING COUNT(*) > 1
) x;

-- 10. Accepted offers missing accepted_at or accepted at/after expires_at (expected: 0)
SELECT 'invalid_accepted_offers' AS check_name, COUNT(*) AS violations
FROM delivery_offers
WHERE status = 'ACCEPTED'
  AND (accepted_at IS NULL OR accepted_at < created_at OR accepted_at >= expires_at);

-- 11. Terminal orders with outstanding pending offers (expected: 0)
SELECT 'terminal_orders_with_pending_offers' AS check_name, COUNT(*) AS violations
FROM orders o
JOIN delivery_offers off ON off.order_id = o.id
WHERE o.status IN ('DELIVERED', 'CANCELLED')
  AND off.status = 'PENDING';

-- 12. Terminal orders with active assignments (expected: 0)
SELECT 'terminal_orders_with_active_assignments' AS check_name, COUNT(*) AS violations
FROM orders o
JOIN delivery_assignments a ON a.order_id = o.id
WHERE o.status IN ('DELIVERED', 'CANCELLED')
  AND a.ended_at IS NULL;

-- 13. Terminal orders with live dispatch jobs (expected: 0)
SELECT 'terminal_orders_with_live_dispatch_jobs' AS check_name, COUNT(*) AS violations
FROM orders o
JOIN dispatch_jobs j ON j.order_id = o.id
WHERE o.status IN ('DELIVERED', 'CANCELLED')
  AND j.status IN ('PENDING', 'PROCESSING');

-- 14. Delivered orders missing SUCCEEDED payment (expected: 0)
SELECT 'delivered_orders_unpaid' AS check_name, COUNT(*) AS violations
FROM orders o
LEFT JOIN payments p ON p.order_id = o.id
WHERE o.status = 'DELIVERED'
  AND p.status IS DISTINCT FROM 'SUCCEEDED';

-- 15. Duplicate payment events by (provider, event_id) (expected: 0)
SELECT 'duplicate_payment_events' AS check_name, COUNT(*) AS violations
FROM (
    SELECT provider, event_id
    FROM payment_events
    GROUP BY provider, event_id
    HAVING COUNT(*) > 1
) x;

-- 16. Invalid assignment lifecycle timestamps/end_reason pairing (expected: 0)
SELECT 'invalid_assignment_timestamps' AS check_name, COUNT(*) AS violations
FROM delivery_assignments
WHERE (ended_at IS NULL) <> (end_reason IS NULL)
   OR (ended_at IS NOT NULL AND ended_at < assigned_at);

-- 17. Remaining open active assignments (expected: 0 after completed simulation)
SELECT 'remaining_active_assignments' AS check_name, COUNT(*) AS violations
FROM delivery_assignments
WHERE ended_at IS NULL;
