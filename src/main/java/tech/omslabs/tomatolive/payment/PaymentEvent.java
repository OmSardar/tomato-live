package tech.omslabs.tomatolive.payment;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Validated internal representation of a verified payment webhook event.
 * Parses strictly after HMAC verification using a hardened Jackson 3 mapper that rejects
 * duplicate JSON fields, trailing tokens, and float-to-integer coercion.
 */
public record PaymentEvent(
        String id,
        UUID orderId,
        long amount,
        String hash
) {
    public static final String SUPPORTED_EVENT_TYPE = "payment.succeeded";
    public static final int MAX_BODY_BYTES = 65_536;
    public static final int MAX_EVENT_ID_LENGTH = 255;

    private static final JsonMapper STRICT_MAPPER = JsonMapper.builder(
            JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(16)
                            .maxStringLength(1024)
                            .maxNumberLength(32)
                            .build())
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build();

    public static PaymentEvent parse(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw PaymentErrors.invalidEvent("Payment webhook payload is required.");
        }
        if (rawBody.length > MAX_BODY_BYTES) {
            throw PaymentErrors.invalidEvent("Payment webhook payload exceeds maximum allowed size.");
        }

        final JsonNode root;
        try {
            root = STRICT_MAPPER.readTree(rawBody);
        } catch (JacksonException ex) {
            throw PaymentErrors.invalidEvent("Malformed payment webhook JSON payload.");
        }
        if (root == null || !root.isObject()) {
            throw PaymentErrors.invalidEvent("Payment webhook payload must be a JSON object.");
        }

        String id = requireNonBlankString(root, "id", MAX_EVENT_ID_LENGTH);
        String type = requireNonBlankString(root, "type", 100);
        if (!SUPPORTED_EVENT_TYPE.equals(type)) {
            throw PaymentErrors.invalidEvent("Unsupported payment event type.");
        }

        JsonNode data = root.get("data");
        if (data == null || !data.isObject()) {
            throw PaymentErrors.invalidEvent("Payment event data object is required.");
        }

        String orderIdRaw = requireNonBlankString(data, "order_id", 64);
        final UUID orderId;
        try {
            orderId = UUID.fromString(orderIdRaw);
        } catch (IllegalArgumentException ex) {
            throw PaymentErrors.invalidEvent("data.order_id must be a valid UUID.");
        }

        JsonNode amountNode = data.get("amount");
        if (amountNode == null || !amountNode.isIntegralNumber() || !amountNode.canConvertToLong()) {
            throw PaymentErrors.invalidEvent("data.amount must be a valid positive integer.");
        }
        long amount = amountNode.longValue();
        if (amount <= 0L) {
            throw PaymentErrors.invalidEvent("data.amount must be greater than zero.");
        }

        return new PaymentEvent(id, orderId, amount, sha256Hex(rawBody));
    }

    private static String requireNonBlankString(JsonNode parent, String field, int maxLength) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isString()) {
            throw PaymentErrors.invalidEvent(field + " must be a non-blank string.");
        }
        String value = node.stringValue();
        if (value == null || value.trim().isEmpty() || value.length() > maxLength) {
            throw PaymentErrors.invalidEvent(field + " must be a non-blank string within allowed length.");
        }
        String trimmed = value.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw PaymentErrors.invalidEvent(field + " must not contain control characters.");
            }
        }
        return trimmed;
    }

    static String sha256Hex(byte[] rawBody) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(rawBody));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
