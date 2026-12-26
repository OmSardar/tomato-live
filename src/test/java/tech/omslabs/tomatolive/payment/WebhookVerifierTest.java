package tech.omslabs.tomatolive.payment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class WebhookVerifierTest {

    private static final String TEST_SECRET = "whsec_aiopen_r2_test";
    private static final long FIXED_EPOCH = 1798099200L;
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH), ZoneOffset.UTC);

    // Independently generated deterministic test vector (verified in Phase 09 docs/algorithms/05-payment-verification.md)
    private static final String VECTOR_BODY =
            "{\"id\":\"evt_payment_001\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":35000}}";
    private static final String VECTOR_SIG =
            "ab0e68cf4b0aca94f2aab35c2f5b48b024c42cfa43519c33b3e6e450709eca1d";
    private static final String VECTOR_SIG_PLUS_1S =
            "69566c7ce37ec2e23e225e589762eb4cef9d494f57cd1c374ef1e26bf772cb59";
    private static final String VECTOR_TAMPERED_BODY =
            "{\"id\":\"evt_payment_001\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":100}}";
    private static final String VECTOR_TAMPERED_SIG =
            "1abb23ba7aa1437a6c4a3c10494ff27f0e1cd16badedbd789aff2420ced3d6a1";

    private static String computeExpectedHex(String secret, String rawTimestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((rawTimestamp + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static String signHeader(String secret, long ts, byte[] body) {
        String rawTs = Long.toString(ts);
        return "t=" + rawTs + ",v1=" + computeExpectedHex(secret, rawTs, body);
    }

    private WebhookVerifier newVerifier() {
        return new WebhookVerifier(TEST_SECRET, 300L, FIXED_CLOCK);
    }

    @Test
    void verifiesIndependentDeterministicTestVectorAndRejectsTampering() {
        WebhookVerifier verifier = newVerifier();
        byte[] bodyBytes = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);

        assertDoesNotThrow(() -> verifier.verify(bodyBytes, "t=1798099200,v1=" + VECTOR_SIG));

        // Uppercase hex accepted when digest matches
        assertDoesNotThrow(() -> verifier.verify(bodyBytes, "t=1798099200,v1=" + VECTOR_SIG.toUpperCase()));

        // Independent +1s timestamp vector
        assertDoesNotThrow(() -> verifier.verify(bodyBytes, "t=1798099201,v1=" + VECTOR_SIG_PLUS_1S));

        // Independent tampered body vector must fail against original sig, pass against tampered sig
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                () -> verifier.verify(VECTOR_TAMPERED_BODY.getBytes(StandardCharsets.UTF_8), "t=1798099200,v1=" + VECTOR_SIG));
        assertDoesNotThrow(() -> verifier.verify(
                VECTOR_TAMPERED_BODY.getBytes(StandardCharsets.UTF_8), "t=1798099200,v1=" + VECTOR_TAMPERED_SIG));
    }

    @Test
    void verifiesUnicodeBodyAndRejectsModifiedWhitespace() {
        WebhookVerifier verifier = newVerifier();
        byte[] unicodeBody = "{\"id\":\"evt_चाय_01\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":55000}}"
                .getBytes(StandardCharsets.UTF_8);
        String header = signHeader(TEST_SECRET, FIXED_EPOCH, unicodeBody);
        assertDoesNotThrow(() -> verifier.verify(unicodeBody, header));

        byte[] whitespaceModified = "{\"id\":\"evt_चाय_01\", \"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":55000}}"
                .getBytes(StandardCharsets.UTF_8);
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", () -> verifier.verify(whitespaceModified, header));
    }

    @Test
    void rejectsMissingMalformedDuplicateInvalidHexAndWrongLengthSignatures() {
        WebhookVerifier verifier = newVerifier();
        byte[] body = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);

        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", () -> verifier.verify(body, null));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", () -> verifier.verify(body, "   "));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", () -> verifier.verify(body, "t=1798099200"));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", () -> verifier.verify(body, "v1=" + VECTOR_SIG));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                () -> verifier.verify(body, "t=1798099200,t=1798099200,v1=" + VECTOR_SIG));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                () -> verifier.verify(body, "t=1798099200,v1=" + VECTOR_SIG + ",v1=" + VECTOR_SIG));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                () -> verifier.verify(body, "t=1798099200,v1=" + "z".repeat(64)));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                () -> verifier.verify(body, "t=1798099200,v1=abcd"));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                () -> verifier.verify(body, "t=notanumber,v1=" + VECTOR_SIG));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                () -> verifier.verify(body, "t=99999999999999999999999999,v1=" + VECTOR_SIG));
        assertPaymentError(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                () -> verifier.verify(body, signHeader("wrong_secret", FIXED_EPOCH, body)));
    }

    @Test
    void enforcesTimestampToleranceBoundariesAndRejectsOverflow() {
        WebhookVerifier verifier = newVerifier();
        byte[] body = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);

        // Accepted: 0, -299, -300, +300
        for (long delta : new long[]{0L, -299L, -300L, 300L}) {
            assertDoesNotThrow(() -> verifier.verify(body, signHeader(TEST_SECRET, FIXED_EPOCH + delta, body)));
        }

        // Rejected: -301, +301, extreme future timestamp
        for (long delta : new long[]{-301L, 301L}) {
            assertPaymentError(HttpStatus.UNAUTHORIZED, "STALE_WEBHOOK",
                    () -> verifier.verify(body, signHeader(TEST_SECRET, FIXED_EPOCH + delta, body)));
        }
        assertPaymentError(HttpStatus.UNAUTHORIZED, "STALE_WEBHOOK",
                () -> verifier.verify(body, signHeader(TEST_SECRET, 999_999_999_999_999_999L, body)));
    }

    @Test
    void failsFastOnInvalidConfiguration() {
        assertThrows(IllegalStateException.class, () -> new WebhookVerifier(null, 300L, FIXED_CLOCK));
        assertThrows(IllegalStateException.class, () -> new WebhookVerifier("   ", 300L, FIXED_CLOCK));
        assertThrows(IllegalStateException.class, () -> new WebhookVerifier(TEST_SECRET, -1L, FIXED_CLOCK));
        assertThrows(IllegalStateException.class, () -> new WebhookVerifier(TEST_SECRET, 300L, null));
    }

    @Test
    void parsesValidEventAndRejectsMalformedInvalidOrCoercedPayloads() {
        byte[] raw = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);
        PaymentEvent parsed = PaymentEvent.parse(raw);
        assertEquals("evt_payment_001", parsed.id());
        assertEquals(UUID.fromString("66666666-6666-4666-8666-666666666666"), parsed.orderId());
        assertEquals(35000L, parsed.amount());
        assertEquals(64, parsed.hash().length());

        String[] badPayloads = {
                "",
                "{not-json",
                "[]",
                "{\"id\":\"\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":100}}",
                "{\"id\":\"e1\",\"type\":\"payment.failed\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":100}}",
                "{\"id\":\"e1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"not-a-uuid\",\"amount\":100}}",
                "{\"id\":\"e1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":100.5}}",
                "{\"id\":\"e1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":100.0}}",
                "{\"id\":\"e1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":\"100\"}}",
                "{\"id\":\"e1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":0}}",
                "{\"id\":\"e1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":-5}}",
                "{\"id\":\"e1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":999999999999999999999999}}",
                "{\"id\":\"e1\",\"id\":\"e2\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"66666666-6666-4666-8666-666666666666\",\"amount\":100}}",
                VECTOR_BODY + " {\"extra\":true}"
        };

        for (String payload : badPayloads) {
            assertPaymentError(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    () -> PaymentEvent.parse(payload.getBytes(StandardCharsets.UTF_8)));
        }
    }

    private static void assertPaymentError(HttpStatus expectedStatus, String expectedCode, Runnable action) {
        PaymentException ex = assertThrows(PaymentException.class, action::run);
        assertEquals(expectedStatus, ex.getStatus());
        assertEquals(expectedCode, ex.getCode());
    }
}
