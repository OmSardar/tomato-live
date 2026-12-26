-- check-dispatch.sql
-- Tomato Live Phase 15: Read-only dispatch, offer, assignment, and rider-capacity invariant audit.
-- Expected result for every invariant query (sections 4-11): 0 rows.

-- 1. Dispatch job status overview
SELECT status, COUNT(*) AS job_count
FROM dispatch_jobs
GROUP BY status
ORDER BY status;

-- 2. Delivery offer status overview
SELECT status, COUNT(*) AS offer_count
FROM delivery_offers
GROUP BY status
ORDER BY status;

-- 3. Active delivery assignments overview
SELECT COUNT(*) AS active_assignments
FROM delivery_assignments
WHERE ended_at IS NULL;

-- 4. INVARIANT: Multiple active assignments per order (expected: 0 rows)
SELECT order_id, COUNT(*) AS active_count
FROM delivery_assignments
WHERE ended_at IS NULL
GROUP BY order_id
HAVING COUNT(*) > 1;

-- 5. INVARIANT: Multiple PENDING offers per order (expected: 0 rows)
SELECT order_id, COUNT(*) AS pending_count
FROM delivery_offers
WHERE status = 'PENDING'
GROUP BY order_id
HAVING COUNT(*) > 1;

-- 6. INVARIANT: Multiple live dispatch jobs per order (expected: 0 rows)
SELECT order_id, COUNT(*) AS live_job_count
FROM dispatch_jobs
WHERE status IN ('PENDING', 'PROCESSING')
GROUP BY order_id
HAVING COUNT(*) > 1;

-- 7. INVARIANT: Rider capacity violations (expected: 0 rows)
SELECT id, capacity, active_orders
FROM riders
WHERE active_orders > capacity;

-- 8. INVARIANT: Negative rider active order counters (expected: 0 rows)
SELECT id, capacity, active_orders
FROM riders
WHERE active_orders < 0;

-- 9. INVARIANT: Stored active_orders vs. actual active assignments mismatch (expected: 0 rows)
SELECT r.id, r.capacity, r.active_orders, COUNT(a.id) AS actual_active
FROM riders r
LEFT JOIN delivery_assignments a
  ON a.rider_id = r.id AND a.ended_at IS NULL
GROUP BY r.id, r.capacity, r.active_orders
HAVING COUNT(a.id) <> r.active_orders;

-- 10. INVARIANT: Offers accepted at or after expiration (expected: 0 rows)
SELECT id, order_id, rider_id, created_at, accepted_at, expires_at
FROM delivery_offers
WHERE status = 'ACCEPTED'
  AND (accepted_at IS NULL OR accepted_at < created_at OR accepted_at >= expires_at);

-- 11. INVARIANT: Live dispatch jobs or pending offers for terminal/ineligible orders (expected: 0 rows)
SELECT o.id AS order_id, o.status AS order_status, j.id AS live_job_id, f.id AS pending_offer_id
FROM orders o
LEFT JOIN dispatch_jobs j
  ON j.order_id = o.id AND j.status IN ('PENDING', 'PROCESSING')
LEFT JOIN delivery_offers f
  ON f.order_id = o.id AND f.status = 'PENDING'
WHERE o.status IN ('DELIVERED', 'CANCELLED')
  AND (j.id IS NOT NULL OR f.id IS NOT NULL);
