package tech.omslabs.tomatolive.security;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.config.JwtConfig;
import tech.omslabs.tomatolive.config.RequestSizeLimitFilter;
import tech.omslabs.tomatolive.order.CreateOrderRequest;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.payment.PaymentEvent;
import tech.omslabs.tomatolive.payment.PaymentException;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;
import tech.omslabs.tomatolive.support.GeminiRouter;
import tech.omslabs.tomatolive.tracking.TrackingHub;
import tech.omslabs.tomatolive.tracking.TrackingReader;
import tech.omslabs.tomatolive.tracking.TrackingReader.TrackingSnapshot;

class SecurityHardeningTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void requestSizeLimitFilterRejectsOversizedFixedAndChunkedPayloads() throws Exception {
        RequestSizeLimitFilter filter = new RequestSizeLimitFilter();

        // Webhook > 64 KB (Content-Length known) -> 413 with defensive headers
        MockHttpServletRequest webhookTooBig = new MockHttpServletRequest("POST", "/api/payments/webhook");
        webhookTooBig.setContent(new byte[RequestSizeLimitFilter.WEBHOOK_MAX_BYTES + 1]);
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        MockFilterChain chain1 = new MockFilterChain();
        filter.doFilter(webhookTooBig, res1, chain1);
        assertEquals(413, res1.getStatus());
        assertEquals("nosniff", res1.getHeader("X-Content-Type-Options"));
        assertEquals("no-store", res1.getHeader("Cache-Control"));
        assertTrue(res1.getContentAsString().contains("PAYLOAD_TOO_LARGE"));
        assertTrue(chain1.getRequest() == null);

        // Matrix parameter and duplicate slash still receive the 64 KB webhook limit
        for (String variant : new String[]{"/api/payments/webhook;v=1", "/api/payments//webhook", "/api/payments/webhook/"}) {
            MockHttpServletRequest variantReq = new MockHttpServletRequest("POST", variant);
            variantReq.setContent(new byte[RequestSizeLimitFilter.WEBHOOK_MAX_BYTES + 1]);
            MockHttpServletResponse variantRes = new MockHttpServletResponse();
            filter.doFilter(variantReq, variantRes, new MockFilterChain());
            assertEquals(413, variantRes.getStatus(), "Expected 413 for path variant " + variant);
        }

        // Chunked exact payload bytes preserved intact through wrapper
        byte[] exactPayload = "{\"id\":\"evt_chunk\",\"raw\":\"a+b=c\"}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest chunkedOk = new MockHttpServletRequest("POST", "/api/payments/webhook") {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        chunkedOk.setContent(exactPayload);
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(chunkedOk, new MockHttpServletResponse(), okChain);
        assertTrue(okChain.getRequest() != null);
        assertArrayEquals(exactPayload, okChain.getRequest().getInputStream().readAllBytes());

        // Webhook exact boundary (64 KB) -> passes filter
        MockHttpServletRequest webhookExact = new MockHttpServletRequest("POST", "/api/payments/webhook");
        webhookExact.setContent(new byte[RequestSizeLimitFilter.WEBHOOK_MAX_BYTES]);
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        MockFilterChain chain2 = new MockFilterChain();
        filter.doFilter(webhookExact, res2, chain2);
        assertTrue(chain2.getRequest() != null);

        // Chunked/unknown Content-Length API request > 256 KB -> 413
        MockHttpServletRequest chunkedTooBig = new MockHttpServletRequest("POST", "/api/orders") {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        chunkedTooBig.setContent(new byte[RequestSizeLimitFilter.DEFAULT_API_MAX_BYTES + 10]);
        MockHttpServletResponse res3 = new MockHttpServletResponse();
        MockFilterChain chain3 = new MockFilterChain();
        filter.doFilter(chunkedTooBig, res3, chain3);
        assertEquals(413, res3.getStatus());
        assertTrue(chain3.getRequest() == null);
    }

    @Test
    void paymentEventRejectsControlCharsExcessiveNestingAndOversizedStrings() {
        UUID orderId = UUID.randomUUID();

        // Control char in event id
        String ctrlPayload = "{\"id\":\"evt\\nforged\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + orderId + "\",\"amount\":100}}";
        assertThrows(PaymentException.class,
                () -> PaymentEvent.parse(ctrlPayload.getBytes(StandardCharsets.UTF_8)));

        // Excessive nesting depth (> 16)
        String nested = "{\"a\":".repeat(20) + "1" + "}".repeat(20);
        assertThrows(PaymentException.class,
                () -> PaymentEvent.parse(nested.getBytes(StandardCharsets.UTF_8)));

        // Oversized string value (> 1024)
        String longId = "{\"id\":\"" + "x".repeat(1200) + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + orderId + "\",\"amount\":100}}";
        assertThrows(PaymentException.class,
                () -> PaymentEvent.parse(longId.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void geminiRouterRestrictsProductionToGoogleOriginAndOptInLoopback() {
        // Arbitrary HTTPS host must be rejected (prevents API key exfiltration)
        GeminiRouter arbitraryHttps = new GeminiRouter(
                true, "https://attacker.example.com", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, false);
        assertFalse(arbitraryHttps.isGeminiConfigured());

        // Subdomain suffix spoofing must be rejected
        GeminiRouter spoofedHost = new GeminiRouter(
                true, "https://generativelanguage.googleapis.com.evil.example", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, false);
        assertFalse(spoofedHost.isGeminiConfigured());

        // Unexpected port must be rejected
        GeminiRouter unexpectedPort = new GeminiRouter(
                true, "https://generativelanguage.googleapis.com:8443", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, false);
        assertFalse(unexpectedPort.isGeminiConfigured());

        // Plaintext HTTP external and metadata hosts must be rejected
        GeminiRouter externalHttp = new GeminiRouter(
                true, "http://generativelanguage.googleapis.com", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, true);
        assertFalse(externalHttp.isGeminiConfigured());
        GeminiRouter metadataHttp = new GeminiRouter(
                true, "http://169.254.169.254", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, true);
        assertFalse(metadataHttp.isGeminiConfigured());

        // UserInfo must be rejected
        GeminiRouter withUserInfo = new GeminiRouter(
                true, "https://attacker:pass@generativelanguage.googleapis.com", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, false);
        assertFalse(withUserInfo.isGeminiConfigured());

        // Loopback HTTP denied by default (allowLoopback = false)
        GeminiRouter loopbackDenied = new GeminiRouter(
                true, "http://127.0.0.1:8089", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, false);
        assertFalse(loopbackDenied.isGeminiConfigured());

        // Loopback HTTP allowed ONLY with explicit test opt-in
        GeminiRouter loopbackOptIn = new GeminiRouter(
                true, "http://127.0.0.1:8089", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, true);
        assertTrue(loopbackOptIn.isGeminiConfigured());

        // Official Google API origin allowed on default HTTPS or explicit :443
        GeminiRouter prodHttps = new GeminiRouter(
                true, "https://generativelanguage.googleapis.com", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, false);
        assertTrue(prodHttps.isGeminiConfigured());
        GeminiRouter prodHttps443 = new GeminiRouter(
                true, "https://generativelanguage.googleapis.com:443", "gemini-3.1-flash-lite", "k",
                Duration.ofSeconds(1), Duration.ofSeconds(2), 4, false);
        assertTrue(prodHttps443.isGeminiConfigured());
    }

    @Test
    void jwtConfigAndServiceEnforceTtlAndClockSkewBounds() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-26T00:00:00Z"), ZoneOffset.UTC);
        JwtEncoder encoder = mock(JwtEncoder.class);

        assertThrows(IllegalStateException.class,
                () -> new JwtService(encoder, "tomato-live", "tomato-api", Duration.ZERO, clock));
        assertThrows(IllegalStateException.class,
                () -> new JwtService(encoder, "tomato-live", "tomato-api", Duration.ofHours(25), clock));
        assertThrows(IllegalStateException.class,
                () -> JwtConfig.buildValidator("tomato-live", "tomato-api", Duration.ofSeconds(-1), clock));
        assertThrows(IllegalStateException.class,
                () -> JwtConfig.buildValidator("tomato-live", "tomato-api", Duration.ofMinutes(6), clock));
    }

    @Test
    void riderLocationStoreBoundsMaxSearchResults() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        assertThrows(IllegalStateException.class,
                () -> new RiderLocationStore(redis, Duration.ofSeconds(60), 5000, 500, 0));
        assertThrows(IllegalStateException.class,
                () -> new RiderLocationStore(redis, Duration.ofSeconds(60), 5000, 500, 10_001));
    }

    @Test
    void trackingHubEnforcesPerCustomerConnectionCapConcurrentlyAndEvictsDisabledSubscribers() throws Exception {
        TrackingReader reader = mock(TrackingReader.class);
        when(reader.loadBatch(anyList())).thenReturn(Map.of());
        Clock clock = Clock.fixed(Instant.parse("2026-12-26T00:00:00Z"), ZoneOffset.UTC);
        TrackingHub hub = new TrackingHub(
                reader, clock, Duration.ofMinutes(5), Duration.ofSeconds(15), 500, 5);
        try {
            UUID custA = UUID.randomUUID();
            UUID custB = UUID.randomUUID();
            Instant exp = clock.instant().plus(Duration.ofMinutes(5));

            // Concurrent burst of 20 subscribes for custA -> exactly 5 admitted, 15 rejected (429)
            AtomicInteger admitted = new AtomicInteger();
            AtomicInteger rejected429 = new AtomicInteger();
            CountDownLatch start = new CountDownLatch(1);
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 20; i++) {
                    pool.submit(() -> {
                        try {
                            start.await();
                            TrackingSnapshot snap = new TrackingSnapshot(
                                    UUID.randomUUID(), OrderStatus.PLACED, null, null, null, null);
                            hub.subscribe(snap.orderId(), custA, exp, snap);
                            admitted.incrementAndGet();
                        } catch (ResponseStatusException ex) {
                            if (ex.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS) {
                                rejected429.incrementAndGet();
                            }
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                start.countDown();
            }
            assertEquals(5, admitted.get());
            assertEquals(15, rejected429.get());
            assertEquals(5, hub.activeSubscribers());

            // Customer B remains unaffected
            TrackingSnapshot bSnap = new TrackingSnapshot(UUID.randomUUID(), OrderStatus.PLACED, null, null, null, null);
            SseEmitter eb = hub.subscribe(bSnap.orderId(), custB, exp, bSnap);
            assertEquals(6, hub.activeSubscribers());

            // Refresh where loadBatch omits disabled/removed orders evicts all 6 and releases slots
            hub.refresh();
            assertEquals(0, hub.activeSubscribers());

            // Slots are cleanly reusable after eviction
            SseEmitter eAfter = hub.subscribe(bSnap.orderId(), custA, exp, bSnap);
            assertEquals(1, hub.activeSubscribers());
            eAfter.complete();
            eb.complete();
        } finally {
            hub.destroy();
        }
    }

    @Test
    void createOrderRequestRejectsExcessiveQuantityAndControlCharacters() {
        UUID restId = UUID.randomUUID();
        CreateOrderRequest badQty = new CreateOrderRequest(
                restId,
                List.of(new OrderItemRequest("Pizza", 100_001, 1000L)),
                new DeliveryLocation(22.57, 88.36));
        assertFalse(validator.validate(badQty).isEmpty());

        CreateOrderRequest badName = new CreateOrderRequest(
                restId,
                List.of(new OrderItemRequest("Pizza\r\nInjected", 1, 1000L)),
                new DeliveryLocation(22.57, 88.36));
        assertFalse(validator.validate(badName).isEmpty());

        CreateOrderRequest valid = new CreateOrderRequest(
                restId,
                List.of(new OrderItemRequest("Masala Dosa (Special)", 2, 15000L)),
                new DeliveryLocation(22.57, 88.36));
        assertTrue(validator.validate(valid).isEmpty());
    }
}
