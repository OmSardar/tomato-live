package tech.omslabs.tomatolive.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.payment.PaymentService.WebhookResponse;

@RestController
@Tag(name = "Payments", description = "HMAC-SHA256 authenticated payment provider webhooks (no JWT)")
public class PaymentController {

    private final WebhookVerifier webhookVerifier;
    private final PaymentService paymentService;

    public PaymentController(WebhookVerifier webhookVerifier, PaymentService paymentService) {
        this.webhookVerifier = webhookVerifier;
        this.paymentService = paymentService;
    }

    @PostMapping(value = "/api/payments/webhook", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Process signed payment provider webhook",
            description = "Verifies X-Signature: t=<unix_seconds>,v1=<hex_hmac_sha256> against raw HTTP body bytes before parsing JSON.")
    @SecurityRequirement(name = "webhookSignature")
    public ResponseEntity<WebhookResponse> handleWebhook(
            @Parameter(description = "HMAC-SHA256 signature header (t=<unix_seconds>,v1=<64-hex>)", required = true)
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] rawBody) {
        if (rawBody != null && rawBody.length > PaymentEvent.MAX_BODY_BYTES) {
            throw PaymentErrors.invalidEvent("Payment webhook payload exceeds maximum allowed size.");
        }
        byte[] body = rawBody != null ? rawBody : new byte[0];
        webhookVerifier.verify(body, signature);
        PaymentEvent event = PaymentEvent.parse(body);
        return ResponseEntity.ok(paymentService.processVerifiedEvent(event));
    }
}
