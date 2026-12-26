package tech.omslabs.tomatolive.payment;

import org.springframework.http.HttpStatus;

/**
 * Authoritative Phase 08 error factory for payment webhook processing.
 * Reuses exact codes from docs/api/02-error-specification.md and docs/api/03-webhook-specification.md.
 */
public final class PaymentErrors {

    private PaymentErrors() {
    }

    public static PaymentException invalidSignature() {
        return new PaymentException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_SIGNATURE",
                "Webhook signature verification failed.");
    }

    public static PaymentException staleWebhook() {
        return new PaymentException(
                HttpStatus.UNAUTHORIZED,
                "STALE_WEBHOOK",
                "Webhook timestamp is outside the accepted tolerance window.");
    }

    public static PaymentException invalidEvent(String message) {
        return new PaymentException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", message);
    }

    public static PaymentException orderNotFound() {
        return new PaymentException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found.");
    }

    public static PaymentException duplicatePaymentEvent() {
        return new PaymentException(
                HttpStatus.CONFLICT,
                "DUPLICATE_PAYMENT_EVENT",
                "Event identifier was already processed with a conflicting payload.");
    }

    public static PaymentException amountMismatch() {
        return new PaymentException(
                HttpStatus.CONFLICT,
                "PAYMENT_AMOUNT_MISMATCH",
                "Payment amount does not match the expected order total.");
    }

    public static PaymentException orderClosedForPayment() {
        return new PaymentException(
                HttpStatus.CONFLICT,
                "INVALID_ORDER_TRANSITION",
                "Payment cannot be applied to a cancelled order.");
    }
}
