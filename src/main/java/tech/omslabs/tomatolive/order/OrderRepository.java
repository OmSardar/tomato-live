package tech.omslabs.tomatolive.order;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;

/**
 * Spring JDBC repository for transactional order lifecycle persistence.
 * Never updates riders.active_orders directly — V5 assignment_load trigger owns capacity accounting (ADR-015).
 */
@Repository
public class OrderRepository {

    private final JdbcTemplate jdbcTemplate;

    public OrderRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean isActorEnabled(Identity identity) {
        if (identity == null || identity.role() == null || identity.actorId() == null) {
            return false;
        }
        Boolean enabled = switch (identity.role()) {
            case CUSTOMER -> jdbcTemplate.queryForObject(
                    """
                    SELECT EXISTS (
                        SELECT 1 FROM customers c JOIN users u ON u.id = c.user_id
                        WHERE c.id = ? AND u.enabled = TRUE AND u.role = 'CUSTOMER'
                    )
                    """,
                    Boolean.class,
                    identity.actorId());
            case RESTAURANT -> jdbcTemplate.queryForObject(
                    """
                    SELECT EXISTS (
                        SELECT 1 FROM restaurants r JOIN users u ON u.id = r.user_id
                        WHERE r.id = ? AND r.enabled = TRUE AND u.enabled = TRUE AND u.role = 'RESTAURANT'
                    )
                    """,
                    Boolean.class,
                    identity.actorId());
            case RIDER -> jdbcTemplate.queryForObject(
                    """
                    SELECT EXISTS (
                        SELECT 1 FROM riders r JOIN users u ON u.id = r.user_id
                        WHERE r.id = ? AND r.enabled = TRUE AND u.enabled = TRUE AND u.role = 'RIDER'
                    )
                    """,
                    Boolean.class,
                    identity.actorId());
            case ADMIN -> jdbcTemplate.queryForObject(
                    """
                    SELECT EXISTS (
                        SELECT 1 FROM users
                        WHERE id = ? AND enabled = TRUE AND role = 'ADMIN'
                    )
                    """,
                    Boolean.class,
                    identity.userId());
        };
        return Boolean.TRUE.equals(enabled);
    }

    public Optional<Boolean> findRestaurantEnabled(UUID restaurantId) {
        List<Boolean> rows = jdbcTemplate.query(
                "SELECT enabled FROM restaurants WHERE id = ?",
                (rs, rowNum) -> rs.getBoolean("enabled"),
                restaurantId);
        return rows.stream().findFirst();
    }

    public void insertOrder(UUID orderId, UUID customerId, UUID restaurantId, long total, double lat, double lng) {
        jdbcTemplate.update(
                """
                INSERT INTO orders (id, customer_id, restaurant_id, status, total, delivery_latitude, delivery_longitude)
                VALUES (?, ?, ?, 'PLACED', ?, ?, ?)
                """,
                orderId, customerId, restaurantId, total, lat, lng);
    }

    public void insertOrderItems(UUID orderId, List<OrderItemRequest> items) {
        jdbcTemplate.batchUpdate(
                """
                INSERT INTO order_items (order_id, name, quantity, unit_price)
                VALUES (?, ?, ?, ?)
                """,
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        OrderItemRequest item = items.get(i);
                        ps.setObject(1, orderId);
                        ps.setString(2, item.name().trim());
                        ps.setInt(3, item.quantity());
                        ps.setLong(4, item.unitPrice());
                    }

                    @Override
                    public int getBatchSize() {
                        return items.size();
                    }
                });
    }

    public void insertInitialPayment(UUID orderId, long total) {
        jdbcTemplate.update(
                """
                INSERT INTO payments (order_id, amount)
                VALUES (?, ?)
                """,
                orderId, total);
    }

    public void insertStatusHistory(
            UUID orderId,
            OrderStatus previousStatus,
            OrderStatus newStatus,
            UUID changedBy,
            String reason) {
        jdbcTemplate.update(
                """
                INSERT INTO order_status_history (order_id, previous_status, new_status, changed_by, reason)
                VALUES (?, ?, ?, ?, ?)
                """,
                orderId,
                previousStatus != null ? previousStatus.name() : null,
                newStatus.name(),
                changedBy,
                reason);
    }

    public boolean lockOrderForUpdate(UUID orderId) {
        List<UUID> rows = jdbcTemplate.query(
                "SELECT id FROM orders WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                orderId);
        return !rows.isEmpty();
    }

    public Optional<Order> findOrderById(UUID orderId) {
        List<Order> rows = jdbcTemplate.query(
                """
                SELECT o.id, o.customer_id, o.restaurant_id, o.status, o.total, o.currency,
                       p.status AS payment_status,
                       a.rider_id AS active_rider_id,
                       o.delivery_latitude, o.delivery_longitude,
                       o.created_at, o.updated_at, o.accepted_at, o.ready_at,
                       o.picked_up_at, o.delivered_at, o.cancelled_at
                FROM orders o
                JOIN payments p ON p.order_id = o.id
                LEFT JOIN delivery_assignments a
                  ON a.order_id = o.id AND a.ended_at IS NULL
                WHERE o.id = ?
                """,
                OrderRepository::mapOrder,
                orderId);
        return rows.stream().findFirst();
    }

    public boolean hasHistoricalOrActiveAssignment(UUID orderId, UUID riderId) {
        Boolean exists = jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM delivery_assignments
                    WHERE order_id = ? AND rider_id = ?
                )
                """,
                Boolean.class,
                orderId,
                riderId);
        return Boolean.TRUE.equals(exists);
    }

    public int updateOrderStatus(UUID orderId, OrderStatus newStatus) {
        return switch (newStatus) {
            case ACCEPTED -> jdbcTemplate.update(
                    "UPDATE orders SET status = 'ACCEPTED', accepted_at = clock_timestamp(), updated_at = clock_timestamp() WHERE id = ?",
                    orderId);
            case READY -> jdbcTemplate.update(
                    "UPDATE orders SET status = 'READY', ready_at = clock_timestamp(), updated_at = clock_timestamp() WHERE id = ?",
                    orderId);
            case PICKED_UP -> jdbcTemplate.update(
                    "UPDATE orders SET status = 'PICKED_UP', picked_up_at = clock_timestamp(), updated_at = clock_timestamp() WHERE id = ?",
                    orderId);
            case DELIVERED -> jdbcTemplate.update(
                    "UPDATE orders SET status = 'DELIVERED', delivered_at = clock_timestamp(), updated_at = clock_timestamp() WHERE id = ?",
                    orderId);
            case CANCELLED -> jdbcTemplate.update(
                    "UPDATE orders SET status = 'CANCELLED', cancelled_at = clock_timestamp(), updated_at = clock_timestamp() WHERE id = ?",
                    orderId);
            case PLACED -> throw new IllegalArgumentException("Cannot transition order back to PLACED");
        };
    }

    public void insertDispatchJob(UUID orderId) {
        jdbcTemplate.update(
                """
                INSERT INTO dispatch_jobs (order_id, status, attempt_count)
                VALUES (?, 'PENDING', 0)
                """,
                orderId);
    }

    public int cancelPendingOffers(UUID orderId) {
        return jdbcTemplate.update(
                """
                UPDATE delivery_offers
                SET status = 'CANCELLED'
                WHERE order_id = ?
                  AND status = 'PENDING'
                """,
                orderId);
    }

    /**
     * Acquires rider row lock (global lock order step 3) before closing an active assignment (step 4)
     * so V5 assignment_load trigger updates riders in the same order as offer acceptance.
     */
    public void lockActiveAssignmentRiderForUpdate(UUID orderId) {
        jdbcTemplate.query(
                """
                SELECT r.id
                FROM riders r
                JOIN delivery_assignments a ON a.rider_id = r.id
                WHERE a.order_id = ? AND a.ended_at IS NULL
                FOR UPDATE OF r
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                orderId);
    }

    public int closeActiveAssignment(UUID orderId, String endReason) {
        if (!"DELIVERED".equals(endReason) && !"CANCELLED".equals(endReason)) {
            throw new IllegalArgumentException("Unsupported assignment end reason");
        }
        return jdbcTemplate.update(
                """
                UPDATE delivery_assignments
                SET ended_at = clock_timestamp(),
                    end_reason = ?
                WHERE order_id = ?
                  AND ended_at IS NULL
                """,
                endReason,
                orderId);
    }

    public int cancelLiveDispatchJobs(UUID orderId) {
        return jdbcTemplate.update(
                """
                UPDATE dispatch_jobs
                SET status = 'CANCELLED',
                    claimed_at = NULL,
                    claim_expires_at = NULL,
                    claim_token = NULL,
                    updated_at = clock_timestamp()
                WHERE order_id = ?
                  AND status IN ('PENDING', 'PROCESSING')
                """,
                orderId);
    }

    private static Order mapOrder(ResultSet rs, int rowNum) throws SQLException {
        return new Order(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getLong("total"),
                rs.getString("currency"),
                rs.getString("payment_status"),
                rs.getObject("active_rider_id", UUID.class),
                rs.getDouble("delivery_latitude"),
                rs.getDouble("delivery_longitude"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")),
                toInstant(rs.getTimestamp("accepted_at")),
                toInstant(rs.getTimestamp("ready_at")),
                toInstant(rs.getTimestamp("picked_up_at")),
                toInstant(rs.getTimestamp("delivered_at")),
                toInstant(rs.getTimestamp("cancelled_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }
}
