package tech.omslabs.tomatolive.payment;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Verifies raw-body HMAC-SHA256 payment webhook signatures and timestamp tolerance.
 * Uses UTF-8 bytes of the shared webhook secret (distinct from Base64-encoded JWT_SECRET).
 * Never shares mutable Mac instances across threads and never logs secrets or expected signatures.
 */
@Component
public class WebhookVerifier {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int MAX_HEADER_LENGTH = 256;
    private static final int EXPECTED_MAC_BYTES = 32;
    private static final Pattern HEADER_PATTERN = Pattern.compile("^t=([0-9]{1,18}),v1=([0-9a-fA-F]{64})$");

    private final SecretKeySpec secretKey;
    private final long toleranceSeconds;
    private final Clock clock;

    public WebhookVerifier(
            @Value("${tomato.payment.webhook-secret:}") String secret,
            @Value("${tomato.payment.timestamp-tolerance-seconds:300}") long toleranceSeconds,
            Clock clock) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("PAYMENT_WEBHOOK_SECRET must be configured and non-blank.");
        }
        if (toleranceSeconds < 0L) {
            throw new IllegalStateException("PAYMENT_WEBHOOK_TOLERANCE_SECONDS must not be negative.");
        }
        if (clock == null) {
            throw new IllegalStateException("Clock must not be null.");
        }
        this.secretKey = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM);
        this.toleranceSeconds = toleranceSeconds;
        this.clock = clock;
    }

    public void verify(byte[] rawBody, String signatureHeader) {
        if (signatureHeader == null || signatureHeader.isBlank() || signatureHeader.length() > MAX_HEADER_LENGTH) {
            throw PaymentErrors.invalidSignature();
        }
        Matcher matcher = HEADER_PATTERN.matcher(signatureHeader.trim());
        if (!matcher.matches()) {
            throw PaymentErrors.invalidSignature();
        }

        String rawTimestamp = matcher.group(1);
        final long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(rawTimestamp);
        } catch (NumberFormatException ex) {
            throw PaymentErrors.invalidSignature();
        }

        long nowSeconds = clock.instant().getEpochSecond();
        if (!isWithinTolerance(nowSeconds, timestampSeconds, toleranceSeconds)) {
            throw PaymentErrors.staleWebhook();
        }

        final byte[] providedMac;
        try {
            providedMac = HexFormat.of().parseHex(matcher.group(2));
        } catch (IllegalArgumentException ex) {
            throw PaymentErrors.invalidSignature();
        }
        if (providedMac.length != EXPECTED_MAC_BYTES) {
            throw PaymentErrors.invalidSignature();
        }

        byte[] body = rawBody != null ? rawBody : new byte[0];
        byte[] expectedMac = computeHmac(rawTimestamp, body);
        if (!MessageDigest.isEqual(expectedMac, providedMac)) {
            throw PaymentErrors.invalidSignature();
        }
    }

    private byte[] computeHmac(String rawTimestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(secretKey);
            mac.update((rawTimestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(rawBody);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 algorithm unavailable", ex);
        }
    }

    private static boolean isWithinTolerance(long nowSeconds, long timestampSeconds, long toleranceSeconds) {
        try {
            long diff = nowSeconds >= timestampSeconds
                    ? Math.subtractExact(nowSeconds, timestampSeconds)
                    : Math.subtractExact(timestampSeconds, nowSeconds);
            return diff <= toleranceSeconds;
        } catch (ArithmeticException ex) {
            return false;
        }
    }
}
