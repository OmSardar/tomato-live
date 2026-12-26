package tech.omslabs.tomatolive.rider.location;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Ephemeral Redis GEO + heartbeat location store backed by atomic Lua scripts using Redis server TIME.
 *
 * Keys:
 *   - riders:geo       (GEO sorted set; member = rider profile UUID, coordinate order = longitude, latitude)
 *   - riders:last_seen (ZSET; member = rider profile UUID, score = trusted Redis epoch milliseconds)
 *
 * Important semantics:
 *   - Lua execution prevents command interleaving, but does NOT provide PostgreSQL-style automatic rollback.
 *   - Both keys assume compatible hash-slot placement (single Redis instance; Redis Cluster needs hash tags).
 *   - Redis connection errors propagate explicitly instead of pretending a rider is offline.
 */
@Component
public class RiderLocationStore {

    private static final Logger log = LoggerFactory.getLogger(RiderLocationStore.class);
    public static final int HARD_MAX_SEARCH_RESULTS = 10_000;
    public static final String RIDERS_GEO_KEY = "riders:geo";
    public static final String RIDERS_LAST_SEEN_KEY = "riders:last_seen";

    public record Candidate(UUID riderId, double meters) {
    }

    public record SearchResult(List<Candidate> candidates, boolean truncated) {
    }

    public record Position(double lat, double lng, Instant updatedAt) {
    }

    private static final List<String> LOCATION_KEYS = List.of(RIDERS_GEO_KEY, RIDERS_LAST_SEEN_KEY);

    static final DefaultRedisScript<Long> UPDATE_SCRIPT = new DefaultRedisScript<>(
            """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            redis.call('GEOADD', KEYS[1], ARGV[1], ARGV[2], ARGV[3])
            redis.call('ZADD', KEYS[2], now, ARGV[3])
            return now
            """,
            Long.class);

    static final DefaultRedisScript<List> CURRENT_SCRIPT = new DefaultRedisScript<>(
            """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local score = redis.call('ZSCORE', KEYS[2], ARGV[1])
            if not score then
                return nil
            end
            local ts = tonumber(score)
            local threshold = tonumber(ARGV[2])
            if not ts or ts > now or (now - ts) >= threshold then
                return nil
            end
            local pos = redis.call('GEOPOS', KEYS[1], ARGV[1])
            if not pos or not pos[1] then
                return nil
            end
            return { pos[1][2], pos[1][1], tostring(ts) }
            """,
            List.class);

    static final DefaultRedisScript<List> NEARBY_ONLINE_SCRIPT = new DefaultRedisScript<>(
            """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local threshold = tonumber(ARGV[4])
            local maxCount = tonumber(ARGV[5])
            local matches = redis.call('GEOSEARCH', KEYS[1], 'FROMLONLAT', ARGV[1], ARGV[2], 'BYRADIUS', ARGV[3], 'm', 'ASC', 'COUNT', maxCount, 'WITHDIST')
            local truncated = 0
            if #matches == maxCount then
                truncated = 1
            end
            local result = { tostring(truncated) }
            for i = 1, #matches do
                local member = matches[i][1]
                local dist = matches[i][2]
                local score = redis.call('ZSCORE', KEYS[2], member)
                if score then
                    local ts = tonumber(score)
                    if ts and ts <= now and (now - ts) < threshold then
                        result[#result + 1] = member
                        result[#result + 1] = dist
                    end
                end
            end
            return result
            """,
            List.class);

    static final DefaultRedisScript<Long> CLEANUP_SCRIPT = new DefaultRedisScript<>(
            """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local cutoff = now - tonumber(ARGV[1])
            local ids = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', cutoff, 'LIMIT', 0, tonumber(ARGV[2]))
            if #ids > 0 then
                redis.call('ZREM', KEYS[1], unpack(ids))
                redis.call('ZREM', KEYS[2], unpack(ids))
            end
            return #ids
            """,
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final long offlineThresholdMs;
    private final int defaultRadiusMeters;
    private final int cleanupBatchSize;
    private final int maxSearchResults;

    public RiderLocationStore(
            StringRedisTemplate redisTemplate,
            Duration offlineThreshold,
            int defaultRadiusMeters,
            int cleanupBatchSize) {
        this(redisTemplate, offlineThreshold, defaultRadiusMeters, cleanupBatchSize, 2000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RiderLocationStore(
            StringRedisTemplate redisTemplate,
            @Value("${tomato.rider.offline-threshold:60s}") Duration offlineThreshold,
            @Value("${tomato.dispatch.radius-meters:5000}") int defaultRadiusMeters,
            @Value("${tomato.rider.cleanup-batch-size:500}") int cleanupBatchSize,
            @Value("${tomato.dispatch.max-search-results:2000}") int maxSearchResults) {
        if (offlineThreshold == null || offlineThreshold.isZero() || offlineThreshold.isNegative()) {
            throw new IllegalStateException("offline-threshold must be positive.");
        }
        if (defaultRadiusMeters <= 0) {
            throw new IllegalStateException("radius-meters must be positive.");
        }
        if (cleanupBatchSize <= 0 || cleanupBatchSize > 1000) {
            throw new IllegalStateException("cleanup-batch-size must be between 1 and 1000.");
        }
        if (maxSearchResults <= 0 || maxSearchResults > 10_000) {
            throw new IllegalStateException("max-search-results must be between 1 and 10000.");
        }
        this.redisTemplate = redisTemplate;
        this.offlineThresholdMs = offlineThreshold.toMillis();
        this.defaultRadiusMeters = defaultRadiusMeters;
        this.cleanupBatchSize = cleanupBatchSize;
        this.maxSearchResults = maxSearchResults;
    }

    public Instant update(UUID riderId, LocationRequest point) {
        if (riderId == null || point == null) {
            throw new IllegalArgumentException("Rider ID and location point are required.");
        }
        validateCoordinates(point.lat(), point.lng());
        // Redis GEO argument order: longitude BEFORE latitude.
        Long updatedEpochMs = redisTemplate.execute(
                UPDATE_SCRIPT,
                LOCATION_KEYS,
                Double.toString(point.lng()),
                Double.toString(point.lat()),
                riderId.toString());
        if (updatedEpochMs == null || updatedEpochMs < 0L) {
            throw new IllegalStateException("Redis location update returned an invalid server timestamp.");
        }
        return Instant.ofEpochMilli(updatedEpochMs);
    }

    public Optional<Position> current(UUID riderId) {
        if (riderId == null) {
            return Optional.empty();
        }
        List<?> raw = redisTemplate.execute(
                CURRENT_SCRIPT,
                LOCATION_KEYS,
                riderId.toString(),
                Long.toString(offlineThresholdMs));
        if (raw == null || raw.size() != 3) {
            return Optional.empty();
        }
        try {
            double lat = Double.parseDouble(String.valueOf(raw.get(0)));
            double lng = Double.parseDouble(String.valueOf(raw.get(1)));
            long updatedMs = (long) Double.parseDouble(String.valueOf(raw.get(2)));
            if (!Double.isFinite(lat) || !Double.isFinite(lng) || updatedMs < 0L) {
                return Optional.empty();
            }
            return Optional.of(new Position(lat, lng, Instant.ofEpochMilli(updatedMs)));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    public List<Candidate> nearby(double lat, double lng) {
        return nearby(lat, lng, defaultRadiusMeters);
    }

    public List<Candidate> nearby(double lat, double lng, int radiusMeters) {
        int limit = maxSearchResults;
        while (true) {
            SearchResult res = nearbyBounded(lat, lng, radiusMeters, limit);
            // If the first capped slice contained only offline/stale members, expand up to HARD_MAX_SEARCH_RESULTS.
            if (res.truncated() && res.candidates().isEmpty() && limit < HARD_MAX_SEARCH_RESULTS) {
                limit = Math.min(limit * 5, HARD_MAX_SEARCH_RESULTS);
                continue;
            }
            if (res.truncated()) {
                log.warn("Redis GEOSEARCH hit cap count={} online_matches={}", limit, res.candidates().size());
            }
            return res.candidates();
        }
    }

    public SearchResult nearbyBounded(double lat, double lng, int radiusMeters, int maxCount) {
        validateCoordinates(lat, lng);
        if (radiusMeters <= 0) {
            throw new IllegalArgumentException("Search radius must be positive.");
        }
        if (maxCount <= 0 || maxCount > HARD_MAX_SEARCH_RESULTS) {
            throw new IllegalArgumentException("Search count must be between 1 and " + HARD_MAX_SEARCH_RESULTS + ".");
        }
        List<?> raw = redisTemplate.execute(
                NEARBY_ONLINE_SCRIPT,
                LOCATION_KEYS,
                Double.toString(lng),
                Double.toString(lat),
                Integer.toString(radiusMeters),
                Long.toString(offlineThresholdMs),
                Integer.toString(maxCount));
        if (raw == null || raw.isEmpty()) {
            return new SearchResult(List.of(), false);
        }
        boolean truncated = "1".equals(String.valueOf(raw.get(0)));
        List<Candidate> candidates = new ArrayList<>((raw.size() - 1) / 2);
        for (int i = 1; i + 1 < raw.size(); i += 2) {
            try {
                UUID riderId = UUID.fromString(String.valueOf(raw.get(i)));
                double meters = Double.parseDouble(String.valueOf(raw.get(i + 1)));
                if (Double.isFinite(meters) && meters >= 0.0) {
                    candidates.add(new Candidate(riderId, meters));
                }
            } catch (IllegalArgumentException ignored) {
                // Skip invalid non-UUID or malformed Redis members safely.
            }
        }
        // Preserve ascending distance ordering with deterministic UUID tie-breaking.
        candidates.sort(Comparator.comparingDouble(Candidate::meters).thenComparing(Candidate::riderId));
        return new SearchResult(List.copyOf(candidates), truncated);
    }

    public int getMaxSearchResults() {
        return maxSearchResults;
    }

    public long cleanup() {
        Long removed = redisTemplate.execute(
                CLEANUP_SCRIPT,
                LOCATION_KEYS,
                Long.toString(offlineThresholdMs),
                Integer.toString(cleanupBatchSize));
        return removed != null ? removed : 0L;
    }

    public long getOfflineThresholdMs() {
        return offlineThresholdMs;
    }

    public int getDefaultRadiusMeters() {
        return defaultRadiusMeters;
    }

    public static void validateCoordinates(Double lat, Double lng) {
        if (lat == null || lng == null || !Double.isFinite(lat) || !Double.isFinite(lng)) {
            throw new IllegalArgumentException("Coordinates must be finite numbers.");
        }
        if (lat < -LocationRequest.REDIS_GEO_MAX_LAT || lat > LocationRequest.REDIS_GEO_MAX_LAT) {
            throw new IllegalArgumentException("Latitude out of Redis GEO bounds.");
        }
        if (lng < -LocationRequest.MAX_LNG || lng > LocationRequest.MAX_LNG) {
            throw new IllegalArgumentException("Longitude out of valid bounds.");
        }
    }
}
