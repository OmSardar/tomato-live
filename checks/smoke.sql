-- checks/smoke.sql
-- Tomato Live Phase 07 — Transaction-scoped SQL constraint & trigger smoke test.
-- Safe for local development database: entire fixture executes inside BEGIN ... ROLLBACK.
-- NOTE: Single-session smoke testing verifies schema constraints and trigger mechanics only;
--       it does NOT replace multi-connection concurrency tests or HTTP API integration tests.

BEGIN;

DO $$
DECLARE
    c       uuid := gen_random_uuid();
    c2      uuid := gen_random_uuid();
    c2o     uuid := gen_random_uuid();
    r       uuid := gen_random_uuid();
    s       uuid := gen_random_uuid();
    a       uuid := gen_random_uuid();
    b       uuid := gen_random_uuid();
    o1      uuid := gen_random_uuid();
    o2      uuid := gen_random_uuid();
    o3      uuid := gen_random_uuid();
    o4      uuid := gen_random_uuid();
    j1      uuid := gen_random_uuid();
    j2      uuid := gen_random_uuid();
    evt1    uuid := gen_random_uuid();
    bad_cnt integer;
BEGIN
    -- 1. Baseline valid actors (omitting role confirms DEFAULT + composite FK compatibility)
    INSERT INTO users (id, name, email, role) VALUES
        (c,  'Customer One', 'Alice@Example.com', 'CUSTOMER'),
        (c2, 'Customer Two', 'bob@example.com',   'CUSTOMER'),
        (r,  'Rider One',    'rider@example.com', 'RIDER'),
        (s,  'Shop One',     'shop@example.com',  'RESTAURANT');

    -- Case-insensitive unique email check
    BEGIN
        INSERT INTO users (id, name, email, role)
        VALUES (gen_random_uuid(), 'Duplicate Alice', 'alice@example.com', 'CUSTOMER');
        RAISE EXCEPTION 'FAIL: case-insensitive duplicate email accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    INSERT INTO customers (id, user_id) VALUES (c, c), (c2, c2);
    INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (s, s, 'Shop One', 22.5726, 88.3639);
    INSERT INTO riders (id, user_id, capacity) VALUES (r, r, 1);

    -- Role-profile mismatch rejection (CUSTOMER user cannot own a rider profile)
    BEGIN
        INSERT INTO riders (id, user_id, capacity) VALUES (gen_random_uuid(), c, 1);
        RAISE EXCEPTION 'FAIL: mismatched role profile accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;

    -- 2. Deferred FK idempotency claim before order insert (customer-scoped)
    INSERT INTO idempotency_records (customer_id, idempotency_key, request_hash, order_id)
    VALUES (c, 'idem-key-1', 'sha256-hash-a', a);

    INSERT INTO orders (id, customer_id, restaurant_id, status, total, currency, delivery_latitude, delivery_longitude) VALUES
        (a, c, s, 'READY', 5000, 'INR', 22.58, 88.37),
        (b, c, s, 'READY', 5000, 'INR', 22.59, 88.38);

    INSERT INTO order_items (order_id, name, quantity, unit_price) VALUES
        (a, 'Margherita Pizza', 1, 5000),
        (b, 'Veg Burger',       2, 2500);

    INSERT INTO order_status_history (order_id, previous_status, new_status, changed_by) VALUES
        (a, NULL, 'PLACED', c),
        (a, 'PLACED', 'READY', s);

    SET CONSTRAINTS ALL IMMEDIATE;

    -- Different customer MAY use the same idempotency key (customer-scoped uniqueness)
    INSERT INTO orders (id, customer_id, restaurant_id, status, total, currency, delivery_latitude, delivery_longitude)
    VALUES (c2o, c2, s, 'PLACED', 2500, 'INR', 22.60, 88.39);
    INSERT INTO idempotency_records (customer_id, idempotency_key, request_hash, order_id)
    VALUES (c2, 'idem-key-1', 'sha256-hash-c2', c2o);

    -- Duplicate idempotency key for same customer rejected
    BEGIN
        INSERT INTO idempotency_records (customer_id, idempotency_key, request_hash, order_id)
        VALUES (c, 'idem-key-1', 'sha256-hash-dup', b);
        RAISE EXCEPTION 'FAIL: duplicate customer idempotency key accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    -- 3. Payment amount & currency composite FK + replay deduplication
    BEGIN
        INSERT INTO payments (order_id, amount, currency) VALUES (a, 123, 'INR');
        RAISE EXCEPTION 'FAIL: wrong payment amount accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;

    BEGIN
        INSERT INTO payments (order_id, amount, currency) VALUES (a, 5000, 'USD');
        RAISE EXCEPTION 'FAIL: wrong payment currency accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;

    INSERT INTO payments (order_id, amount, currency, status, paid_at) VALUES
        (a, 5000, 'INR', 'SUCCEEDED', now()),
        (b, 5000, 'INR', 'SUCCEEDED', now());

    INSERT INTO payment_events (provider, event_id, order_id, event_type, payload_hash, processed_at)
    VALUES ('mock-pay', evt1::text, a, 'payment.succeeded', 'hash-evt-1', clock_timestamp());

    BEGIN
        INSERT INTO payment_events (provider, event_id, order_id, event_type, payload_hash, processed_at)
        VALUES ('mock-pay', evt1::text, a, 'payment.succeeded', 'hash-evt-1', clock_timestamp());
        RAISE EXCEPTION 'FAIL: duplicate payment event accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    -- 4. Dispatch jobs: multiple live jobs rejected + PENDING claim-field cleanliness
    INSERT INTO dispatch_jobs (id, order_id, status) VALUES (j1, a, 'PENDING');

    BEGIN
        INSERT INTO dispatch_jobs (id, order_id, status) VALUES (j2, a, 'PENDING');
        RAISE EXCEPTION 'FAIL: duplicate live dispatch job accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    BEGIN
        INSERT INTO dispatch_jobs (id, order_id, status, claimed_at, claim_token, claim_expires_at, attempt_count)
        VALUES (gen_random_uuid(), b, 'PENDING', now(), gen_random_uuid(), now() + interval '15 seconds', 1);
        RAISE EXCEPTION 'FAIL: PENDING job with leftover claim fields accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;

    UPDATE dispatch_jobs
    SET status = 'PROCESSING',
        claimed_at = clock_timestamp(),
        claim_token = gen_random_uuid(),
        claim_expires_at = clock_timestamp() + interval '15 seconds',
        attempt_count = attempt_count + 1
    WHERE id = j1;

    BEGIN
        INSERT INTO dispatch_jobs (id, order_id, status) VALUES (gen_random_uuid(), a, 'PENDING');
        RAISE EXCEPTION 'FAIL: PENDING job while PROCESSING job exists accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    -- 5. Delivery offers: multiple pending offers & exact expiration deadline rejected
    INSERT INTO delivery_offers (id, order_id, rider_id, distance_meters, attempt_number) VALUES
        (o1, a, r, 100, 1),
        (o2, b, r, 200, 1);

    BEGIN
        INSERT INTO delivery_offers (id, order_id, rider_id, distance_meters, attempt_number)
        VALUES (o3, a, r, 100, 2);
        RAISE EXCEPTION 'FAIL: two pending offers for same order accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    BEGIN
        UPDATE delivery_offers SET status = 'ACCEPTED', accepted_at = expires_at WHERE id = o1;
        RAISE EXCEPTION 'FAIL: acceptance at exact expires_at deadline accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;

    -- Valid historical offer progression: expire o1, create o3 (attempt 2), accept o3
    UPDATE delivery_offers SET status = 'EXPIRED' WHERE id = o1;
    INSERT INTO delivery_offers (id, order_id, rider_id, distance_meters, attempt_number)
    VALUES (o3, a, r, 120, 2);
    UPDATE delivery_offers SET status = 'ACCEPTED', accepted_at = clock_timestamp() WHERE id IN (o2, o3);

    -- 6. Invalid assignment-to-offer composite FK rejection (offer o3 belongs to order a, not b)
    BEGIN
        INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (b, r, o3);
        RAISE EXCEPTION 'FAIL: mismatched assignment offer/order composite FK accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;

    -- Reject assignment referencing non-ACCEPTED offer (o1 is EXPIRED)
    BEGIN
        INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (a, r, o1);
        RAISE EXCEPTION 'FAIL: assignment referencing EXPIRED offer accepted';
    EXCEPTION WHEN SQLSTATE 'P7004' THEN NULL;
    END;

    -- 7. Tentative trigger allocation rollback verification
    BEGIN
        INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (a, r, o3);
        IF (SELECT active_orders FROM riders WHERE id = r) <> 1 THEN
            RAISE EXCEPTION 'FAIL: trigger did not allocate capacity inside TX';
        END IF;
        RAISE EXCEPTION 'simulated_rollback' USING ERRCODE = 'P9999';
    EXCEPTION WHEN SQLSTATE 'P9999' THEN NULL;
    END;
    IF (SELECT active_orders FROM riders WHERE id = r) <> 0 THEN
        RAISE EXCEPTION 'FAIL: tentative capacity allocation survived rollback';
    END IF;

    -- 8. Successful allocation, duplicate active assignment rejection & capacity overflow rejection
    INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (a, r, o3);
    IF (SELECT active_orders FROM riders WHERE id = r) <> 1 THEN
        RAISE EXCEPTION 'FAIL: capacity not incremented to 1 on assignment insert';
    END IF;

    -- Historical/extra accepted offer to test partial unique index uq_active_order independently of trigger
    INSERT INTO delivery_offers (id, order_id, rider_id, distance_meters, attempt_number, status, accepted_at)
    VALUES (o4, a, r, 100, 3, 'ACCEPTED', clock_timestamp());

    BEGIN
        INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (a, r, o4);
        RAISE EXCEPTION 'FAIL: duplicate active assignment accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    BEGIN
        INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (b, r, o2);
        RAISE EXCEPTION 'FAIL: rider capacity overflow accepted';
    EXCEPTION WHEN SQLSTATE 'P7001' THEN NULL;
    END;

    -- 9. Capacity release, repeated closure protection, mutation restrictions & slot reuse
    UPDATE delivery_assignments
    SET ended_at = clock_timestamp(), end_reason = 'DELIVERED'
    WHERE order_id = a AND ended_at IS NULL;

    IF (SELECT active_orders FROM riders WHERE id = r) <> 0 THEN
        RAISE EXCEPTION 'FAIL: rider capacity not released on assignment close';
    END IF;

    -- Idempotent conditional re-close updates 0 rows (no double decrement)
    UPDATE delivery_assignments
    SET ended_at = clock_timestamp(), end_reason = 'DELIVERED'
    WHERE order_id = a AND ended_at IS NULL;

    IF (SELECT active_orders FROM riders WHERE id = r) <> 0 THEN
        RAISE EXCEPTION 'FAIL: repeated conditional closure changed active_orders';
    END IF;

    -- Direct update of already-closed assignment rejected
    BEGIN
        UPDATE delivery_assignments SET end_reason = 'CANCELLED' WHERE order_id = a;
        RAISE EXCEPTION 'FAIL: modifying closed assignment accepted';
    EXCEPTION WHEN SQLSTATE 'P7004' THEN NULL;
    END;

    -- Reopening closed assignment rejected
    BEGIN
        UPDATE delivery_assignments SET ended_at = NULL, end_reason = NULL WHERE order_id = a;
        RAISE EXCEPTION 'FAIL: reopening closed assignment accepted';
    EXCEPTION WHEN SQLSTATE 'P7004' THEN NULL;
    END;

    -- Deleting historical assignment rejected
    BEGIN
        DELETE FROM delivery_assignments WHERE order_id = a;
        RAISE EXCEPTION 'FAIL: deleting assignment history accepted';
    EXCEPTION WHEN SQLSTATE 'P7003' THEN NULL;
    END;

    -- Reuse released slot on order b; verify immutable columns on active assignment
    INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (b, r, o2);
    IF (SELECT active_orders FROM riders WHERE id = r) <> 1 THEN
        RAISE EXCEPTION 'FAIL: released slot not reused for order b';
    END IF;

    -- Mutating immutable assigned_at hits trigger guard P7004 directly
    BEGIN
        UPDATE delivery_assignments
        SET ended_at = clock_timestamp(), end_reason = 'CANCELLED', assigned_at = assigned_at - interval '1 second'
        WHERE order_id = b AND ended_at IS NULL;
        RAISE EXCEPTION 'FAIL: mutating assigned_at during close accepted';
    EXCEPTION WHEN SQLSTATE 'P7004' THEN NULL;
    END;

    -- Mutating order_id hits composite FK violation
    BEGIN
        UPDATE delivery_assignments
        SET ended_at = clock_timestamp(), end_reason = 'CANCELLED', order_id = a
        WHERE order_id = b AND ended_at IS NULL;
        RAISE EXCEPTION 'FAIL: mutating order_id during close accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;

    -- 10. Capacity consistency audit query must return 0 violations
    SELECT count(*) INTO bad_cnt
    FROM (
        SELECT r2.id
        FROM riders r2
        LEFT JOIN delivery_assignments da
          ON da.rider_id = r2.id AND da.ended_at IS NULL
        GROUP BY r2.id, r2.capacity, r2.active_orders
        HAVING count(da.id) <> r2.active_orders OR count(da.id) > r2.capacity
    ) v;

    IF bad_cnt <> 0 THEN
        RAISE EXCEPTION 'FAIL: rider capacity consistency violations detected: %', bad_cnt;
    END IF;

    RAISE NOTICE 'PASS: All Phase 07 smoke assertions succeeded (roles, email, idem, amount, currency, replay, live job, pending offer, expiry boundary, composite FK, rollback, capacity, closure, mutations, reuse, history, consistency).';
END;
$$;

ROLLBACK;
