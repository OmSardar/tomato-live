package tech.omslabs.tomatolive.dispatch;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tech.omslabs.tomatolive.dispatch.DispatchQueue.ClaimedJob;
import tech.omslabs.tomatolive.rider.location.RiderCandidateService;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Candidate;

/**
 * Bounded asynchronous dispatch worker consuming durable PostgreSQL dispatch_jobs.
 *
 * Guarantees:
 *   - At-least-once job execution with claim-token-fenced transactional business effects.
 *   - Single durable scheduling system: creating a 30s offer reschedules the SAME dispatch_job
 *     at offer.expires_at (cleared claim fields) instead of spawning a second sweeper.
 *   - Global lock order: orders -> dispatch_jobs -> delivery_offers -> riders -> delivery_assignments.
 *   - Never performs Redis I/O while holding database row locks and never sleeps 30s waiting for offers.
 */
@Component
public class DispatchWorker implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private record DispatchContext(
            String orderStatus,
            double restaurantLat,
            double restaurantLng,
            boolean hasActiveAssignment,
            UUID pendingOfferId,
            Instant pendingOfferExpiresAt,
            boolean pendingOfferExpired
    ) {
    }

    private record LockedJob(String status, UUID claimToken, boolean leaseValid) {
    }

    private record LockedPendingOffer(UUID id, Instant expiresAt, boolean expired) {
    }

    private record LockedRider(boolean riderEnabled, boolean userEnabled, int capacity, int activeOrders, long pendingOffers) {
        boolean canReceiveOffer() {
            return riderEnabled && userEnabled && (activeOrders + pendingOffers) < capacity;
        }
    }

    private final DispatchQueue dispatchQueue;
    private final RiderCandidateService candidateService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final Duration reofferCooldown;
    private final int maxJobsPerPoll;
    private final Semaphore freeSlots;
    private final ExecutorService workerPool;

    public DispatchWorker(
            DispatchQueue dispatchQueue,
            RiderCandidateService candidateService,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            @Value("${tomato.dispatch.worker-concurrency:4}") int workerConcurrency,
            @Value("${tomato.dispatch.max-jobs-per-poll:8}") int maxJobsPerPoll,
            @Value("${tomato.dispatch.reoffer-cooldown:10s}") Duration reofferCooldown) {
        if (workerConcurrency <= 0 || maxJobsPerPoll <= 0) {
            throw new IllegalStateException("worker-concurrency and max-jobs-per-poll must be positive.");
        }
        if (reofferCooldown == null || reofferCooldown.isNegative()) {
            throw new IllegalStateException("reoffer-cooldown must not be negative.");
        }
        this.dispatchQueue = dispatchQueue;
        this.candidateService = candidateService;
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(transactionTemplate.getTransactionManager());
        this.txTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.reofferCooldown = reofferCooldown;
        this.maxJobsPerPoll = maxJobsPerPoll;
        this.freeSlots = new Semaphore(workerConcurrency);
        AtomicInteger threadSeq = new AtomicInteger(1);
        this.workerPool = Executors.newFixedThreadPool(workerConcurrency, runnable -> {
            Thread t = new Thread(runnable, "dispatch-worker-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    @Scheduled(
            fixedDelayString = "${tomato.dispatch.poll-interval:200ms}",
            initialDelayString = "${tomato.dispatch.poll-interval:200ms}")
    public void pollAndDispatch() {
        int available = Math.min(maxJobsPerPoll, freeSlots.availablePermits());
        if (available <= 0) {
            return;
        }
        final List<ClaimedJob> claimed;
        try {
            claimed = dispatchQueue.claimAvailableJobs(available);
        } catch (RuntimeException ex) {
            log.warn("Dispatch queue claim skipped due to error ({})", ex.getClass().getSimpleName());
            return;
        }
        for (ClaimedJob job : claimed) {
            if (!freeSlots.tryAcquire()) {
                // Lease recovery will safely reclaim this job if we cannot acquire a local slot.
                break;
            }
            try {
                workerPool.execute(() -> {
                    try {
                        processJobSafely(job);
                    } finally {
                        freeSlots.release();
                    }
                });
            } catch (RuntimeException ex) {
                freeSlots.release();
                log.warn("Dispatch worker rejected job submission ({})", ex.getClass().getSimpleName());
            }
        }
    }

    private void processJobSafely(ClaimedJob job) {
        try {
            processJob(job);
        } catch (DispatchException ex) {
            if ("STALE_DISPATCH_CLAIM".equals(ex.getCode())) {
                log.debug("Discarded stale dispatch claim for job={} order={}", job.jobId(), job.orderId());
                return;
            }
            log.warn("Dispatch job={} failed with code={}", job.jobId(), ex.getCode());
        } catch (RuntimeException ex) {
            log.warn("Dispatch job={} encountered error ({})", job.jobId(), ex.getClass().getSimpleName());
            try {
                txTemplate.executeWithoutResult(status -> dispatchQueue.rescheduleAfterDelayFenced(
                        job, dispatchQueue.computeRetryDelayMs(job.attemptCount()), "WORKER_ERROR"));
            } catch (RuntimeException ignored) {
                // If DB is unavailable or claim expired, lease recovery will reclaim the job.
            }
        }
    }

    /**
     * Executes one dispatch pass for a claimed job. Package-accessible for deterministic integration tests.
     */
    public void processJob(ClaimedJob job) {
        // Phase A: Read context & run Redis candidate discovery OUTSIDE any database locks.
        DispatchContext ctx = loadContext(job.orderId());
        if (ctx == null || !"READY".equals(ctx.orderStatus())) {
            txTemplate.executeWithoutResult(s -> finalizeIneligibleLocked(job, false));
            return;
        }
        if (ctx.hasActiveAssignment()) {
            txTemplate.executeWithoutResult(s -> finalizeIneligibleLocked(job, true));
            return;
        }
        if (ctx.pendingOfferId() != null && !ctx.pendingOfferExpired()) {
            txTemplate.executeWithoutResult(s -> {
                verifyClaimOwnershipLocked(job);
                requireUpdated(dispatchQueue.rescheduleAtFenced(job, ctx.pendingOfferExpiresAt(), null));
            });
            return;
        }

        Optional<Candidate> candidateOpt;
        String discoveryError = null;
        try {
            candidateOpt = discoverCandidate(job.orderId(), ctx.restaurantLat(), ctx.restaurantLng());
        } catch (RuntimeException ex) {
            log.warn("Redis candidate discovery unavailable for order={} ({})", job.orderId(), ex.getClass().getSimpleName());
            candidateOpt = Optional.empty();
            discoveryError = "REDIS_UNAVAILABLE";
        }

        final Optional<Candidate> selectedCandidate = candidateOpt;
        final String lastError = discoveryError;

        // Phase B: Short fenced transaction strictly obeying global lock order:
        // orders -> dispatch_jobs -> delivery_offers -> riders.
        txTemplate.executeWithoutResult(status -> applyDispatchDecisionLocked(job, selectedCandidate, lastError));
    }

    private Optional<Candidate> discoverCandidate(UUID orderId, double restLat, double restLng) {
        // 1. Prefer riders who have never received an offer for this order.
        Set<UUID> allOffered = candidateService.loadPreviouslyOfferedRiderIds(orderId);
        Optional<Candidate> unoffered = candidateService.nearestEligible(restLat, restLng, allOffered);
        if (unoffered.isPresent()) {
            return unoffered;
        }
        // 2. Fallback: allow reconsidering riders whose latest offer expired outside the cooldown window.
        Set<UUID> coolingDown = candidateService.loadRecentlyExpiredRiderIds(orderId, reofferCooldown);
        return candidateService.nearestEligible(restLat, restLng, coolingDown);
    }

    private DispatchContext loadContext(UUID orderId) {
        List<DispatchContext> rows = jdbcTemplate.query(
                """
                SELECT o.status AS order_status,
                       r.latitude AS rest_lat,
                       r.longitude AS rest_lng,
                       EXISTS (
                           SELECT 1 FROM delivery_assignments a
                           WHERE a.order_id = o.id AND a.ended_at IS NULL
                       ) AS has_active_assignment,
                       po.id AS pending_offer_id,
                       po.expires_at AS pending_offer_expires_at,
                       CASE WHEN po.id IS NOT NULL AND po.expires_at <= clock_timestamp() THEN TRUE ELSE FALSE END AS pending_offer_expired
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                LEFT JOIN delivery_offers po
                  ON po.order_id = o.id AND po.status = 'PENDING'
                WHERE o.id = ?
                """,
                (rs, rowNum) -> {
                    Timestamp expTs = rs.getTimestamp("pending_offer_expires_at");
                    return new DispatchContext(
                            rs.getString("order_status"),
                            rs.getDouble("rest_lat"),
                            rs.getDouble("rest_lng"),
                            rs.getBoolean("has_active_assignment"),
                            rs.getObject("pending_offer_id", UUID.class),
                            expTs != null ? expTs.toInstant() : null,
                            rs.getBoolean("pending_offer_expired"));
                },
                orderId);
        return rows.stream().findFirst().orElse(null);
    }

    private void finalizeIneligibleLocked(ClaimedJob job, boolean alreadyAssigned) {
        String orderStatus = lockOrderStatus(job.orderId());
        verifyClaimOwnershipLocked(job);
        if (alreadyAssigned || hasActiveAssignment(job.orderId())) {
            requireUpdated(dispatchQueue.completeFenced(job));
        } else if (orderStatus == null || !"READY".equals(orderStatus)) {
            requireUpdated(dispatchQueue.cancelFenced(job, "ORDER_NOT_READY"));
        } else {
            requireUpdated(dispatchQueue.rescheduleAfterDelayFenced(job, dispatchQueue.getRetryBaseDelayMs(), "RETRY"));
        }
    }

    private void applyDispatchDecisionLocked(
            ClaimedJob job,
            Optional<Candidate> selectedCandidate,
            String discoveryError) {
        String orderStatus = lockOrderStatus(job.orderId());
        verifyClaimOwnershipLocked(job);

        if (orderStatus == null || !"READY".equals(orderStatus)) {
            requireUpdated(dispatchQueue.cancelFenced(job, "ORDER_NOT_READY"));
            return;
        }
        if (hasActiveAssignment(job.orderId())) {
            requireUpdated(dispatchQueue.completeFenced(job));
            return;
        }

        // Lock existing PENDING offer if present (lock order step 3).
        List<LockedPendingOffer> pendingOffers = jdbcTemplate.query(
                """
                SELECT id, expires_at, (expires_at <= clock_timestamp()) AS expired
                FROM delivery_offers
                WHERE order_id = ? AND status = 'PENDING'
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedPendingOffer(
                        rs.getObject("id", UUID.class),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getBoolean("expired")),
                job.orderId());
        if (!pendingOffers.isEmpty()) {
            LockedPendingOffer offer = pendingOffers.getFirst();
            if (!offer.expired()) {
                // Still valid: reschedule this same job at the offer's authoritative deadline.
                requireUpdated(dispatchQueue.rescheduleAtFenced(job, offer.expiresAt(), null));
                return;
            }
            // Expired: transition to EXPIRED before issuing a replacement offer.
            jdbcTemplate.update(
                    "UPDATE delivery_offers SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'",
                    offer.id());
        }

        if (selectedCandidate.isEmpty()) {
            long delayMs = dispatchQueue.computeRetryDelayMs(job.attemptCount());
            String reason = discoveryError != null ? discoveryError : "NO_AVAILABLE_RIDER";
            requireUpdated(dispatchQueue.rescheduleAfterDelayFenced(job, delayMs, reason));
            return;
        }

        Candidate candidate = selectedCandidate.get();
        // Lock selected rider (lock order step 4) and recheck capacity including unexpired pending offers.
        LockedRider rider = lockRiderForOffer(candidate.riderId());
        if (rider == null || !rider.canReceiveOffer()) {
            requireUpdated(dispatchQueue.rescheduleAfterDelayFenced(
                    job, dispatchQueue.getRetryBaseDelayMs(), "CANDIDATE_UNAVAILABLE"));
            return;
        }

        Integer nextAttempt = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(attempt_number), 0) + 1 FROM delivery_offers WHERE order_id = ?",
                Integer.class,
                job.orderId());

        // V4 statement_timestamp() defaults guarantee exact 30-second offer TTL from DB clock.
        Instant expiresAt = jdbcTemplate.queryForObject(
                """
                INSERT INTO delivery_offers (order_id, rider_id, status, distance_meters, attempt_number)
                VALUES (?, ?, 'PENDING', ?, ?)
                RETURNING expires_at
                """,
                (rs, rowNum) -> rs.getTimestamp("expires_at").toInstant(),
                job.orderId(),
                candidate.riderId(),
                candidate.meters(),
                nextAttempt != null ? nextAttempt : 1);

        // Fenced reschedule of the SAME dispatch_jobs row at the offer's exact expiration timestamp.
        // If ownership was lost, throwing rolls back the offer insert and expiration atomically.
        requireUpdated(dispatchQueue.rescheduleAtFenced(job, expiresAt, null));
    }

    private String lockOrderStatus(UUID orderId) {
        List<String> rows = jdbcTemplate.query(
                "SELECT status FROM orders WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getString("status"),
                orderId);
        return rows.stream().findFirst().orElse(null);
    }

    private void verifyClaimOwnershipLocked(ClaimedJob job) {
        List<LockedJob> rows = jdbcTemplate.query(
                """
                SELECT status,
                       claim_token,
                       (claim_expires_at IS NOT NULL AND claim_expires_at > clock_timestamp()) AS lease_valid
                FROM dispatch_jobs
                WHERE id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedJob(
                        rs.getString("status"),
                        rs.getObject("claim_token", UUID.class),
                        rs.getBoolean("lease_valid")),
                job.jobId());
        if (rows.isEmpty()) {
            throw DispatchErrors.staleClaim();
        }
        LockedJob locked = rows.getFirst();
        if (!"PROCESSING".equals(locked.status())
                || !job.claimToken().equals(locked.claimToken())
                || !locked.leaseValid()) {
            throw DispatchErrors.staleClaim();
        }
    }

    private boolean hasActiveAssignment(UUID orderId) {
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM delivery_assignments WHERE order_id = ? AND ended_at IS NULL)",
                Boolean.class,
                orderId);
        return Boolean.TRUE.equals(exists);
    }

    private LockedRider lockRiderForOffer(UUID riderId) {
        List<LockedRider> rows = jdbcTemplate.query(
                """
                SELECT r.enabled AS rider_enabled,
                       u.enabled AS user_enabled,
                       r.capacity,
                       r.active_orders,
                       (
                           SELECT COUNT(*)
                           FROM delivery_offers po
                           WHERE po.rider_id = r.id
                             AND po.status = 'PENDING'
                             AND po.expires_at > clock_timestamp()
                       ) AS pending_offers
                FROM riders r
                JOIN users u ON u.id = r.user_id
                WHERE r.id = ?
                FOR UPDATE OF r
                """,
                (rs, rowNum) -> new LockedRider(
                        rs.getBoolean("rider_enabled"),
                        rs.getBoolean("user_enabled"),
                        rs.getInt("capacity"),
                        rs.getInt("active_orders"),
                        rs.getLong("pending_offers")),
                riderId);
        return rows.stream().findFirst().orElse(null);
    }

    private static void requireUpdated(int rows) {
        if (rows != 1) {
            throw DispatchErrors.staleClaim();
        }
    }

    @Override
    public void destroy() {
        workerPool.shutdown();
        try {
            if (!workerPool.awaitTermination(10, TimeUnit.SECONDS)) {
                workerPool.shutdownNow();
            }
        } catch (InterruptedException ex) {
            workerPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
