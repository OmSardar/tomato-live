package tech.omslabs.tomatolive.order;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tools.jackson.databind.ObjectMapper;

/**
 * Customer-scoped atomic idempotency claim and original-response replay service.
 * Relies on PostgreSQL UNIQUE (customer_id, idempotency_key) and V2 DEFERRABLE INITIALLY DEFERRED FK.
 * Note: Canonical request fingerprinting differs from Phase 13 raw-body HMAC-SHA256 webhook verification.
 */
@Service
public class IdempotencyService {

    public static final int MAX_KEY_LENGTH = 255;

    public sealed interface ClaimResult permits Claimed, Replay {
    }

    public record Claimed() implements ClaimResult {
    }

    public record Replay(int status, OrderResponse response) implements ClaimResult {
    }

    private record StoredRecord(String requestHash, String responseBody, Integer responseStatus) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public IdempotencyService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public static String validateKey(String rawKey) {
        if (rawKey == null) {
            throw OrderErrors.idempotencyKeyRequired("Idempotency-Key header is required.");
        }
        String trimmed = rawKey.trim();
        if (trimmed.isEmpty()) {
            throw OrderErrors.idempotencyKeyRequired("Idempotency-Key header must not be blank.");
        }
        if (trimmed.length() > MAX_KEY_LENGTH) {
            throw OrderErrors.idempotencyKeyRequired("Idempotency-Key header must be at most 255 characters.");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw OrderErrors.idempotencyKeyRequired("Idempotency-Key header contains invalid control characters.");
            }
        }
        return trimmed;
    }

    /**
     * Produces a deterministic SHA-256 hex digest from the validated canonical business request.
     * Length-prefixed encoding prevents delimiter collisions while preserving meaningful item array order.
     */
    public static String computeFingerprint(CreateOrderRequest request) {
        if (request == null || request.restaurantId() == null || request.items() == null || request.deliveryLocation() == null) {
            throw OrderErrors.validationError("Invalid order request.");
        }
        StringBuilder canonical = new StringBuilder();
        appendToken(canonical, request.restaurantId().toString().toLowerCase(Locale.ROOT));
        DeliveryLocation loc = request.deliveryLocation();
        appendToken(canonical, normalizeCoordinate(loc.lat()));
        appendToken(canonical, normalizeCoordinate(loc.lng()));
        appendToken(canonical, Integer.toString(request.items().size()));
        for (OrderItemRequest item : request.items()) {
            if (item == null || item.name() == null || item.quantity() == null || item.unitPrice() == null) {
                throw OrderErrors.validationError("Invalid order item.");
            }
            appendToken(canonical, item.name().trim());
            appendToken(canonical, Integer.toString(item.quantity()));
            appendToken(canonical, Long.toString(item.unitPrice()));
        }
        return sha256Hex(canonical.toString());
    }

    public ClaimResult claimOrReplay(
            UUID customerId,
            String idempotencyKey,
            String requestHash,
            UUID proposedOrderId) {
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO idempotency_records (customer_id, idempotency_key, request_hash, order_id)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                """,
                customerId,
                idempotencyKey,
                requestHash,
                proposedOrderId);
        if (inserted == 1) {
            return new Claimed();
        }

        List<StoredRecord> existingRows = jdbcTemplate.query(
                """
                SELECT request_hash, response_body::text AS response_body, response_status
                FROM idempotency_records
                WHERE customer_id = ? AND idempotency_key = ?
                """,
                (rs, rowNum) -> new StoredRecord(
                        rs.getString("request_hash"),
                        rs.getString("response_body"),
                        (Integer) rs.getObject("response_status")),
                customerId,
                idempotencyKey);

        if (existingRows.isEmpty()) {
            throw OrderErrors.idempotencyConflict();
        }

        StoredRecord existing = existingRows.getFirst();
        boolean hashMatches = MessageDigest.isEqual(
                existing.requestHash().getBytes(StandardCharsets.UTF_8),
                requestHash.getBytes(StandardCharsets.UTF_8));
        if (!hashMatches) {
            throw OrderErrors.idempotencyConflict();
        }
        if (existing.responseBody() == null || existing.responseStatus() == null) {
            throw new IllegalStateException("Incomplete committed idempotency record encountered.");
        }

        OrderResponse replayBody = objectMapper.readValue(existing.responseBody(), OrderResponse.class);
        return new Replay(existing.responseStatus(), replayBody);
    }

    public void storeResponse(UUID customerId, String idempotencyKey, int status, OrderResponse response) {
        String json = objectMapper.writeValueAsString(response);
        int updated = jdbcTemplate.update(
                """
                UPDATE idempotency_records
                SET response_body = CAST(? AS jsonb),
                    response_status = ?
                WHERE customer_id = ?
                  AND idempotency_key = ?
                """,
                json,
                status,
                customerId,
                idempotencyKey);
        if (updated != 1) {
            throw new IllegalStateException("Failed to persist idempotency response.");
        }
    }

    private static void appendToken(StringBuilder sb, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        sb.append(bytes.length).append(':').append(value).append(';');
    }

    private static String normalizeCoordinate(Double value) {
        if (value == null || !Double.isFinite(value)) {
            throw OrderErrors.validationError("Coordinates must be finite numbers.");
        }
        double clean = value == 0.0d ? 0.0d : value;
        return BigDecimal.valueOf(clean).stripTrailingZeros().toPlainString();
    }

    private static String sha256Hex(String payload) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
