package tech.omslabs.tomatolive.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;

/**
 * Delivery offer retrieval and concurrency-safe acceptance service.
 *
 * Acceptance transaction strictly enforces:
 *   1. Rider connectivity check in Redis OUTSIDE any DB transaction (no locks held during Redis I/O).
 *   2. Global lock order: orders -> dispatch_jobs -> delivery_offers -> riders -> delivery_assignments.
 *   3. Post-lock authoritative PostgreSQL clock_timestamp() deadline validation (accepted_at < expires_at).
 *   4. Actual capacity check (active_orders < capacity) backed by V5 assignment_load trigger (ADR-015).
 *   5. Never mutates riders.active_orders directly and leaves orders.status = READY until physical pickup.
 */
@Service
public class OfferService {

    public record OfferItem(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId
    ) {
    }

    public record OfferListResponse(List<OfferItem> offers) {
    }

    public record AcceptOfferResponse(
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            @JsonProperty("offer_id") UUID offerId
    ) {
    }

    private record OfferLookup(UUID orderId, UUID riderId) {
    }

    private record LockedOffer(UUID riderId, String status, Instant createdAt, Instant expiresAt) {
    }

    private record LockedRider(boolean riderEnabled, boolean userEnabled, int capacity, int activeOrders) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final RiderLocationStore locationStore;
    private final TransactionTemplate txTemplate;

    public OfferService(
            JdbcTemplate jdbcTemplate,
            RiderLocationStore locationStore,
            TransactionTemplate transactionTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.locationStore = locationStore;
        this.txTemplate = new TransactionTemplate(transactionTemplate.getTransactionManager());
        this.txTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Transactional(readOnly = true)
    public OfferListResponse getActiveOffers(UUID riderId) {
        List<OfferItem> offers = jdbcTemplate.query(
                """
                SELECT o.id AS offer_id, o.order_id
                FROM delivery_offers o
                JOIN orders ord ON ord.id = o.order_id
                JOIN riders r ON r.id = o.rider_id
                JOIN users u ON u.id = r.user_id
                WHERE o.rider_id = ?
                  AND r.enabled = TRUE
                  AND u.enabled = TRUE
                  AND o.status = 'PENDING'
                  AND o.expires_at > clock_timestamp()
                  AND ord.status = 'READY'
                  AND NOT EXISTS (
                      SELECT 1
                      FROM delivery_assignments a
                      WHERE a.order_id = o.order_id AND a.ended_at IS NULL
                  )
                ORDER BY o.created_at ASC, o.id ASC
                """,
                (rs, rowNum) -> new OfferItem(
                        rs.getObject("offer_id", UUID.class),
                        rs.getObject("order_id", UUID.class)),
                riderId);
        return new OfferListResponse(offers);
    }

    public AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId) {
        // Pre-lookup outside TX so wrong-owner/missing checks return exact errors without locking.
        OfferLookup lookup = findOfferLookup(offerId);
        if (lookup == null) {
            throw DispatchErrors.offerNotFound();
        }
        if (!lookup.riderId().equals(riderId)) {
            throw DispatchErrors.accessDenied();
        }

        // Verify rider connectivity in Redis OUTSIDE any DB lock!
        if (locationStore.current(riderId).isEmpty()) {
            throw DispatchErrors.riderOffline();
        }

        try {
            return txTemplate.execute(status -> acceptOfferLocked(lookup.orderId(), riderId, offerId));
        } catch (DataAccessException ex) {
            String sqlState = extractSqlState(ex);
            if ("P7001".equals(sqlState)) {
                throw DispatchErrors.riderCapacityExceeded();
            }
            if ("23505".equals(sqlState)) {
                throw DispatchErrors.orderAlreadyAssigned();
            }
            throw ex;
        }
    }

    private AcceptOfferResponse acceptOfferLocked(UUID orderId, UUID riderId, UUID offerId) {
        // 1. Lock order
        List<String> orderRows = jdbcTemplate.query(
                "SELECT status FROM orders WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getString("status"),
                orderId);
        if (orderRows.isEmpty()) {
            throw DispatchErrors.offerNotFound();
        }
        String orderStatus = orderRows.getFirst();

        // 2. Lock live dispatch job (consistent global lock order: orders -> dispatch_jobs -> delivery_offers -> riders)
        jdbcTemplate.query(
                "SELECT id FROM dispatch_jobs WHERE order_id = ? AND status IN ('PENDING', 'PROCESSING') FOR UPDATE",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                orderId);

        // 3. Lock delivery offer
        List<LockedOffer> offerRows = jdbcTemplate.query(
                "SELECT rider_id, status, created_at, expires_at FROM delivery_offers WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> new LockedOffer(
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("expires_at").toInstant()),
                offerId);
        if (offerRows.isEmpty()) {
            throw DispatchErrors.offerNotFound();
        }
        LockedOffer offer = offerRows.getFirst();
        if (!offer.riderId().equals(riderId)) {
            throw DispatchErrors.accessDenied();
        }

        // 4. Lock rider row (matches V5 trigger update order)
        List<LockedRider> riderRows = jdbcTemplate.query(
                """
                SELECT r.enabled AS rider_enabled, u.enabled AS user_enabled, r.capacity, r.active_orders
                FROM riders r
                JOIN users u ON u.id = r.user_id
                WHERE r.id = ?
                FOR UPDATE OF r
                """,
                (rs, rowNum) -> new LockedRider(
                        rs.getBoolean("rider_enabled"),
                        rs.getBoolean("user_enabled"),
                        rs.getInt("capacity"),
                        rs.getInt("active_orders")),
                riderId);
        if (riderRows.isEmpty()) {
            throw DispatchErrors.riderCapacityExceeded();
        }
        LockedRider rider = riderRows.getFirst();

        // Validate business preconditions after acquiring all locks.
        if (!"READY".equals(orderStatus)) {
            throw DispatchErrors.orderNotReady();
        }
        Boolean alreadyAssigned = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM delivery_assignments WHERE order_id = ? AND ended_at IS NULL)",
                Boolean.class,
                orderId);
        if (Boolean.TRUE.equals(alreadyAssigned)) {
            throw DispatchErrors.orderAlreadyAssigned();
        }
        if (!"PENDING".equals(offer.status())) {
            throw DispatchErrors.offerExpired();
        }
        if (!rider.riderEnabled() || !rider.userEnabled() || rider.activeOrders() >= rider.capacity()) {
            throw DispatchErrors.riderCapacityExceeded();
        }

        // Sample PostgreSQL wall-clock AFTER lock wait (never now()!).
        Instant acceptTs = jdbcTemplate.queryForObject(
                "SELECT clock_timestamp()",
                (rs, rowNum) -> rs.getTimestamp(1).toInstant());
        if (acceptTs == null || acceptTs.isBefore(offer.createdAt()) || !acceptTs.isBefore(offer.expiresAt())) {
            throw DispatchErrors.offerExpired();
        }

        Timestamp acceptTimestamp = Timestamp.from(acceptTs);
        int offerUpdated = jdbcTemplate.update(
                """
                UPDATE delivery_offers
                SET status = 'ACCEPTED',
                    accepted_at = ?
                WHERE id = ?
                  AND rider_id = ?
                  AND status = 'PENDING'
                  AND ? >= created_at
                  AND ? < expires_at
                """,
                acceptTimestamp,
                offerId,
                riderId,
                acceptTimestamp,
                acceptTimestamp);
        if (offerUpdated != 1) {
            throw DispatchErrors.offerExpired();
        }

        // 5. Insert active assignment; V5 assignment_load trigger increments riders.active_orders once (ADR-015).
        jdbcTemplate.update(
                "INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (?, ?, ?)",
                orderId,
                riderId,
                offerId);

        // Complete live dispatch job and clear claim fields so any stale worker loses ownership cleanly.
        jdbcTemplate.update(
                """
                UPDATE dispatch_jobs
                SET status = 'COMPLETED',
                    claimed_at = NULL,
                    claim_expires_at = NULL,
                    claim_token = NULL,
                    last_error = NULL,
                    updated_at = clock_timestamp()
                WHERE order_id = ?
                  AND status IN ('PENDING', 'PROCESSING')
                """,
                orderId);

        return new AcceptOfferResponse(orderId, riderId, offerId);
    }

    private OfferLookup findOfferLookup(UUID offerId) {
        List<OfferLookup> rows = jdbcTemplate.query(
                "SELECT order_id, rider_id FROM delivery_offers WHERE id = ?",
                (rs, rowNum) -> new OfferLookup(
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class)),
                offerId);
        return rows.stream().findFirst().orElse(null);
    }

    private static String extractSqlState(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
            cursor = cursor.getCause();
        }
        return null;
    }
}
