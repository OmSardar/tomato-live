package tech.omslabs.tomatolive.payment;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tech.omslabs.tomatolive.common.exception.GlobalExceptionHandler;
import tech.omslabs.tomatolive.config.JwtConfig;
import tech.omslabs.tomatolive.config.SecurityConfig;
import tech.omslabs.tomatolive.payment.PaymentService.WebhookResponse;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@WebMvcTest(PaymentController.class)
@Import({SecurityConfig.class, JwtConfig.class, WebhookVerifier.class, GlobalExceptionHandler.class})
@ContextConfiguration(initializers = TestJwtSecrets.Initializer.class)
@TestPropertySource(properties = {
        "tomato.payment.webhook-secret=whsec_aiopen_r2_test",
        "tomato.payment.timestamp-tolerance-seconds=300",
        "tomato.evaluation.enabled=false"
})
class PaymentWebMvcTest {

    private static final String TEST_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PaymentService paymentService;

    private static String signNow(byte[] rawBody, long offsetSeconds) throws Exception {
        String ts = Long.toString(Instant.now().getEpochSecond() + offsetSeconds);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + ".").getBytes(StandardCharsets.UTF_8));
        return "t=" + ts + ",v1=" + HexFormat.of().formatHex(mac.doFinal(rawBody));
    }

    @Test
    void acceptsValidSignedWebhookWithoutJwtAndReturnsBareResponse() throws Exception {
        UUID orderId = UUID.randomUUID();
        String json = "{\"id\":\"evt_ok_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":55000}}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        when(paymentService.processVerifiedEvent(any()))
                .thenReturn(new WebhookResponse(orderId, "SUCCEEDED"));

        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Signature", signNow(body, 0))
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.payment_status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void rejectsMissingInvalidAndStaleSignaturesBeforeJsonParsing() throws Exception {
        byte[] badJson = "{invalid-json".getBytes(StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badJson))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=" + "0".repeat(64))
                        .content(badJson))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Signature", signNow(badJson, -600))
                        .content(badJson))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("STALE_WEBHOOK"));

        verifyNoInteractions(paymentService);
    }

    @Test
    void rejectsMalformedAuthenticatedJsonWrongContentTypeAndDisallowedMethods() throws Exception {
        byte[] badJson = "{invalid-json".getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Signature", signNow(badJson, 0))
                        .content(badJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("hello"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));

        mockMvc.perform(get("/api/payments/webhook"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));
    }

    @Test
    void mapsPaymentDomainExceptionsWithoutLeakingSecrets() throws Exception {
        UUID orderId = UUID.randomUUID();
        String json = "{\"id\":\"evt_dup\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":10000}}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        when(paymentService.processVerifiedEvent(any())).thenThrow(PaymentErrors.amountMismatch());

        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Signature", signNow(body, 0))
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_AMOUNT_MISMATCH"))
                .andExpect(jsonPath("$.path").value("/api/payments/webhook"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());
    }
}
