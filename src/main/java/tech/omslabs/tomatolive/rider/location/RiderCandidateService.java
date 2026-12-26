package tech.omslabs.tomatolive.rider.location;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Candidate;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.SearchResult;

/**
 * Advisory nearest-eligible-rider discovery combining Redis GEO online candidates with batched
 * PostgreSQL availability checks.
 *
 * Soft reservation rule:
 *   active_orders + unexpired PENDING delivery_offers < capacity
 * Discovery does NOT reserve capacity, create offers, or mutate riders.active_orders.
 * Assignment transactions must independently revalidate eligibility and actual capacity under lock.
 */
@Service
public class RiderCandidateService {

    private static final String ELIGIBLE_RIDERS_SQL =
            """
            SELECT r.id
            FROM riders r
            JOIN users u
                ON u.id = r.user_id
            LEFT JOIN (
                SELECT rider_id, COUNT(*) AS pending_offers
                FROM delivery_offers
                WHERE status = 'PENDING'
                  AND expires_at > clock_timestamp()
                  AND rider_id IN (:ids)
                GROUP BY rider_id
            ) po ON po.rider_id = r.id
            WHERE r.id IN (:ids)
              AND r.enabled = TRUE
              AND u.enabled = TRUE
              AND (r.active_orders + COALESCE(po.pending_offers, 0)) < r.capacity
            """;

    private final RiderLocationStore locationStore;
    private final NamedParameterJdbcTemplate namedJdbcTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final int availabilityBatchSize;

    public RiderCandidateService(
            RiderLocationStore locationStore,
            NamedParameterJdbcTemplate namedJdbcTemplate,
            JdbcTemplate jdbcTemplate,
            @Value("${tomato.rider.availability-batch-size:250}") int availabilityBatchSize) {
        if (availabilityBatchSize <= 0) {
            throw new IllegalStateException("availability-batch-size must be positive.");
        }
        this.locationStore = locationStore;
        this.namedJdbcTemplate = namedJdbcTemplate;
        this.jdbcTemplate = jdbcTemplate;
        this.availabilityBatchSize = availabilityBatchSize;
    }

    public Optional<Candidate> nearest(double restaurantLat, double restaurantLng, Set<UUID> skipped) {
        return nearestEligible(restaurantLat, restaurantLng, skipped);
    }

    public Optional<Candidate> nearestEligible(double restaurantLat, double restaurantLng, Set<UUID> skipped) {
        Set<UUID> excluded = skipped != null ? skipped : Set.of();
        Set<UUID> checkedIds = new HashSet<>();
        int limit = locationStore.getMaxSearchResults();
        int radiusMeters = locationStore.getDefaultRadiusMeters();

        while (true) {
            SearchResult search = locationStore.nearbyBounded(restaurantLat, restaurantLng, radiusMeters, limit);
            List<Candidate> onlineCandidates = search.candidates();
            List<Candidate> filtered = new ArrayList<>(onlineCandidates.size());
            for (Candidate candidate : onlineCandidates) {
                if (!excluded.contains(candidate.riderId()) && checkedIds.add(candidate.riderId())) {
                    filtered.add(candidate);
                }
            }

            // Preserve ascending distance ordering across batched PostgreSQL lookups with early return.
            for (int start = 0; start < filtered.size(); start += availabilityBatchSize) {
                int end = Math.min(start + availabilityBatchSize, filtered.size());
                List<Candidate> batch = filtered.subList(start, end);
                List<UUID> ids = batch.stream().map(Candidate::riderId).toList();
                Set<UUID> eligibleIds = findEligibleRiderIds(ids);
                for (Candidate candidate : batch) {
                    if (eligibleIds.contains(candidate.riderId())) {
                        return Optional.of(candidate);
                    }
                }
            }

            if (search.truncated() && limit < RiderLocationStore.HARD_MAX_SEARCH_RESULTS) {
                limit = Math.min(limit * 5, RiderLocationStore.HARD_MAX_SEARCH_RESULTS);
                continue;
            }
            return Optional.empty();
        }
    }

    public Set<UUID> loadPreviouslyOfferedRiderIds(UUID orderId) {
        List<UUID> rows = jdbcTemplate.query(
                "SELECT DISTINCT rider_id FROM delivery_offers WHERE order_id = ?",
                (rs, rowNum) -> rs.getObject("rider_id", UUID.class),
                orderId);
        return new HashSet<>(rows);
    }

    public Set<UUID> loadRecentlyExpiredRiderIds(UUID orderId, Duration cooldown) {
        if (cooldown == null || cooldown.isZero() || cooldown.isNegative()) {
            return Set.of();
        }
        double cooldownSeconds = cooldown.toMillis() / 1000.0;
        List<UUID> rows = jdbcTemplate.query(
                """
                SELECT rider_id
                FROM delivery_offers
                WHERE order_id = ?
                GROUP BY rider_id
                HAVING MAX(expires_at) > clock_timestamp() - make_interval(secs => ?)
                """,
                (rs, rowNum) -> rs.getObject("rider_id", UUID.class),
                orderId,
                cooldownSeconds);
        return new HashSet<>(rows);
    }

    private Set<UUID> findEligibleRiderIds(List<UUID> ids) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        List<UUID> rows = namedJdbcTemplate.query(
                ELIGIBLE_RIDERS_SQL,
                Map.of("ids", ids),
                (rs, rowNum) -> rs.getObject("id", UUID.class));
        return new HashSet<>(rows);
    }
}
