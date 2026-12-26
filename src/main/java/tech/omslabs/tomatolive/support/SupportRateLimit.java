package tech.omslabs.tomatolive.support;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Bonus Redis-backed per-customer fixed-window rate limiter protecting ONLY POST /api/support/ask.
 *
 * Key design:
 *   tomato:support:limit:v1:<customerId>
 *   - Scoped to verified JWT actor_id (never request body/params, never raw JWTs or PII).
 *   - Isolated from riders:geo / riders:last_seen keys.
 *   - Atomic Lua execution guarantees INCR + PEXPIRE + PTTL run without interleaving and repairs
 *     any key missing a TTL (PTTL == -1) without resetting TTL during normal fixed-window requests.
 *
 * Failure policy (deliberate fail-open):
 *   If Redis is unavailable, logs a sanitized warning and allows the request to proceed so
 *   mandatory support remains reachable; GeminiRouter's Semaphore(8) and 2s/4s timeouts remain active.
 *   Per-customer rate limiting is NOT enforced while Redis is down.
 */
@Component
public class SupportRateLimit {

    public static final String KEY_PREFIX = "tomato:support:limit:v1:";
    private static final Logger log = LoggerFactory.getLogger(SupportRateLimit.class);

    static final DefaultRedisScript<Long> FIXED_WINDOW_SCRIPT = new DefaultRedisScript<>(
            """
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
            elseif redis.call('PTTL', KEYS[1]) == -1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            if n <= tonumber(ARGV[1]) then
                return 0
            end
            return math.max(1, redis.call('PTTL', KEYS[1]))
            """,
            Long.class);

    public static class RateLimitedException extends RuntimeException {
        private final long retryAfterSeconds;

        public RateLimitedException(long retryAfterSeconds) {
            super("Support request limit reached. Retry later.");
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    private final StringRedisTemplate redisTemplate;
    private final boolean enabled;
    private final int maxRequests;
    private final long windowMillis;

    public SupportRateLimit(
            StringRedisTemplate redisTemplate,
            @Value("${tomato.support.rate-limit.enabled:true}") boolean enabled,
            @Value("${tomato.support.rate-limit.max-requests:10}") int maxRequests,
            @Value("${tomato.support.rate-limit.window:30s}") Duration window) {
        if (maxRequests <= 0) {
            throw new IllegalStateException("tomato.support.rate-limit.max-requests must be positive.");
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalStateException("tomato.support.rate-limit.window must be positive.");
        }
        this.redisTemplate = redisTemplate;
        this.enabled = enabled;
        this.maxRequests = maxRequests;
        this.windowMillis = window.toMillis();
    }

    public void enforce(UUID customerId) {
        if (!enabled) {
            return;
        }
        if (customerId == null) {
            throw new IllegalArgumentException("Authenticated customer ID is required for rate limiting.");
        }
        String key = KEY_PREFIX + customerId;
        final Long remainingMs;
        try {
            remainingMs = redisTemplate.execute(
                    FIXED_WINDOW_SCRIPT,
                    List.of(key),
                    Integer.toString(maxRequests),
                    Long.toString(windowMillis));
        } catch (DataAccessException ex) {
            // Deliberate fail-open: preserve support availability while Gemini semaphore/timeouts still guard provider.
            log.warn("Support rate limiter unavailable (fail-open active): type={}", ex.getClass().getSimpleName());
            return;
        }

        if (remainingMs != null && remainingMs > 0L) {
            long retryAfterSeconds = Math.max(1L, (remainingMs + 999L) / 1000L);
            throw new RateLimitedException(retryAfterSeconds);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getMaxRequests() {
        return maxRequests;
    }

    public long getWindowMillis() {
        return windowMillis;
    }
}
