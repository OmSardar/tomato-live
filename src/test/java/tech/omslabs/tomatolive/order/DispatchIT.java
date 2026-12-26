package tech.omslabs.tomatolive.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.dispatch.DispatchException;
import tech.omslabs.tomatolive.dispatch.DispatchQueue;
import tech.omslabs.tomatolive.dispatch.DispatchQueue.ClaimedJob;
import tech.omslabs.tomatolive.dispatch.DispatchWorker;
import tech.omslabs.tomatolive.dispatch.OfferService;
import tech.omslabs.tomatolive.dispatch.OfferService.AcceptOfferResponse;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.rider.location.LocationRequest;
import tech.omslabs.tomatolive.rider.location.RiderCandidateService;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@SpringBootTest
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
@TestPropertySource(properties = {
        "tomato.scheduling.enabled=false",
        "tomato.dispatch.reoffer-cooldown=0s"
})
class DispatchIT {

    private static final double BASE_LAT = 22.5726;
    private static final double BASE_LNG = 88.3639;

    @Autowired
    private OrderService orderService;

    @Autowired
    private DispatchQueue dispatchQueue;

    @Autowired
    private DispatchWorker dispatchWorker;

    @Autowired
    private OfferService offerService;

    @Autowired
    private RiderLocationStore locationStore;

    @Autowired
    private RiderCandidateService candidateService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void isolateDispatchState() {
        // Clear Redis and close leftover live dispatch jobs/offers from earlier test methods so
        // FIFO queue claims always target the current test's orders without weakening queue invariants.
        redisTemplate.delete(List.of(RiderLocationStore.RIDERS_GEO_KEY, RiderLocationStore.RIDERS_LAST_SEEN_KEY));
        jdbcTemplate.update(
                """
                UPDATE dispatch_jobs
                SET status = 'CANCELLED',
                    claimed_at = NULL,
                    claim_expires_at = NULL,
                    claim_token = NULL,
                    updated_at = clock_timestamp()
                WHERE status IN ('PENDING', 'PROCESSING')
                """);
        jdbcTemplate.update("UPDATE delivery_offers SET status = 'CANCELLED' WHERE status = 'PENDING'");
        jdbcTemplate.update("UPDATE riders SET enabled = FALSE");
    }

    private record ActorBundle(Identity customer, Identity restaurant) {
    }

    private ActorBundle insertCustomerAndRestaurant() {
        UUID cUser = UUID.randomUUID();
        UUID cActor = UUID.randomUUID();
        UUID rUser = UUID.randomUUID();
        UUID rActor = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c', 'CUSTOMER')", cUser);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", cActor, cUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'rest', 'RESTAURANT')", rUser);
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'R', ?, ?)",
                rActor, rUser, BASE_LAT, BASE_LNG);
        return new ActorBundle(
                new Identity(cUser, cActor, Role.CUSTOMER),
                new Identity(rUser, rActor, Role.RESTAURANT));
    }

    private Identity insertRider(int capacity, boolean riderEnabled, boolean userEnabled, double latOffset) {
        UUID uId = UUID.randomUUID();
        UUID rId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'rider', 'RIDER', ?)", uId, userEnabled);
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, capacity, enabled) VALUES (?, ?, ?, ?)",
                rId, uId, capacity, riderEnabled);
        locationStore.update(rId, new LocationRequest(BASE_LAT + latOffset, BASE_LNG));
        return new Identity(uId, rId, Role.RIDER);
    }

    private UUID createReadyOrder(ActorBundle actors) {
        CreateOrderRequest req = new CreateOrderRequest(
                actors.restaurant().actorId(),
                List.of(new OrderItemRequest("Biryani", 1, 25000L)),
                new DeliveryLocation(BASE_LAT + 0.01, BASE_LNG + 0.01));
        UUID orderId = orderService.createOrder(actors.customer(), "disp-" + UUID.randomUUID(), req).response().id();
        jdbcTemplate.update(
                "UPDATE payments SET status = 'SUCCEEDED', paid_at = clock_timestamp(), updated_at = clock_timestamp() WHERE order_id = ?",
                orderId);
        orderService.updateStatus(actors.restaurant(), orderId, OrderStatus.ACCEPTED);
        orderService.updateStatus(actors.restaurant(), orderId, OrderStatus.READY);
        return orderId;
    }

    @Test
    void parallelWorkersClaimDisjointJobsAndSoftReservePendingOffers() throws Exception {
        ActorBundle actors = insertCustomerAndRestaurant();
        Identity r1 = insertRider(1, true, true, 0.0005); // cap=1, nearest
        Identity r2 = insertRider(2, true, true, 0.0020); // cap=2, farther
        UUID o1 = createReadyOrder(actors);
        UUID o2 = createReadyOrder(actors);

        // 4 parallel workers claim disjoint jobs via FOR UPDATE SKIP LOCKED
        CyclicBarrier barrier = new CyclicBarrier(4);
        List<ClaimedJob> allClaims = Collections.synchronizedList(new ArrayList<>());
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    allClaims.addAll(dispatchQueue.claimAvailableJobs(1));
                    return null;
                }));
            }
            for (Future<Object> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }
        assertEquals(2, allClaims.size());
        Set<UUID> claimedOrders = allClaims.stream().map(ClaimedJob::orderId).collect(Collectors.toSet());
        assertEquals(Set.of(o1, o2), claimedOrders);

        // Dispatch o1 -> r1 receives offer (soft reservation fills r1's 1 slot)
        ClaimedJob job1 = allClaims.stream().filter(j -> j.orderId().equals(o1)).findFirst().orElseThrow();
        ClaimedJob job2 = allClaims.stream().filter(j -> j.orderId().equals(o2)).findFirst().orElseThrow();
        dispatchWorker.processJob(job1);
        assertEquals(1, offerService.getActiveOffers(r1.actorId()).offers().size());
        assertEquals(0, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, r1.actorId()));

        // Discovery for o2 must skip r1 due to pending offer soft reservation and select r2
        dispatchWorker.processJob(job2);
        assertEquals(1, offerService.getActiveOffers(r2.actorId()).offers().size());
        assertEquals(0, candidateService.nearestEligible(BASE_LAT, BASE_LNG, Set.of(r2.actorId())).stream().count());
        assertDispatchInvariants();
    }

    @Test
    void concurrent12AcceptsOnSameOfferAndMultiOrderCapacityCompetition() throws Exception {
        ActorBundle actors = insertCustomerAndRestaurant();
        Identity rider = insertRider(2, true, true, 0.0010);

        // Part A: 12 concurrent acceptances on the SAME offer -> exactly 1 succeeds, 11 fail 409
        UUID orderId = createReadyOrder(actors);
        ClaimedJob job = dispatchQueue.claimAvailableJobs(1).getFirst();
        dispatchWorker.processJob(job);
        UUID offerId = offerService.getActiveOffers(rider.actorId()).offers().getFirst().offerId();

        CountDownLatch ready = new CountDownLatch(12);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(12)) {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        AcceptOfferResponse res = offerService.acceptOffer(rider.actorId(), offerId);
                        assertEquals(orderId, res.orderId());
                        ok.incrementAndGet();
                    } catch (DispatchException ex) {
                        assertEquals(409, ex.getStatus().value());
                        conflicts.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Object> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }
        assertEquals(1, ok.get());
        assertEquals(11, conflicts.get());
        assertEquals("READY", jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, rider.actorId()));

        // Part B: Rider capacity=2 (1 already active), 4 competing orders -> at most 1 more accepted (total active <= 2)
        List<UUID> offers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            UUID oid = createReadyOrder(actors);
            UUID fid = UUID.randomUUID();
            jdbcTemplate.update(
                    "INSERT INTO delivery_offers (id, order_id, rider_id, status, distance_meters, attempt_number) VALUES (?, ?, ?, 'PENDING', 200, 1)",
                    fid, oid, rider.actorId());
            offers.add(fid);
        }
        CountDownLatch r2 = new CountDownLatch(4);
        CountDownLatch s2 = new CountDownLatch(1);
        AtomicInteger acceptedMore = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<Object>> futures = new ArrayList<>();
            for (UUID fid : offers) {
                futures.add(pool.submit(() -> {
                    r2.countDown();
                    s2.await(10, TimeUnit.SECONDS);
                    try {
                        offerService.acceptOffer(rider.actorId(), fid);
                        acceptedMore.incrementAndGet();
                    } catch (DispatchException ex) {
                        assertEquals(409, ex.getStatus().value());
                    }
                    return null;
                }));
            }
            assertTrue(r2.await(10, TimeUnit.SECONDS));
            s2.countDown();
            for (Future<Object> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }
        assertEquals(1, acceptedMore.get());
        assertEquals(2, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, rider.actorId()));
        assertDispatchInvariants();
    }

    @Test
    void leaseExpirationRecoversJobAndStaleWorkerTokenCannotCommitOffer() {
        ActorBundle actors = insertCustomerAndRestaurant();
        insertRider(2, true, true, 0.0010);
        UUID orderId = createReadyOrder(actors);

        // Worker A claims job, then simulate a valid historical 15s lease that expired 1s ago (preserves V4 check1).
        ClaimedJob workerA = dispatchQueue.claimAvailableJobs(1).getFirst();
        jdbcTemplate.update(
                """
                UPDATE dispatch_jobs
                SET claimed_at = clock_timestamp() - interval '16 seconds',
                    claim_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """,
                workerA.jobId());

        // Worker B reclaims job with a new claim_token
        ClaimedJob workerB = dispatchQueue.claimAvailableJobs(1).getFirst();
        assertEquals(workerA.jobId(), workerB.jobId());
        assertTrue(!workerA.claimToken().equals(workerB.claimToken()));

        // Stale Worker A attempts to write -> rejected and rolls back cleanly (0 offers)
        assertThrows(DispatchException.class, () -> dispatchWorker.processJob(workerA));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM delivery_offers WHERE order_id = ?", Integer.class, orderId));

        // Fresh Worker B succeeds
        dispatchWorker.processJob(workerB);
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_offers WHERE order_id = ? AND status = 'PENDING'",
                Integer.class, orderId));

        // Fault injection during offer insert leaves dispatch_job untouched & rolled back
        UUID order2 = createReadyOrder(actors);
        ClaimedJob job2 = dispatchQueue.claimAvailableJobs(1).getFirst();
        assertEquals(order2, job2.orderId());
        String fnName = "fail_offer_it_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.execute(
                "CREATE FUNCTION " + fnName + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'INJECTED_OFFER_FAILURE'; END $$");
        jdbcTemplate.execute(
                "CREATE TRIGGER " + fnName + "_trg BEFORE INSERT ON delivery_offers FOR EACH ROW EXECUTE FUNCTION " + fnName + "()");
        try {
            assertThrows(DataAccessException.class, () -> dispatchWorker.processJob(job2));
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + fnName + "_trg ON delivery_offers");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
        }
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM delivery_offers WHERE order_id = ?", Integer.class, order2));
        assertEquals("PROCESSING", jdbcTemplate.queryForObject("SELECT status FROM dispatch_jobs WHERE id = ?", String.class, job2.jobId()));
        assertDispatchInvariants();
    }

    @Test
    void rejectsLateAcceptanceAfterDbLockWaitAndPreventsCrossRiderAcceptance() throws Exception {
        ActorBundle actors = insertCustomerAndRestaurant();
        Identity r1 = insertRider(2, true, true, 0.0010);
        Identity r2 = insertRider(2, true, true, 0.0020);
        UUID orderId = createReadyOrder(actors);
        UUID offerId = UUID.randomUUID();
        // Create offer expiring in ~2 seconds from now (still obeys V4 expires_at = created_at + 30s)
        jdbcTemplate.update(
                """
                INSERT INTO delivery_offers (id, order_id, rider_id, status, distance_meters, attempt_number, created_at, expires_at)
                VALUES (?, ?, ?, 'PENDING', 150, 1, statement_timestamp() - interval '28 seconds', statement_timestamp() + interval '2 seconds')
                """,
                offerId, orderId, r1.actorId());

        // Wrong rider cannot accept or view
        assertTrue(offerService.getActiveOffers(r2.actorId()).offers().isEmpty());
        assertThrows(DispatchException.class, () -> offerService.acceptOffer(r2.actorId(), offerId));

        // TX1 locks the order row and holds it across the 2-second deadline while TX2 waits
        CountDownLatch lockHeld = new CountDownLatch(1);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
                jdbcTemplate.queryForObject("SELECT id FROM orders WHERE id = ? FOR UPDATE", UUID.class, orderId);
                lockHeld.countDown();
                try {
                    Thread.sleep(3200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(lockHeld.await(10, TimeUnit.SECONDS));
            Future<DispatchException> lateAttempt = pool.submit(() ->
                    assertThrows(DispatchException.class, () -> offerService.acceptOffer(r1.actorId(), offerId)));
            holder.get(15, TimeUnit.SECONDS);
            DispatchException ex = lateAttempt.get(15, TimeUnit.SECONDS);
            assertEquals("OFFER_EXPIRED", ex.getCode());
        }

        // Expired offer is excluded from GET /offers immediately
        assertTrue(offerService.getActiveOffers(r1.actorId()).offers().isEmpty());
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM delivery_assignments WHERE order_id = ?", Integer.class, orderId));
        assertDispatchInvariants();
    }

    @Test
    void expiresAfterGenuine30SecondsReassignsToSecondRiderAndReleasesCapacityOnDelivery() throws Exception {
        ActorBundle actors = insertCustomerAndRestaurant();
        Identity r1 = insertRider(2, true, true, 0.0005); // nearest
        Identity r2 = insertRider(2, true, true, 0.0020); // second nearest
        UUID orderId = createReadyOrder(actors);

        ClaimedJob firstClaim = dispatchQueue.claimAvailableJobs(1).getFirst();
        dispatchWorker.processJob(firstClaim);
        UUID firstOffer = offerService.getActiveOffers(r1.actorId()).offers().getFirst().offerId();
        assertNotNull(firstOffer);

        // Keep both riders online across genuine 30-second expiration window
        for (int i = 0; i < 7; i++) {
            Thread.sleep(5000);
            locationStore.update(r1.actorId(), new LocationRequest(BASE_LAT + 0.0005, BASE_LNG));
            locationStore.update(r2.actorId(), new LocationRequest(BASE_LAT + 0.0020, BASE_LNG));
        }

        // Reclaim due job -> marks r1's offer EXPIRED and dispatches replacement offer to unoffered r2
        ClaimedJob secondClaim = dispatchQueue.claimAvailableJobs(1).getFirst();
        dispatchWorker.processJob(secondClaim);
        assertEquals("EXPIRED", jdbcTemplate.queryForObject("SELECT status FROM delivery_offers WHERE id = ?", String.class, firstOffer));

        UUID secondOffer = offerService.getActiveOffers(r2.actorId()).offers().getFirst().offerId();
        AcceptOfferResponse accepted = offerService.acceptOffer(r2.actorId(), secondOffer);
        assertEquals(r2.actorId(), accepted.riderId());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, r2.actorId()));

        // Old offer cannot be accepted after reassignment
        assertThrows(DispatchException.class, () -> offerService.acceptOffer(r1.actorId(), firstOffer));

        // Pickup -> Deliver -> capacity released exactly once; duplicate deliver no-op
        orderService.updateStatus(r2, orderId, OrderStatus.PICKED_UP);
        orderService.updateStatus(r2, orderId, OrderStatus.DELIVERED);
        orderService.updateStatus(r2, orderId, OrderStatus.DELIVERED);
        assertEquals(0, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, r2.actorId()));
        assertEquals("COMPLETED", jdbcTemplate.queryForObject("SELECT status FROM dispatch_jobs WHERE order_id = ?", String.class, orderId));
        assertNull(jdbcTemplate.queryForObject("SELECT claim_token FROM dispatch_jobs WHERE order_id = ?", UUID.class, orderId));
        assertDispatchInvariants();
    }

    @Test
    void handlesCancelVsAcceptRaceAndNoRiderReschedule() throws Exception {
        ActorBundle actors = insertCustomerAndRestaurant();

        // No eligible riders -> job stays PENDING and rescheduled cleanly
        UUID noRiderOrder = createReadyOrder(actors);
        ClaimedJob noRiderJob = dispatchQueue.claimAvailableJobs(1).getFirst();
        dispatchWorker.processJob(noRiderJob);
        Map<String, Object> jobRow = jdbcTemplate.queryForMap(
                "SELECT status, claim_token, last_error FROM dispatch_jobs WHERE id = ?", noRiderJob.jobId());
        assertEquals("PENDING", jobRow.get("status"));
        assertNull(jobRow.get("claim_token"));
        assertEquals("NO_AVAILABLE_RIDER", jobRow.get("last_error"));

        // Cancel vs Accept race -> legal consistent state and 0 leaked capacity
        Identity rider = insertRider(2, true, true, 0.0010);
        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO delivery_offers (id, order_id, rider_id, status, distance_meters, attempt_number) VALUES (?, ?, ?, 'PENDING', 100, 1)",
                offerId, noRiderOrder, rider.actorId());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> cancelF = pool.submit(() -> {
                ready.countDown();
                try {
                    start.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                orderService.updateStatus(actors.restaurant(), noRiderOrder, OrderStatus.CANCELLED);
            });
            Future<?> acceptF = pool.submit(() -> {
                ready.countDown();
                try {
                    start.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                try {
                    offerService.acceptOffer(rider.actorId(), offerId);
                } catch (DispatchException ignored) {
                    // Legal when cancel acquired order lock first
                }
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            cancelF.get(30, TimeUnit.SECONDS);
            acceptF.get(30, TimeUnit.SECONDS);
        }
        assertEquals("CANCELLED", jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, noRiderOrder));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, rider.actorId()));
        assertDispatchInvariants();
    }

    @Test
    void eightParallelWorkersOnSingleReadyOrderCreateExactlyOnePendingOffer() throws Exception {
        ActorBundle actors = insertCustomerAndRestaurant();
        insertRider(2, true, true, 0.0005);
        insertRider(2, true, true, 0.0010);
        UUID orderId = createReadyOrder(actors);

        // 8 distinct workers (independent DispatchQueue/Worker calls) compete for 1 READY order
        AtomicInteger claimedCount = new AtomicInteger();
        tech.omslabs.tomatolive.testutil.ConcurrencyTestUtils.runWithBarrier(8, 30, () -> {
            List<ClaimedJob> claimed = dispatchQueue.claimAvailableJobs(1);
            for (ClaimedJob job : claimed) {
                claimedCount.incrementAndGet();
                dispatchWorker.processJob(job);
            }
            return null;
        });

        assertEquals(1, claimedCount.get());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_jobs WHERE order_id = ? AND status IN ('PENDING','PROCESSING')",
                Integer.class, orderId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_offers WHERE order_id = ? AND status = 'PENDING'",
                Integer.class, orderId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_assignments WHERE order_id = ?",
                Integer.class, orderId));
        assertDispatchInvariants();
    }

    @Test
    void fourOrdersCompetingForFreshTwoSlotRiderAssignExactlyTwoAndReleaseOnCancelAndDeliver() throws Exception {
        ActorBundle actors = insertCustomerAndRestaurant();
        Identity rider = insertRider(2, true, true, 0.0010); // fresh rider, active_orders=0, capacity=2
        List<UUID> offers = new ArrayList<>();
        List<UUID> orders = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            UUID oid = createReadyOrder(actors);
            UUID fid = UUID.randomUUID();
            jdbcTemplate.update(
                    "INSERT INTO delivery_offers (id, order_id, rider_id, status, distance_meters, attempt_number) VALUES (?, ?, ?, 'PENDING', 200, 1)",
                    fid, oid, rider.actorId());
            orders.add(oid);
            offers.add(fid);
        }

        AtomicInteger ok = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<java.util.concurrent.Callable<Object>> tasks = new ArrayList<>();
        for (UUID fid : offers) {
            tasks.add(() -> {
                try {
                    offerService.acceptOffer(rider.actorId(), fid);
                    ok.incrementAndGet();
                } catch (DispatchException ex) {
                    assertEquals(409, ex.getStatus().value());
                    conflicts.incrementAndGet();
                }
                return null;
            });
        }
        tech.omslabs.tomatolive.testutil.ConcurrencyTestUtils.runConcurrently(tasks, 30);

        assertEquals(2, ok.get());
        assertEquals(2, conflicts.get());
        assertEquals(2, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, rider.actorId()));
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_assignments WHERE rider_id = ? AND ended_at IS NULL",
                Integer.class, rider.actorId()));

        // Release 1 slot via cancellation and 1 slot via delivery (each releases exactly once)
        List<UUID> assignedOrders = jdbcTemplate.query(
                "SELECT order_id FROM delivery_assignments WHERE rider_id = ? AND ended_at IS NULL ORDER BY order_id",
                (rs, rowNum) -> rs.getObject("order_id", UUID.class),
                rider.actorId());
        orderService.updateStatus(actors.restaurant(), assignedOrders.get(0), OrderStatus.CANCELLED);
        assertEquals(1, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, rider.actorId()));
        orderService.updateStatus(rider, assignedOrders.get(1), OrderStatus.PICKED_UP);
        orderService.updateStatus(rider, assignedOrders.get(1), OrderStatus.DELIVERED);
        orderService.updateStatus(rider, assignedOrders.get(1), OrderStatus.DELIVERED);
        assertEquals(0, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, rider.actorId()));
        assertDispatchInvariants();
    }

    @Test
    void handlesAcceptVsWorkerAndCancelVsExpirationRacesWithoutStuckJobs() throws Exception {
        ActorBundle actors = insertCustomerAndRestaurant();
        Identity r1 = insertRider(2, true, true, 0.0005);
        Identity r2 = insertRider(2, true, true, 0.0020);
        UUID orderId = createReadyOrder(actors);
        ClaimedJob initialJob = dispatchQueue.claimAvailableJobs(1).getFirst();
        dispatchWorker.processJob(initialJob);
        UUID offerId = offerService.getActiveOffers(r1.actorId()).offers().getFirst().offerId();

        // Force job due + accept vs worker processing concurrently
        jdbcTemplate.update("UPDATE dispatch_jobs SET available_at = clock_timestamp() - interval '1 second' WHERE order_id = ?", orderId);
        List<java.util.concurrent.Callable<Object>> acceptVsWorker = List.of(
                () -> {
                    try {
                        offerService.acceptOffer(r1.actorId(), offerId);
                    } catch (DispatchException ignored) {
                        // Legal if worker expired offer first
                    }
                    return null;
                },
                () -> {
                    for (ClaimedJob job : dispatchQueue.claimAvailableJobs(1)) {
                        try {
                            dispatchWorker.processJob(job);
                        } catch (DispatchException ex) {
                            // Expected stale-worker fencing if acceptOffer completed the job before Phase B.
                            assertEquals("STALE_DISPATCH_CLAIM", ex.getCode());
                        }
                    }
                    return null;
                });
        tech.omslabs.tomatolive.testutil.ConcurrencyTestUtils.runConcurrently(acceptVsWorker, 30);
        assertDispatchInvariants();

        // Separate order: cancel vs expiration worker race -> order CANCELLED, no active assignment/pending offer
        UUID cancelOrder = createReadyOrder(actors);
        ClaimedJob cJob = dispatchQueue.claimAvailableJobs(1).getFirst();
        dispatchWorker.processJob(cJob);
        jdbcTemplate.update(
                """
                UPDATE delivery_offers
                SET created_at = statement_timestamp() - interval '35 seconds',
                    expires_at = statement_timestamp() - interval '5 seconds'
                WHERE order_id = ?
                """,
                cancelOrder);
        jdbcTemplate.update("UPDATE dispatch_jobs SET available_at = clock_timestamp() - interval '1 second' WHERE order_id = ?", cancelOrder);

        List<java.util.concurrent.Callable<Object>> cancelVsExpire = List.of(
                () -> {
                    orderService.updateStatus(actors.restaurant(), cancelOrder, OrderStatus.CANCELLED);
                    return null;
                },
                () -> {
                    for (ClaimedJob job : dispatchQueue.claimAvailableJobs(1)) {
                        try {
                            dispatchWorker.processJob(job);
                        } catch (DispatchException ex) {
                            // Expected stale-worker fencing if acceptOffer completed the job before Phase B.
                            assertEquals("STALE_DISPATCH_CLAIM", ex.getCode());
                        }
                    }
                    return null;
                });
        tech.omslabs.tomatolive.testutil.ConcurrencyTestUtils.runConcurrently(cancelVsExpire, 30);
        assertEquals("CANCELLED", jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, cancelOrder));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM delivery_assignments WHERE order_id = ? AND ended_at IS NULL", Integer.class, cancelOrder));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM delivery_offers WHERE order_id = ? AND status = 'PENDING'", Integer.class, cancelOrder));
        assertDispatchInvariants();
        // Keep r2 online check referenced
        assertTrue(locationStore.current(r2.actorId()).isPresent());
    }

    private void assertDispatchInvariants() {
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT order_id FROM delivery_assignments WHERE ended_at IS NULL GROUP BY order_id HAVING COUNT(*) > 1) x",
                Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT order_id FROM delivery_offers WHERE status = 'PENDING' GROUP BY order_id HAVING COUNT(*) > 1) x",
                Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT order_id FROM dispatch_jobs WHERE status IN ('PENDING','PROCESSING') GROUP BY order_id HAVING COUNT(*) > 1) x",
                Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM riders WHERE active_orders < 0 OR active_orders > capacity",
                Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM (
                    SELECT r.id
                    FROM riders r
                    LEFT JOIN delivery_assignments a ON a.rider_id = r.id AND a.ended_at IS NULL
                    GROUP BY r.id, r.active_orders
                    HAVING COUNT(a.id) <> r.active_orders
                ) x
                """,
                Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_offers WHERE status = 'ACCEPTED' AND (accepted_at IS NULL OR accepted_at >= expires_at)",
                Integer.class));
    }
}
