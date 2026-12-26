package tech.omslabs.tomatolive.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.payment.PaymentEvent;
import tech.omslabs.tomatolive.payment.PaymentException;
import tech.omslabs.tomatolive.payment.PaymentService;
import tech.omslabs.tomatolive.payment.PaymentService.WebhookResponse;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@SpringBootTest
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
class PaymentJdbcIT {

    @Autowired
    private OrderService orderService;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private record Actors(Identity customer, Identity restaurant) {
    }

    private Actors insertActors() {
        UUID cUser = UUID.randomUUID();
        UUID cActor = UUID.randomUUID();
        UUID rUser = UUID.randomUUID();
        UUID rActor = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c', 'CUSTOMER')", cUser);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", cActor, cUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'r', 'RESTAURANT')", rUser);
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'R', 22.5726, 88.3639)",
                rActor, rUser);
        return new Actors(
                new Identity(cUser, cActor, Role.CUSTOMER),
                new Identity(rUser, rActor, Role.RESTAURANT));
    }

    private UUID createOrder(Actors a) {
        CreateOrderRequest req = new CreateOrderRequest(
                a.restaurant().actorId(),
                List.of(
                        new OrderItemRequest("Chicken Biryani", 2, 25000L),
                        new OrderItemRequest("Cold Drink", 1, 5000L)),
                new DeliveryLocation(22.5726, 88.3639));
        return orderService.createOrder(a.customer(), "pay-it-" + UUID.randomUUID(), req).response().id();
    }

    private static PaymentEvent buildEvent(String eventId, UUID orderId, long amount) {
        String raw = "{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + orderId + "\",\"amount\":" + amount + "}}";
        return PaymentEvent.parse(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void processesValidPaymentSeparatelyFromOrderStatusAndEnqueuesOnlyOnReady() {
        Actors a = insertActors();
        UUID orderId = createOrder(a);

        // Unpaid order acceptance rejected
        OrderException unpaid = assertThrows(OrderException.class,
                () -> orderService.updateStatus(a.restaurant(), orderId, OrderStatus.ACCEPTED));
        assertEquals("PAYMENT_REQUIRED_FOR_ACCEPTANCE", unpaid.getCode());

        // Payment succeeds -> order stays PLACED, 0 dispatch jobs
        String evtId = "evt_valid_" + UUID.randomUUID();
        WebhookResponse res = paymentService.processVerifiedEvent(buildEvent(evtId, orderId, 55000L));
        assertEquals(orderId, res.orderId());
        assertEquals("SUCCEEDED", res.paymentStatus());
        assertEquals(OrderStatus.PLACED, orderService.getOrder(a.customer(), orderId).status());
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM dispatch_jobs WHERE order_id = ?", Integer.class, orderId));

        // Restaurant accepts -> 0 dispatch jobs
        orderService.updateStatus(a.restaurant(), orderId, OrderStatus.ACCEPTED);
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM dispatch_jobs WHERE order_id = ?", Integer.class, orderId));

        // Replay after ACCEPTED -> 200 idempotent ack, 1 event row, unchanged paid_at
        Timestamp paidBefore = jdbcTemplate.queryForObject("SELECT paid_at FROM payments WHERE order_id = ?", Timestamp.class, orderId);
        WebhookResponse replay = paymentService.processVerifiedEvent(buildEvent(evtId, orderId, 55000L));
        assertEquals("SUCCEEDED", replay.paymentStatus());
        assertEquals(paidBefore, jdbcTemplate.queryForObject("SELECT paid_at FROM payments WHERE order_id = ?", Timestamp.class, orderId));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_events WHERE order_id = ?", Integer.class, orderId));

        // Restaurant marks READY -> exactly 1 PENDING dispatch job
        orderService.updateStatus(a.restaurant(), orderId, OrderStatus.READY);
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_jobs WHERE order_id = ? AND status = 'PENDING' AND attempt_count = 0",
                Integer.class, orderId));
        assertNoPaymentInvariantsViolated();
    }

    @Test
    void rollsBackEventOnAmountMismatchAndAllowsCorrectedRetry() {
        Actors a = insertActors();
        UUID orderId = createOrder(a);
        String evtId = "evt_mismatch_" + UUID.randomUUID();

        PaymentException ex = assertThrows(PaymentException.class,
                () -> paymentService.processVerifiedEvent(buildEvent(evtId, orderId, 10000L)));
        assertEquals("PAYMENT_AMOUNT_MISMATCH", ex.getCode());
        assertEquals("PENDING", jdbcTemplate.queryForObject("SELECT status FROM payments WHERE order_id = ?", String.class, orderId));
        assertNull(jdbcTemplate.queryForObject("SELECT paid_at FROM payments WHERE order_id = ?", Timestamp.class, orderId));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, evtId));

        WebhookResponse corrected = paymentService.processVerifiedEvent(buildEvent(evtId, orderId, 55000L));
        assertEquals("SUCCEEDED", corrected.paymentStatus());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, evtId));
    }

    @Test
    void handles8And12And100ConcurrentIdenticalEventsAndConflictingReplay() throws Exception {
        Actors a = insertActors();
        // 8 simultaneous identical signed webhooks -> 1 transition, 1 event row (all 200 idempotent ack per Phase 08/13 contract)
        runConcurrentIdentical(a, 8);
        runConcurrentIdentical(a, 12);
        runConcurrentIdentical(a, 100);

        // 8 simultaneous conflicting-payload replays sharing event_id -> 1 succeeds, 7 return 409 DUPLICATE_PAYMENT_EVENT
        String sharedEvent = "evt_conflict8_" + UUID.randomUUID();
        List<UUID> orders = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            orders.add(createOrder(a));
        }
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<java.util.concurrent.Callable<Object>> tasks = new ArrayList<>();
        for (UUID oid : orders) {
            tasks.add(() -> {
                try {
                    paymentService.processVerifiedEvent(buildEvent(sharedEvent, oid, 55000L));
                    succeeded.incrementAndGet();
                } catch (PaymentException ex) {
                    assertEquals("DUPLICATE_PAYMENT_EVENT", ex.getCode());
                    assertEquals(409, ex.getStatus().value());
                    conflicts.incrementAndGet();
                }
                return null;
            });
        }
        tech.omslabs.tomatolive.testutil.ConcurrencyTestUtils.runConcurrently(tasks, 30);
        assertEquals(1, succeeded.get());
        assertEquals(7, conflicts.get());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, sharedEvent));

        // Distinct event IDs for the same order -> 1 transition, paid_at unchanged
        UUID orderId = createOrder(a);
        WebhookResponse first = paymentService.processVerifiedEvent(buildEvent("evt_d1_" + UUID.randomUUID(), orderId, 55000L));
        assertEquals("SUCCEEDED", first.paymentStatus());
        Timestamp paidAt = jdbcTemplate.queryForObject("SELECT paid_at FROM payments WHERE order_id = ?", Timestamp.class, orderId);
        assertNotNull(paidAt);

        WebhookResponse second = paymentService.processVerifiedEvent(buildEvent("evt_d2_" + UUID.randomUUID(), orderId, 55000L));
        assertEquals("SUCCEEDED", second.paymentStatus());
        assertEquals(paidAt, jdbcTemplate.queryForObject("SELECT paid_at FROM payments WHERE order_id = ?", Timestamp.class, orderId));
        assertNoPaymentInvariantsViolated();
    }

    private void runConcurrentIdentical(Actors a, int requests) throws Exception {
        UUID orderId = createOrder(a);
        String evtId = "evt_conc_" + requests + "_" + UUID.randomUUID();
        PaymentEvent event = buildEvent(evtId, orderId, 55000L);
        CountDownLatch ready = new CountDownLatch(requests);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger okCount = new AtomicInteger();

        // Pool must accommodate all participants simultaneously so ready.await() cannot deadlock.
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    WebhookResponse r = paymentService.processVerifiedEvent(event);
                    assertEquals("SUCCEEDED", r.paymentStatus());
                    okCount.incrementAndGet();
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Object> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }
        assertEquals(requests, okCount.get());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, evtId));
        assertEquals("SUCCEEDED", jdbcTemplate.queryForObject("SELECT status FROM payments WHERE order_id = ?", String.class, orderId));
    }

    @Test
    void rejectsSameEventIdAcrossDifferentOrdersAndFaultInjectionRollsBack() {
        Actors a = insertActors();
        UUID o1 = createOrder(a);
        UUID o2 = createOrder(a);
        String sharedEvent = "evt_shared_" + UUID.randomUUID();

        assertEquals("SUCCEEDED", paymentService.processVerifiedEvent(buildEvent(sharedEvent, o1, 55000L)).paymentStatus());
        PaymentException dup = assertThrows(PaymentException.class,
                () -> paymentService.processVerifiedEvent(buildEvent(sharedEvent, o2, 55000L)));
        assertEquals("DUPLICATE_PAYMENT_EVENT", dup.getCode());
        assertEquals("PENDING", jdbcTemplate.queryForObject("SELECT status FROM payments WHERE order_id = ?", String.class, o2));

        // Fault injection after event insert rolls back both event and payment update
        UUID o3 = createOrder(a);
        String failEvent = "evt_fail_" + UUID.randomUUID();
        String fnName = "fail_pay_upd_it_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.execute(
                "CREATE FUNCTION " + fnName + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'INJECTED_PAYMENT_UPDATE_FAILURE'; END $$");
        jdbcTemplate.execute(
                "CREATE TRIGGER " + fnName + "_trg BEFORE UPDATE ON payments FOR EACH ROW EXECUTE FUNCTION " + fnName + "()");
        try {
            assertThrows(DataAccessException.class,
                    () -> paymentService.processVerifiedEvent(buildEvent(failEvent, o3, 55000L)));
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + fnName + "_trg ON payments");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
        }
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, failEvent));
        assertEquals("PENDING", jdbcTemplate.queryForObject("SELECT status FROM payments WHERE order_id = ?", String.class, o3));
    }

    @Test
    void rejectsCancelledOrderAndHandlesPaymentVsCancelAndAcceptRaces() throws Exception {
        Actors a = insertActors();

        // Already cancelled order rejects payment with zero committed event
        UUID cancelledOrder = createOrder(a);
        orderService.updateStatus(a.customer(), cancelledOrder, OrderStatus.CANCELLED);
        String evtCancelled = "evt_cancel_" + UUID.randomUUID();
        PaymentException closed = assertThrows(PaymentException.class,
                () -> paymentService.processVerifiedEvent(buildEvent(evtCancelled, cancelledOrder, 55000L)));
        assertEquals("INVALID_ORDER_TRANSITION", closed.getCode());
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, evtCancelled));

        // Concurrent payment vs cancellation -> consistent legal state
        UUID raceCancel = createOrder(a);
        CountDownLatch ready1 = new CountDownLatch(2);
        CountDownLatch start1 = new CountDownLatch(1);
        List<String> out1 = Collections.synchronizedList(new ArrayList<>());
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> payF = pool.submit(() -> {
                ready1.countDown();
                try {
                    start1.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                try {
                    paymentService.processVerifiedEvent(buildEvent("evt_rc_" + UUID.randomUUID(), raceCancel, 55000L));
                    out1.add("PAID");
                } catch (PaymentException ex) {
                    out1.add("PAY_REJECTED");
                }
            });
            Future<?> cancelF = pool.submit(() -> {
                ready1.countDown();
                try {
                    start1.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                orderService.updateStatus(a.customer(), raceCancel, OrderStatus.CANCELLED);
                out1.add("CANCELLED");
            });
            assertTrue(ready1.await(10, TimeUnit.SECONDS));
            start1.countDown();
            payF.get(30, TimeUnit.SECONDS);
            cancelF.get(30, TimeUnit.SECONDS);
        }
        assertEquals("CANCELLED", jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, raceCancel));
        assertTrue(out1.contains("CANCELLED"));

        // Concurrent payment vs restaurant acceptance -> never an unpaid ACCEPTED order
        UUID raceAccept = createOrder(a);
        CountDownLatch ready2 = new CountDownLatch(2);
        CountDownLatch start2 = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> payF = pool.submit(() -> {
                ready2.countDown();
                try {
                    start2.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                paymentService.processVerifiedEvent(buildEvent("evt_ra_" + UUID.randomUUID(), raceAccept, 55000L));
            });
            Future<?> acceptF = pool.submit(() -> {
                ready2.countDown();
                try {
                    start2.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                try {
                    orderService.updateStatus(a.restaurant(), raceAccept, OrderStatus.ACCEPTED);
                } catch (OrderException ignored) {
                    // Legal when accept acquired lock before payment succeeded
                }
            });
            assertTrue(ready2.await(10, TimeUnit.SECONDS));
            start2.countDown();
            payF.get(30, TimeUnit.SECONDS);
            acceptF.get(30, TimeUnit.SECONDS);
        }
        assertNoPaymentInvariantsViolated();
    }

    private void assertNoPaymentInvariantsViolated() {
        Integer duplicateEvents = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM (
                    SELECT event_id FROM payment_events GROUP BY event_id HAVING COUNT(*) > 1
                ) d
                """,
                Integer.class);
        assertEquals(0, duplicateEvents);

        Integer unpaidAccepted = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM orders o
                LEFT JOIN payments p ON o.id = p.order_id
                WHERE o.status IN ('ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED')
                  AND p.status IS DISTINCT FROM 'SUCCEEDED'
                """,
                Integer.class);
        assertEquals(0, unpaidAccepted);
    }
}
