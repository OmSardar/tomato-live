package tech.omslabs.tomatolive.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.order.OrderService.CreationResult;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@SpringBootTest
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
class OrderJdbcIT {

    @Autowired
    private OrderService orderService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private record ActorFixtures(Identity customer1, Identity customer2, Identity restaurant, Identity rider1, Identity rider2) {
    }

    private ActorFixtures insertActors() {
        UUID c1User = UUID.randomUUID();
        UUID c1Actor = UUID.randomUUID();
        UUID c2User = UUID.randomUUID();
        UUID c2Actor = UUID.randomUUID();
        UUID restUser = UUID.randomUUID();
        UUID restActor = UUID.randomUUID();
        UUID r1User = UUID.randomUUID();
        UUID r1Actor = UUID.randomUUID();
        UUID r2User = UUID.randomUUID();
        UUID r2Actor = UUID.randomUUID();

        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c1', 'CUSTOMER')", c1User);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", c1Actor, c1User);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c2', 'CUSTOMER')", c2User);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", c2Actor, c2User);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'rest', 'RESTAURANT')", restUser);
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'Rest', 22.5726, 88.3639)",
                restActor, restUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'r1', 'RIDER')", r1User);
        jdbcTemplate.update("INSERT INTO riders (id, user_id, capacity) VALUES (?, ?, 2)", r1Actor, r1User);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'r2', 'RIDER')", r2User);
        jdbcTemplate.update("INSERT INTO riders (id, user_id, capacity) VALUES (?, ?, 2)", r2Actor, r2User);

        return new ActorFixtures(
                new Identity(c1User, c1Actor, Role.CUSTOMER),
                new Identity(c2User, c2Actor, Role.CUSTOMER),
                new Identity(restUser, restActor, Role.RESTAURANT),
                new Identity(r1User, r1Actor, Role.RIDER),
                new Identity(r2User, r2Actor, Role.RIDER));
    }

    private static CreateOrderRequest sampleRequest(UUID restaurantId, int biryaniQty) {
        return new CreateOrderRequest(
                restaurantId,
                List.of(
                        new OrderItemRequest("Chicken Biryani", biryaniQty, 25000L),
                        new OrderItemRequest("Cold Drink", 1, 5000L)),
                new DeliveryLocation(22.5726, 88.3639));
    }

    private void markPaymentSucceededInTestFixture(UUID orderId) {
        jdbcTemplate.update(
                "UPDATE payments SET status = 'SUCCEEDED', paid_at = clock_timestamp(), updated_at = clock_timestamp() WHERE order_id = ?",
                orderId);
    }

    private void assignRiderInTestFixture(UUID orderId, UUID riderId) {
        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO delivery_offers (id, order_id, rider_id, status, distance_meters, attempt_number, accepted_at)
                VALUES (?, ?, ?, 'ACCEPTED', 500, 1, statement_timestamp())
                """,
                offerId, orderId, riderId);
        jdbcTemplate.update(
                "INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (?, ?, ?)",
                orderId, riderId, offerId);
    }

    @Test
    void concurrentIdenticalCreationsProduceSingleOrder12And100() throws Exception {
        ActorFixtures a = insertActors();
        runConcurrentIdenticalCreation(a.customer1(), a.restaurant().actorId(), "idem-12-" + UUID.randomUUID(), 12);
        runConcurrentIdenticalCreation(a.customer1(), a.restaurant().actorId(), "idem-100-" + UUID.randomUUID(), 100);
        assertNoCapacityOrIdempotencyViolations();
    }

    private void runConcurrentIdenticalCreation(Identity customer, UUID restaurantId, String key, int requests) throws Exception {
        CreateOrderRequest req = sampleRequest(restaurantId, 2);
        CountDownLatch ready = new CountDownLatch(requests);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<CreationResult>> futures = new ArrayList<>();
        // Pool must accommodate all participants simultaneously so ready.await() cannot deadlock.
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < requests; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return orderService.createOrder(customer, key, req);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            Set<UUID> ids = futures.stream().map(f -> {
                try {
                    CreationResult r = f.get(30, TimeUnit.SECONDS);
                    assertEquals(201, r.httpStatus());
                    assertEquals(OrderStatus.PLACED, r.response().status());
                    return r.response().id();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }).collect(Collectors.toSet());
            assertEquals(1, ids.size());
        }

        UUID orderId = jdbcTemplate.queryForObject(
                "SELECT order_id FROM idempotency_records WHERE customer_id = ? AND idempotency_key = ?",
                UUID.class, customer.actorId(), key);
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders WHERE id = ?", Integer.class, orderId));
        assertEquals(2, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM order_items WHERE order_id = ?", Integer.class, orderId));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, orderId));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency_records WHERE order_id = ?", Integer.class, orderId));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM order_status_history WHERE order_id = ?", Integer.class, orderId));
    }

    @Test
    void concurrentConflictingPayloadsAndCrossCustomerKeyScoping() throws Exception {
        ActorFixtures a = insertActors();
        String key = "idem-conflict-" + UUID.randomUUID();

        // Cross-customer same key -> two independent orders
        CreationResult c1Order = orderService.createOrder(a.customer1(), key, sampleRequest(a.restaurant().actorId(), 2));
        CreationResult c2Order = orderService.createOrder(a.customer2(), key, sampleRequest(a.restaurant().actorId(), 2));
        assertNotEquals(c1Order.response().id(), c2Order.response().id());

        // Same key, concurrent conflicting payloads
        String raceKey = "idem-race-" + UUID.randomUUID();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<Object>> futures = List.of(2, 3).stream().map(qty -> pool.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                try {
                    orderService.createOrder(a.customer1(), raceKey, sampleRequest(a.restaurant().actorId(), qty));
                    successes.incrementAndGet();
                } catch (OrderException ex) {
                    assertEquals(HttpStatus.CONFLICT, ex.getStatus());
                    assertEquals("IDEMPOTENCY_CONFLICT", ex.getCode());
                    conflicts.incrementAndGet();
                }
                return null;
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Object> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }
        assertEquals(1, successes.get());
        assertEquals(1, conflicts.get());
    }

    @Test
    void rolledBackCreationReleasesKeyAndPaymentFailureLeavesNoOrphans() {
        ActorFixtures a = insertActors();
        String key = "idem-rollback-" + UUID.randomUUID();

        // 1. Failing creation (missing restaurant) rolls back idempotency claim
        UUID missingRestaurant = UUID.randomUUID();
        OrderException notFound = assertThrows(OrderException.class, () ->
                orderService.createOrder(a.customer1(), key, sampleRequest(missingRestaurant, 1)));
        assertEquals("RESTAURANT_NOT_FOUND", notFound.getCode());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_records WHERE customer_id = ? AND idempotency_key = ?",
                Integer.class, a.customer1().actorId(), key));

        // Subsequent valid request reuses the key cleanly
        CreationResult created = orderService.createOrder(a.customer1(), key, sampleRequest(a.restaurant().actorId(), 2));
        assertEquals(201, created.httpStatus());

        // 2. Payment insert fault injection rolls back entire creation
        String failKey = "idem-payfail-" + UUID.randomUUID();
        String fnName = "fail_payment_it_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.execute(
                "CREATE FUNCTION " + fnName + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'INJECTED_PAYMENT_FAILURE'; END $$");
        jdbcTemplate.execute(
                "CREATE TRIGGER " + fnName + "_trg BEFORE INSERT ON payments FOR EACH ROW EXECUTE FUNCTION " + fnName + "()");
        try {
            assertThrows(DataAccessException.class, () ->
                    orderService.createOrder(a.customer1(), failKey, sampleRequest(a.restaurant().actorId(), 1)));
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + fnName + "_trg ON payments");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
        }
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_records WHERE customer_id = ? AND idempotency_key = ?",
                Integer.class, a.customer1().actorId(), failKey));

        // 3. Explicit winning TX rollback releases key
        String txKey = "idem-txrb-" + UUID.randomUUID();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            orderService.createOrder(a.customer1(), txKey, sampleRequest(a.restaurant().actorId(), 1));
            status.setRollbackOnly();
        });
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_records WHERE customer_id = ? AND idempotency_key = ?",
                Integer.class, a.customer1().actorId(), txKey));
        CreationResult afterRollback = orderService.createOrder(a.customer1(), txKey, sampleRequest(a.restaurant().actorId(), 1));
        assertEquals(201, afterRollback.httpStatus());
    }

    @Test
    void concurrentReadyTransitionsAndDispatchFailureRollback() throws Exception {
        ActorFixtures a = insertActors();
        UUID orderId = orderService.createOrder(
                a.customer1(), "ready-" + UUID.randomUUID(), sampleRequest(a.restaurant().actorId(), 2)).response().id();

        // Unpaid acceptance fails
        OrderException unpaid = assertThrows(OrderException.class, () ->
                orderService.updateStatus(a.restaurant(), orderId, OrderStatus.ACCEPTED));
        assertEquals("PAYMENT_REQUIRED_FOR_ACCEPTANCE", unpaid.getCode());

        markPaymentSucceededInTestFixture(orderId);
        orderService.updateStatus(a.restaurant(), orderId, OrderStatus.ACCEPTED);

        // Two simultaneous READY requests -> one succeeds, one 409 INVALID_ORDER_TRANSITION, one dispatch job
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger okCount = new AtomicInteger();
        AtomicInteger conflictCount = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<Object>> futures = List.of(1, 2).stream().map(i -> pool.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                try {
                    orderService.updateStatus(a.restaurant(), orderId, OrderStatus.READY);
                    okCount.incrementAndGet();
                } catch (OrderException ex) {
                    assertEquals("INVALID_ORDER_TRANSITION", ex.getCode());
                    conflictCount.incrementAndGet();
                }
                return null;
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Object> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }
        assertEquals(1, okCount.get());
        assertEquals(1, conflictCount.get());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_jobs WHERE order_id = ? AND status = 'PENDING' AND attempt_count = 0",
                Integer.class, orderId));

        // Dispatch job insert failure rolls back READY transition
        UUID order2 = orderService.createOrder(
                a.customer1(), "ready-fail-" + UUID.randomUUID(), sampleRequest(a.restaurant().actorId(), 1)).response().id();
        markPaymentSucceededInTestFixture(order2);
        orderService.updateStatus(a.restaurant(), order2, OrderStatus.ACCEPTED);

        String fnName = "fail_job_it_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.execute(
                "CREATE FUNCTION " + fnName + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'INJECTED_DISPATCH_FAILURE'; END $$");
        jdbcTemplate.execute(
                "CREATE TRIGGER " + fnName + "_trg BEFORE INSERT ON dispatch_jobs FOR EACH ROW EXECUTE FUNCTION " + fnName + "()");
        try {
            assertThrows(DataAccessException.class, () ->
                    orderService.updateStatus(a.restaurant(), order2, OrderStatus.READY));
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + fnName + "_trg ON dispatch_jobs");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
        }
        assertEquals("ACCEPTED", jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, order2));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM dispatch_jobs WHERE order_id = ?", Integer.class, order2));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_status_history WHERE order_id = ? AND new_status = 'READY'",
                Integer.class, order2));
    }

    @Test
    void acceptVsCancelDuplicateCancelAndReplayAfterCancel() throws Exception {
        ActorFixtures a = insertActors();
        String key = "replay-cancel-" + UUID.randomUUID();
        CreationResult created = orderService.createOrder(a.customer1(), key, sampleRequest(a.restaurant().actorId(), 2));
        UUID orderId = created.response().id();

        markPaymentSucceededInTestFixture(orderId);

        // Concurrent accept vs cancel -> consistent legal final state
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<String> outcomes = Collections.synchronizedList(new ArrayList<>());
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> acceptF = pool.submit(() -> {
                ready.countDown();
                try {
                    start.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                try {
                    orderService.updateStatus(a.restaurant(), orderId, OrderStatus.ACCEPTED);
                    outcomes.add("ACCEPTED");
                } catch (OrderException ex) {
                    outcomes.add("ACCEPT_CONFLICT");
                }
            });
            Future<?> cancelF = pool.submit(() -> {
                ready.countDown();
                try {
                    start.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                try {
                    orderService.updateStatus(a.customer1(), orderId, OrderStatus.CANCELLED);
                    outcomes.add("CANCELLED");
                } catch (OrderException ex) {
                    outcomes.add("CANCEL_DENIED");
                }
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            acceptF.get(30, TimeUnit.SECONDS);
            cancelF.get(30, TimeUnit.SECONDS);
        }
        String finalStatus = jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
        assertTrue("ACCEPTED".equals(finalStatus) || "CANCELLED".equals(finalStatus));
        assertTrue(outcomes.contains("ACCEPTED") || outcomes.contains("CANCELLED"));
        if ("ACCEPTED".equals(finalStatus)) {
            orderService.updateStatus(a.restaurant(), orderId, OrderStatus.CANCELLED);
        }

        // Duplicate cancellation rejected with no duplicate history row
        int historyBefore = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_status_history WHERE order_id = ?", Integer.class, orderId);
        assertThrows(OrderException.class, () ->
                orderService.updateStatus(a.restaurant(), orderId, OrderStatus.CANCELLED));
        assertEquals(historyBefore, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_status_history WHERE order_id = ?", Integer.class, orderId));

        // Replay POST returns original PLACED response; GET returns current CANCELLED state
        CreationResult replay = orderService.createOrder(a.customer1(), key, sampleRequest(a.restaurant().actorId(), 2));
        assertEquals(201, replay.httpStatus());
        assertEquals(orderId, replay.response().id());
        assertEquals(OrderStatus.PLACED, replay.response().status());
        assertEquals("PENDING", replay.response().paymentStatus());
        assertNull(replay.response().riderId());

        OrderResponse current = orderService.getOrder(a.customer1(), orderId);
        assertEquals(OrderStatus.CANCELLED, current.status());
    }

    @Test
    void cancellationClearsProcessingDispatchClaimAndReleasesCapacityOnce() {
        ActorFixtures a = insertActors();
        UUID orderId = orderService.createOrder(
                a.customer1(), "cancel-cleanup-" + UUID.randomUUID(), sampleRequest(a.restaurant().actorId(), 2)).response().id();
        markPaymentSucceededInTestFixture(orderId);
        orderService.updateStatus(a.restaurant(), orderId, OrderStatus.ACCEPTED);
        orderService.updateStatus(a.restaurant(), orderId, OrderStatus.READY);

        // Simulate leased PROCESSING job and active assignment
        jdbcTemplate.update(
                """
                UPDATE dispatch_jobs
                SET status = 'PROCESSING',
                    attempt_count = 1,
                    claimed_at = clock_timestamp(),
                    claim_expires_at = clock_timestamp() + interval '15 seconds',
                    claim_token = ?
                WHERE order_id = ?
                """,
                UUID.randomUUID(), orderId);
        assignRiderInTestFixture(orderId, a.rider1().actorId());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT active_orders FROM riders WHERE id = ?", Integer.class, a.rider1().actorId()));

        orderService.updateStatus(a.restaurant(), orderId, OrderStatus.CANCELLED);

        Map<String, Object> job = jdbcTemplate.queryForMap(
                "SELECT status, claim_token, claimed_at, claim_expires_at FROM dispatch_jobs WHERE order_id = ?", orderId);
        assertEquals("CANCELLED", job.get("status"));
        assertNull(job.get("claim_token"));
        assertNull(job.get("claimed_at"));
        assertNull(job.get("claim_expires_at"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT active_orders FROM riders WHERE id = ?", Integer.class, a.rider1().actorId()));
        assertNoCapacityOrIdempotencyViolations();
    }

    @Test
    void wrongRiderRejectedAndDuplicateDeliveryReleasesCapacityOnce() {
        ActorFixtures a = insertActors();
        UUID orderId = orderService.createOrder(
                a.customer1(), "deliver-" + UUID.randomUUID(), sampleRequest(a.restaurant().actorId(), 2)).response().id();
        markPaymentSucceededInTestFixture(orderId);
        orderService.updateStatus(a.restaurant(), orderId, OrderStatus.ACCEPTED);
        orderService.updateStatus(a.restaurant(), orderId, OrderStatus.READY);
        assignRiderInTestFixture(orderId, a.rider1().actorId());

        OrderException wrongRider = assertThrows(OrderException.class, () ->
                orderService.updateStatus(a.rider2(), orderId, OrderStatus.PICKED_UP));
        assertEquals("ACCESS_DENIED", wrongRider.getCode());

        assertEquals(OrderStatus.PICKED_UP, orderService.updateStatus(a.rider1(), orderId, OrderStatus.PICKED_UP).status());
        assertEquals(OrderStatus.DELIVERED, orderService.updateStatus(a.rider1(), orderId, OrderStatus.DELIVERED).status());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT active_orders FROM riders WHERE id = ?", Integer.class, a.rider1().actorId()));

        // Duplicate delivery completion -> idempotent 200 no-op, active_orders stays 0
        assertEquals(OrderStatus.DELIVERED, orderService.updateStatus(a.rider1(), orderId, OrderStatus.DELIVERED).status());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT active_orders FROM riders WHERE id = ?", Integer.class, a.rider1().actorId()));
        assertNoCapacityOrIdempotencyViolations();
    }

    private void assertNoCapacityOrIdempotencyViolations() {
        Integer duplicateKeys = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM (
                    SELECT customer_id, idempotency_key
                    FROM idempotency_records
                    GROUP BY customer_id, idempotency_key
                    HAVING COUNT(*) > 1
                ) d
                """,
                Integer.class);
        assertEquals(0, duplicateKeys);

        Integer capacityMismatch = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM (
                    SELECT r.id
                    FROM riders r
                    LEFT JOIN delivery_assignments a ON a.rider_id = r.id AND a.ended_at IS NULL
                    GROUP BY r.id, r.capacity, r.active_orders
                    HAVING count(a.id) <> r.active_orders OR count(a.id) > r.capacity OR r.active_orders < 0
                ) m
                """,
                Integer.class);
        assertEquals(0, capacityMismatch);
    }
}
