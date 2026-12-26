package tech.omslabs.tomatolive.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional payment webhook processor enforcing:
 *   1. Durable PostgreSQL replay deduplication via payment_events PK (provider, event_id).
 *   2. Global lock order compatible with OrderService (orders -> payments).
 *   3. Amount verification against authoritative orders/payments totals.
 *   4. Conditional payment transition (PENDING/FAILED -> SUCCEEDED) without mutating orders.status.
 *
 * Selected replay policy (aligned with Phase 08 docs/api/03-webhook-specification.md & Postman folders 01-02):
 *   - Identical replay (same provider, event_id, order_id, payload_hash): 200 OK idempotent ack (zero side effects).
 *   - Conflicting reuse (different order_id or payload_hash): 409 DUPLICATE_PAYMENT_EVENT.
 *   - Different event_id for an already-SUCCEEDED order: 200 OK no-op audit row (paid_at untouched).
 */
@Service
public class PaymentService {

    public static final String PROVIDER = "mock-pay";
    private static final String PAYMENT_SUCCEEDED = "SUCCEEDED";

    public record WebhookResponse(
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("payment_status") String paymentStatus
    ) {
    }

    private record ExistingEvent(UUID orderId, String payloadHash) {
    }

    private record LockedOrder(String status, long total) {
    }

    private record LockedPayment(long amount, String status) {
    }

    private final JdbcTemplate jdbcTemplate;

    public PaymentService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WebhookResponse processVerifiedEvent(PaymentEvent event) {
        // 1. Non-locking fast check so previously committed replays keep their outcome even after order state changes.
        List<ExistingEvent> preExisting = findExistingEvent(event.id());
        if (!preExisting.isEmpty()) {
            return handleExistingEvent(preExisting.getFirst(), event);
        }

        // 2. Acquire global lock order step 1: orders FOR UPDATE.
        List<LockedOrder> orders = jdbcTemplate.query(
                "SELECT status, total FROM orders WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> new LockedOrder(rs.getString("status"), rs.getLong("total")),
                event.orderId());
        if (orders.isEmpty()) {
            throw PaymentErrors.orderNotFound();
        }
        LockedOrder order = orders.getFirst();

        // 3. Atomic event claim (prevents duplicate processing across concurrent requests and instances).
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO payment_events (provider, event_id, order_id, event_type, payload_hash)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (provider, event_id) DO NOTHING
                """,
                PROVIDER,
                event.id(),
                event.orderId(),
                PaymentEvent.SUPPORTED_EVENT_TYPE,
                event.hash());
        if (inserted == 0) {
            List<ExistingEvent> existing = findExistingEvent(event.id());
            if (existing.isEmpty()) {
                throw PaymentErrors.duplicatePaymentEvent();
            }
            return handleExistingEvent(existing.getFirst(), event);
        }

        // 4. Reject late payments on cancelled orders (rolls back event insert atomically).
        if ("CANCELLED".equals(order.status())) {
            throw PaymentErrors.orderClosedForPayment();
        }

        // 5. Lock payment row after order lock and validate authoritative amount.
        List<LockedPayment> payments = jdbcTemplate.query(
                "SELECT amount, status FROM payments WHERE order_id = ? FOR UPDATE",
                (rs, rowNum) -> new LockedPayment(rs.getLong("amount"), rs.getString("status")),
                event.orderId());
        if (payments.isEmpty()) {
            throw PaymentErrors.orderNotFound();
        }
        LockedPayment payment = payments.getFirst();

        if (order.total() != event.amount() || payment.amount() != event.amount()) {
            throw PaymentErrors.amountMismatch();
        }

        // Different event_id for an already-SUCCEEDED order: preserve paid_at & return 200 idempotently (Phase 08).
        if (PAYMENT_SUCCEEDED.equals(payment.status())) {
            return new WebhookResponse(event.orderId(), PAYMENT_SUCCEEDED);
        }

        // 6. Conditional state transition (PENDING/FAILED -> SUCCEEDED); never modifies orders.status or dispatch_jobs.
        int updated = jdbcTemplate.update(
                """
                UPDATE payments
                SET status = 'SUCCEEDED',
                    paid_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE order_id = ?
                  AND amount = ?
                  AND status IN ('PENDING', 'FAILED')
                """,
                event.orderId(),
                event.amount());
        if (updated != 1) {
            throw PaymentErrors.amountMismatch();
        }

        return new WebhookResponse(event.orderId(), PAYMENT_SUCCEEDED);
    }

    private List<ExistingEvent> findExistingEvent(String eventId) {
        return jdbcTemplate.query(
                """
                SELECT order_id, payload_hash
                FROM payment_events
                WHERE provider = ? AND event_id = ?
                """,
                (rs, rowNum) -> new ExistingEvent(
                        rs.getObject("order_id", UUID.class),
                        rs.getString("payload_hash")),
                PROVIDER,
                eventId);
    }

    private WebhookResponse handleExistingEvent(ExistingEvent existing, PaymentEvent incoming) {
        boolean sameOrder = existing.orderId().equals(incoming.orderId());
        boolean sameHash = MessageDigest.isEqual(
                existing.payloadHash().getBytes(StandardCharsets.UTF_8),
                incoming.hash().getBytes(StandardCharsets.UTF_8));
        if (!sameOrder || !sameHash) {
            throw PaymentErrors.duplicatePaymentEvent();
        }
        String currentStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE order_id = ?",
                String.class,
                existing.orderId());
        return new WebhookResponse(existing.orderId(), currentStatus);
    }
}
