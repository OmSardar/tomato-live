package tech.omslabs.tomatolive.support;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import tech.omslabs.tomatolive.support.SupportRateLimit.RateLimitedException;

class SupportRateLimitTest {

    @Test
    void validatesConfigurationAndDisabledModeSkipsRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        assertThrows(IllegalStateException.class, () -> new SupportRateLimit(redis, true, 0, Duration.ofSeconds(30)));
        assertThrows(IllegalStateException.class, () -> new SupportRateLimit(redis, true, 10, Duration.ZERO));

        SupportRateLimit disabled = new SupportRateLimit(redis, false, 10, Duration.ofSeconds(30));
        assertDoesNotThrow(() -> disabled.enforce(UUID.randomUUID()));
        verifyNoInteractions(redis);
    }

    @Test
    void enforcesNamespacedKeyAtomicLuaScriptAndCeilingRetryAfter() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        SupportRateLimit limiter = new SupportRateLimit(redis, true, 10, Duration.ofSeconds(30));
        UUID customerId = UUID.randomUUID();
        String expectedKey = SupportRateLimit.KEY_PREFIX + customerId;

        when(redis.execute(eq(SupportRateLimit.FIXED_WINDOW_SCRIPT), eq(List.of(expectedKey)), eq("10"), eq("30000")))
                .thenReturn(0L, 1L, 1001L, 30000L);

        // Admitted
        assertDoesNotThrow(() -> limiter.enforce(customerId));

        // Rejected with upward ceiling rounding to whole seconds
        assertEquals(1L, assertThrows(RateLimitedException.class, () -> limiter.enforce(customerId)).getRetryAfterSeconds());
        assertEquals(2L, assertThrows(RateLimitedException.class, () -> limiter.enforce(customerId)).getRetryAfterSeconds());
        assertEquals(30L, assertThrows(RateLimitedException.class, () -> limiter.enforce(customerId)).getRetryAfterSeconds());

        verify(redis, org.mockito.Mockito.times(4))
                .execute(eq(SupportRateLimit.FIXED_WINDOW_SCRIPT), eq(List.of(expectedKey)), eq("10"), eq("30000"));

        String lua = SupportRateLimit.FIXED_WINDOW_SCRIPT.getScriptAsString();
        assertTrue(lua.contains("INCR") && lua.contains("PEXPIRE") && lua.contains("PTTL") && lua.contains("== -1"));
    }

    @Test
    void failsOpenDeliberatelyWhenRedisIsUnavailable() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        SupportRateLimit limiter = new SupportRateLimit(redis, true, 10, Duration.ofSeconds(30));
        when(redis.execute(eq(SupportRateLimit.FIXED_WINDOW_SCRIPT), anyList(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("redis down"));

        assertDoesNotThrow(() -> limiter.enforce(UUID.randomUUID()));
    }
}
