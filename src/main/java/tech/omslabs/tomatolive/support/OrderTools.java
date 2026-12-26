package tech.omslabs.tomatolive.support;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.omslabs.tomatolive.order.OrderErrors;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Position;
import tech.omslabs.tomatolive.support.DelayPolicy.DelayEvidence;
import tech.omslabs.tomatolive.support.DelayPolicy.DelayReason;
import tech.omslabs.tomatolive.support.DelayPolicy.RiderConnectivity;
import tech.omslabs.tomatolive.tracking.EtaCalculator;

/**
 * Authorized read-only backend tools providing verified facts for AI customer support
 * and administrative delay diagnostics.
 *
 * Reuses Phase 14 RiderLocationStore, Phase 16 EtaCalculator, and DelayPolicy.
 * Never exposes database rows to Gemini and never mutates business tables.
 */
@Service
public class OrderTools {

    private static final Logger log = LoggerFactory.getLogger(OrderTools.class);

    public record OrderFacts(
            UUID orderId,
            OrderStatus status,
            String paymentStatus,
            boolean hasActiveAssignment,
            RiderConnectivity riderConnectivity,
            Position riderPosition,
            Long etaSeconds,
            DelayReason delayReason,
            DelayEvidence evidence
    ) {
        public boolean isTerminal() {
            return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
        }
    }

    private record OrderRow(
            UUID orderId,
            OrderStatus status,
            String paymentStatus,
            UUID activeRiderId,
            double restaurantLat,
            double restaurantLng,
            double deliveryLat,
            double deliveryLng,
            Long acceptedElapsedSeconds,
            Long pickedUpElapsedSeconds,
            String latestDispatchJobStatus,
            String latestDispatchError,
            long expiredOfferCount,
            boolean hasValidPendingOffer
    ) {
        boolean isTerminal() {
            return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
        }
    }

    private static final String BASE_SELECT_SQL =
            """
            SELECT o.id AS order_id,
                   o.status,
                   p.status AS payment_status,
                   a.rider_id AS active_rider_id,
                   r.latitude AS rest_lat,
                   r.longitude AS rest_lng,
                   o.delivery_latitude AS del_lat,
                   o.delivery_longitude AS del_lng,
                   CASE
                       WHEN o.accepted_at IS NOT NULL
                       THEN FLOOR(EXTRACT(EPOCH FROM (clock_timestamp() - o.accepted_at)))::bigint
                       ELSE NULL
                   END AS accepted_elapsed_seconds,
                   CASE
                       WHEN o.picked_up_at IS NOT NULL
                       THEN FLOOR(EXTRACT(EPOCH FROM (clock_timestamp() - o.picked_up_at)))::bigint
                       ELSE NULL
                   END AS picked_up_elapsed_seconds,
                   dj.status AS latest_dispatch_job_status,
                   dj.last_error AS latest_dispatch_error,
                   COALESCE(off.expired_offer_count, 0) AS expired_offer_count,
                   COALESCE(off.has_valid_pending_offer, FALSE) AS has_valid_pending_offer
            FROM orders o
            JOIN restaurants r ON r.id = o.restaurant_id
            LEFT JOIN payments p ON p.order_id = o.id
            LEFT JOIN delivery_assignments a
              ON a.order_id = o.id AND a.ended_at IS NULL
            LEFT JOIN LATERAL (
                SELECT d.status, d.last_error
                FROM dispatch_jobs d
                WHERE d.order_id = o.id
                ORDER BY d.created_at DESC, d.id DESC
                LIMIT 1
            ) dj ON TRUE
            LEFT JOIN LATERAL (
                SELECT COUNT(*) FILTER (
                           WHERE doff.status = 'EXPIRED'
                              OR (doff.status = 'PENDING' AND doff.expires_at <= clock_timestamp())
                       ) AS expired_offer_count,
                       BOOL_OR(doff.status = 'PENDING' AND doff.expires_at > clock_timestamp()) AS has_valid_pending_offer
                FROM delivery_offers doff
                WHERE doff.order_id = o.id
            ) off ON TRUE
            """;

    private static final String CUSTOMER_QUERY_SQL =
            BASE_SELECT_SQL + " JOIN customers c ON c.id = o.customer_id JOIN users cu ON cu.id = c.user_id"
                    + " WHERE o.id = ? AND o.customer_id = ? AND cu.enabled = TRUE";
    private static final String ADMIN_QUERY_SQL = BASE_SELECT_SQL + " WHERE o.id = ?";

    private final JdbcTemplate jdbcTemplate;
    private final RiderLocationStore locationStore;
    private final EtaCalculator etaCalculator;
    private final DelayPolicy delayPolicy;

    public OrderTools(
            JdbcTemplate jdbcTemplate,
            RiderLocationStore locationStore,
            EtaCalculator etaCalculator,
            DelayPolicy delayPolicy) {
        this.jdbcTemplate = jdbcTemplate;
        this.locationStore = locationStore;
        this.etaCalculator = etaCalculator;
        this.delayPolicy = delayPolicy;
    }

    /**
     * Scoped ownership check executed BEFORE contacting Gemini.
     * Returns 404 ORDER_NOT_FOUND for both non-existent and cross-customer orders.
     */
    @Transactional(readOnly = true)
    public void authorize(UUID orderId, UUID customerId) {
        List<UUID> rows = jdbcTemplate.query(
                """
                SELECT o.id
                FROM orders o
                JOIN customers c ON c.id = o.customer_id
                JOIN users cu ON cu.id = c.user_id
                WHERE o.id = ? AND o.customer_id = ? AND cu.enabled = TRUE
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                orderId,
                customerId);
        if (rows.isEmpty()) {
            throw OrderErrors.orderNotFound();
        }
    }

    public OrderFacts progress(UUID orderId, UUID customerId) {
        return read(orderId, customerId);
    }

    public OrderFacts diagnose(UUID orderId, UUID customerId) {
        return read(orderId, customerId);
    }

    public OrderFacts operations(UUID orderId) {
        // Single atomic SELECT executes and releases the JDBC connection before Redis I/O.
        List<OrderRow> rows = jdbcTemplate.query(ADMIN_QUERY_SQL, OrderTools::mapRow, orderId);
        OrderRow row = rows.stream().findFirst().orElseThrow(OrderErrors::orderNotFound);
        return enrich(row);
    }

    /**
     * Re-applies customer ownership filter after tool routing to guard against authorization changes.
     * Single atomic SELECT releases the DB connection before Redis I/O.
     */
    public OrderFacts read(UUID orderId, UUID customerId) {
        List<OrderRow> rows = jdbcTemplate.query(CUSTOMER_QUERY_SQL, OrderTools::mapRow, orderId, customerId);
        OrderRow row = rows.stream().findFirst().orElseThrow(OrderErrors::orderNotFound);
        return enrich(row);
    }

    private OrderFacts enrich(OrderRow row) {
        boolean hasActiveAssignment = !row.isTerminal() && row.activeRiderId() != null;
        RiderConnectivity connectivity = RiderConnectivity.NOT_APPLICABLE;
        Position position = null;

        if (hasActiveAssignment) {
            try {
                Optional<Position> posOpt = locationStore.current(row.activeRiderId());
                if (posOpt.isPresent()) {
                    connectivity = RiderConnectivity.ONLINE;
                    position = posOpt.get();
                } else {
                    connectivity = RiderConnectivity.OFFLINE;
                }
            } catch (RuntimeException ex) {
                // Distinguish Redis outage from confirmed rider offline state.
                log.warn("Rider location lookup unavailable during support read (type={})", ex.getClass().getSimpleName());
                connectivity = RiderConnectivity.UNAVAILABLE;
                position = null;
            }
        }

        Long etaSeconds = etaCalculator.estimateSeconds(
                row.status(),
                hasActiveAssignment,
                position,
                row.restaurantLat(),
                row.restaurantLng(),
                row.deliveryLat(),
                row.deliveryLng());

        DelayEvidence evidence = new DelayEvidence(
                row.status(),
                row.paymentStatus(),
                hasActiveAssignment,
                connectivity,
                row.acceptedElapsedSeconds(),
                row.pickedUpElapsedSeconds(),
                row.latestDispatchJobStatus(),
                row.latestDispatchError(),
                row.expiredOfferCount(),
                row.hasValidPendingOffer());

        DelayReason delayReason = delayPolicy.classify(evidence);

        return new OrderFacts(
                row.orderId(),
                row.status(),
                row.paymentStatus(),
                hasActiveAssignment,
                connectivity,
                position,
                etaSeconds,
                delayReason,
                evidence);
    }

    private static OrderRow mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        Long acceptedElapsed = rs.getObject("accepted_elapsed_seconds", Long.class);
        Long pickedUpElapsed = rs.getObject("picked_up_elapsed_seconds", Long.class);
        return new OrderRow(
                rs.getObject("order_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getString("payment_status"),
                rs.getObject("active_rider_id", UUID.class),
                rs.getDouble("rest_lat"),
                rs.getDouble("rest_lng"),
                rs.getDouble("del_lat"),
                rs.getDouble("del_lng"),
                acceptedElapsed,
                pickedUpElapsed,
                rs.getString("latest_dispatch_job_status"),
                rs.getString("latest_dispatch_error"),
                rs.getLong("expired_offer_count"),
                rs.getBoolean("has_valid_pending_offer"));
    }
}
