package tech.omslabs.tomatolive.dispatch;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Durable PostgreSQL-backed dispatch queue supporting at-least-once processing with
 * lease-based crash recovery and claim-token-fenced mutations.
 *
 * Uses FOR UPDATE SKIP LOCKED so multiple workers/instances claim disjoint jobs safely.
 * Claim transactions are short and commit BEFORE Redis discovery or offer creation begins.
 */
@Component
public class DispatchQueue {

    public record ClaimedJob(
            UUID jobId,
            UUID orderId,
            UUID claimToken,
            int attemptCount,
            Instant claimExpiresAt
    ) {
    }

    private static final String CLAIM_SQL =
            """
            WITH available_jobs AS (
                SELECT id
                FROM dispatch_jobs
                WHERE (status = 'PENDING' AND available_at <= clock_timestamp())
                   OR (status = 'PROCESSING' AND claim_expires_at <= clock_timestamp())
                ORDER BY available_at ASC, id ASC
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            UPDATE dispatch_jobs AS jobs
            SET status = 'PROCESSING',
                claimed_at = clock_timestamp(),
                claim_expires_at = clock_timestamp() + make_interval(secs => ?),
                claim_token = gen_random_uuid(),
                attempt_count = attempt_count + 1,
                updated_at = clock_timestamp()
            FROM available_jobs
            WHERE jobs.id = available_jobs.id
            RETURNING jobs.id, jobs.order_id, jobs.claim_token, jobs.attempt_count, jobs.claim_expires_at
            """;

    private static final String RESCHEDULE_AT_SQL =
            """
            UPDATE dispatch_jobs
            SET status = 'PENDING',
                available_at = ?,
                claimed_at = NULL,
                claim_expires_at = NULL,
                claim_token = NULL,
                last_error = ?,
                updated_at = clock_timestamp()
            WHERE id = ?
              AND status = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
            """;

    private static final String RESCHEDULE_DELAY_SQL =
            """
            UPDATE dispatch_jobs
            SET status = 'PENDING',
                available_at = clock_timestamp() + make_interval(secs => ?),
                claimed_at = NULL,
                claim_expires_at = NULL,
                claim_token = NULL,
                last_error = ?,
                updated_at = clock_timestamp()
            WHERE id = ?
              AND status = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
            """;

    private static final String COMPLETE_FENCED_SQL =
            """
            UPDATE dispatch_jobs
            SET status = 'COMPLETED',
                claimed_at = NULL,
                claim_expires_at = NULL,
                claim_token = NULL,
                last_error = NULL,
                updated_at = clock_timestamp()
            WHERE id = ?
              AND status = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
            """;

    private static final String CANCEL_FENCED_SQL =
            """
            UPDATE dispatch_jobs
            SET status = 'CANCELLED',
                claimed_at = NULL,
                claim_expires_at = NULL,
                claim_token = NULL,
                last_error = ?,
                updated_at = clock_timestamp()
            WHERE id = ?
              AND status = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
            """;

    private final JdbcTemplate jdbcTemplate;
    private final double leaseSeconds;
    private final long retryBaseDelayMs;
    private final long maxRetryDelayMs;

    public DispatchQueue(
            JdbcTemplate jdbcTemplate,
            @Value("${tomato.dispatch.claim-duration:15s}") Duration claimDuration,
            @Value("${tomato.dispatch.retry-base-delay:1s}") Duration retryBaseDelay,
            @Value("${tomato.dispatch.max-retry-delay:10s}") Duration maxRetryDelay) {
        if (claimDuration == null || claimDuration.isZero() || claimDuration.isNegative()) {
            throw new IllegalStateException("claim-duration must be positive.");
        }
        if (retryBaseDelay == null || retryBaseDelay.isZero() || retryBaseDelay.isNegative()) {
            throw new IllegalStateException("retry-base-delay must be positive.");
        }
        if (maxRetryDelay == null || maxRetryDelay.compareTo(retryBaseDelay) < 0) {
            throw new IllegalStateException("max-retry-delay must be >= retry-base-delay.");
        }
        this.jdbcTemplate = jdbcTemplate;
        this.leaseSeconds = claimDuration.toMillis() / 1000.0;
        this.retryBaseDelayMs = retryBaseDelay.toMillis();
        this.maxRetryDelayMs = maxRetryDelay.toMillis();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ClaimedJob> claimAvailableJobs(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbcTemplate.query(
                CLAIM_SQL,
                (rs, rowNum) -> new ClaimedJob(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("claim_token", UUID.class),
                        rs.getInt("attempt_count"),
                        rs.getTimestamp("claim_expires_at").toInstant()),
                limit,
                leaseSeconds);
    }

    public int rescheduleAtFenced(ClaimedJob job, Instant nextAvailableAt, String lastError) {
        return jdbcTemplate.update(
                RESCHEDULE_AT_SQL,
                Timestamp.from(nextAvailableAt),
                lastError,
                job.jobId(),
                job.claimToken());
    }

    public int rescheduleAfterDelayFenced(ClaimedJob job, long delayMs, String lastError) {
        double delaySeconds = Math.max(0.0, delayMs / 1000.0);
        return jdbcTemplate.update(
                RESCHEDULE_DELAY_SQL,
                delaySeconds,
                lastError,
                job.jobId(),
                job.claimToken());
    }

    public int completeFenced(ClaimedJob job) {
        return jdbcTemplate.update(COMPLETE_FENCED_SQL, job.jobId(), job.claimToken());
    }

    public int cancelFenced(ClaimedJob job, String lastError) {
        return jdbcTemplate.update(CANCEL_FENCED_SQL, lastError, job.jobId(), job.claimToken());
    }

    /**
     * Bounded exponential backoff (overflow-safe) for ordinary rider shortages or transient errors.
     */
    public long computeRetryDelayMs(int attemptCount) {
        int safeExp = Math.min(Math.max(attemptCount - 1, 0), 20);
        long delayMs;
        try {
            delayMs = Math.multiplyExact(retryBaseDelayMs, 1L << safeExp);
        } catch (ArithmeticException ex) {
            delayMs = maxRetryDelayMs;
        }
        return Math.min(delayMs, maxRetryDelayMs);
    }

    public long getRetryBaseDelayMs() {
        return retryBaseDelayMs;
    }
}
