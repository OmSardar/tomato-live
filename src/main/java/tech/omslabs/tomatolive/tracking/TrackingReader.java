package tech.omslabs.tomatolive.tracking;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.omslabs.tomatolive.order.OrderErrors;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Position;

/**
 * Combines authoritative PostgreSQL order/assignment state with fresh Redis rider locations
 * and dynamic ETA calculation. Safe to reuse from Phase 17 AI customer support without SSE.
 *
 * No DB connection is held open during SSE streaming; Redis outages propagate rather than
 * masquerading as rider offline state.
 */
@Service
public class TrackingReader {

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TrackingLocation(
            double lat,
            double lng,
            @JsonProperty("updated_at") Instant updatedAt
    ) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TrackingSnapshot(
            @JsonProperty("order_id") UUID orderId,
            OrderStatus status,
            @JsonProperty("rider_id") UUID riderId,
            @JsonProperty("rider_online") Boolean riderOnline,
            TrackingLocation location,
            @JsonProperty("eta_seconds") Long etaSeconds
    ) {
        public boolean isTerminal() {
            return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
        }
    }

    public record TrackedOrder(UUID customerId, TrackingSnapshot snapshot) {
    }

    private record OrderRow(
            UUID orderId,
            UUID customerId,
            boolean customerEnabled,
            OrderStatus status,
            UUID activeRiderId,
            double restaurantLat,
            double restaurantLng,
            double deliveryLat,
            double deliveryLng
    ) {
        boolean isTerminal() {
            return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
        }
    }

    private static final String BATCH_QUERY_SQL =
            """
            SELECT o.id AS order_id,
                   o.customer_id,
                   cu.enabled AS customer_enabled,
                   o.status,
                   a.rider_id AS active_rider_id,
                   r.latitude AS rest_lat,
                   r.longitude AS rest_lng,
                   o.delivery_latitude AS del_lat,
                   o.delivery_longitude AS del_lng
            FROM orders o
            JOIN customers c ON c.id = o.customer_id
            JOIN users cu ON cu.id = c.user_id
            JOIN restaurants r ON r.id = o.restaurant_id
            LEFT JOIN delivery_assignments a
              ON a.order_id = o.id AND a.ended_at IS NULL
            WHERE o.id IN (:ids)
            """;

    private final NamedParameterJdbcTemplate namedJdbcTemplate;
    private final RiderLocationStore locationStore;
    private final EtaCalculator etaCalculator;
    private final int sqlBatchSize;

    public TrackingReader(
            NamedParameterJdbcTemplate namedJdbcTemplate,
            RiderLocationStore locationStore,
            EtaCalculator etaCalculator,
            @Value("${tomato.tracking.sql-batch-size:200}") int sqlBatchSize) {
        if (sqlBatchSize <= 0) {
            throw new IllegalStateException("sql-batch-size must be positive.");
        }
        this.namedJdbcTemplate = namedJdbcTemplate;
        this.locationStore = locationStore;
        this.etaCalculator = etaCalculator;
        this.sqlBatchSize = sqlBatchSize;
    }

    public TrackingSnapshot loadForCustomer(UUID orderId, UUID customerId) {
        TrackedOrder tracked = loadOrderRow(orderId)
                .map(row -> {
                    if (!row.customerId().equals(customerId) || !row.customerEnabled()) {
                        throw OrderErrors.accessDenied();
                    }
                    Map<UUID, Optional<Position>> positions = loadRiderPositions(List.of(row));
                    return buildTrackedOrder(row, positions);
                })
                .orElseThrow(OrderErrors::orderNotFound);
        return tracked.snapshot();
    }

    public Map<UUID, TrackedOrder> loadBatch(Collection<UUID> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return Map.of();
        }
        List<UUID> uniqueIds = new ArrayList<>(new LinkedHashSet<>(orderIds));
        List<OrderRow> rows = fetchOrderRows(uniqueIds);
        if (rows.isEmpty()) {
            return Map.of();
        }
        // Per-refresh-cycle map prevents duplicate Redis reads for shared riders without caching across cycles.
        Map<UUID, Optional<Position>> positionsByRider = loadRiderPositions(rows);
        Map<UUID, TrackedOrder> result = new HashMap<>(rows.size());
        for (OrderRow row : rows) {
            if (row.customerEnabled()) {
                result.put(row.orderId(), buildTrackedOrder(row, positionsByRider));
            }
        }
        return result;
    }

    @Transactional(readOnly = true)
    protected Optional<OrderRow> loadOrderRow(UUID orderId) {
        List<OrderRow> rows = namedJdbcTemplate.query(
                BATCH_QUERY_SQL,
                Map.of("ids", List.of(orderId)),
                TrackingReader::mapOrderRow);
        return rows.stream().findFirst();
    }

    @Transactional(readOnly = true)
    protected List<OrderRow> fetchOrderRows(List<UUID> uniqueIds) {
        List<OrderRow> allRows = new ArrayList<>(uniqueIds.size());
        for (int start = 0; start < uniqueIds.size(); start += sqlBatchSize) {
            int end = Math.min(start + sqlBatchSize, uniqueIds.size());
            List<UUID> batch = uniqueIds.subList(start, end);
            allRows.addAll(namedJdbcTemplate.query(
                    BATCH_QUERY_SQL,
                    Map.of("ids", batch),
                    TrackingReader::mapOrderRow));
        }
        return allRows;
    }

    private Map<UUID, Optional<Position>> loadRiderPositions(List<OrderRow> rows) {
        Map<UUID, Optional<Position>> positions = new HashMap<>();
        for (OrderRow row : rows) {
            if (!row.isTerminal() && row.activeRiderId() != null) {
                positions.computeIfAbsent(row.activeRiderId(), locationStore::current);
            }
        }
        return positions;
    }

    private TrackedOrder buildTrackedOrder(OrderRow row, Map<UUID, Optional<Position>> positionsByRider) {
        if (row.isTerminal()) {
            Long eta = etaCalculator.estimateSeconds(
                    row.status(), false, null,
                    row.restaurantLat(), row.restaurantLng(), row.deliveryLat(), row.deliveryLng());
            return new TrackedOrder(
                    row.customerId(),
                    new TrackingSnapshot(row.orderId(), row.status(), null, null, null, eta));
        }

        UUID riderId = row.activeRiderId();
        if (riderId == null) {
            return new TrackedOrder(
                    row.customerId(),
                    new TrackingSnapshot(row.orderId(), row.status(), null, null, null, null));
        }

        Optional<Position> posOpt = positionsByRider.getOrDefault(riderId, Optional.empty());
        boolean online = posOpt.isPresent();
        Position pos = posOpt.orElse(null);
        TrackingLocation location = pos != null
                ? new TrackingLocation(pos.lat(), pos.lng(), pos.updatedAt())
                : null;
        Long eta = etaCalculator.estimateSeconds(
                row.status(), true, pos,
                row.restaurantLat(), row.restaurantLng(), row.deliveryLat(), row.deliveryLng());

        return new TrackedOrder(
                row.customerId(),
                new TrackingSnapshot(row.orderId(), row.status(), riderId, online, location, eta));
    }

    private static OrderRow mapOrderRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new OrderRow(
                rs.getObject("order_id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getBoolean("customer_enabled"),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getObject("active_rider_id", UUID.class),
                rs.getDouble("rest_lat"),
                rs.getDouble("rest_lng"),
                rs.getDouble("del_lat"),
                rs.getDouble("del_lng"));
    }
}
