package tech.omslabs.tomatolive.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.testutil.ConcurrencyTestUtils;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
class SupportRateLimitIT {

    private static final HttpServer GEMINI_SIM;
    private static final AtomicInteger GEMINI_CALLS = new AtomicInteger();

    static {
        try {
            GEMINI_SIM = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            GEMINI_SIM.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            GEMINI_SIM.createContext("/", exchange -> {
                GEMINI_CALLS.incrementAndGet();
                byte[] bytes = "{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"get_order_progress\"}}]}}]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            GEMINI_SIM.start();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to start Gemini simulator", ex);
        }
    }

    @AfterAll
    static void stopSim() {
        GEMINI_SIM.stop(0);
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("tomato.ai.enabled", () -> "true");
        registry.add("tomato.ai.allow-loopback", () -> "true");
        registry.add("tomato.ai.base-url", () -> "http://127.0.0.1:" + GEMINI_SIM.getAddress().getPort());
        registry.add("tomato.ai.api-key", () -> "sim-rate-limit-key");
        registry.add("tomato.ai.model", () -> "gemini-3.5-flash");
        registry.add("tomato.support.rate-limit.enabled", () -> "true");
        registry.add("tomato.support.rate-limit.max-requests", () -> "10");
        registry.add("tomato.support.rate-limit.window", () -> "2s");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private OrderService orderService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void resetCounter() {
        GEMINI_CALLS.set(0);
    }

    private HttpResponse<String> ask(String token, UUID orderId) throws Exception {
        String body = "{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}";
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/support/ask"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (token != null) {
            req.header("Authorization", "Bearer " + token);
        }
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void enforces10PerWindowAtomicallyAcrossCustomersAndPreventsProviderCallsWhenLimited() throws Exception {
        UUID c1u = UUID.randomUUID(), c1a = UUID.randomUUID();
        UUID c2u = UUID.randomUUID(), c2a = UUID.randomUUID();
        UUID ru = UUID.randomUUID(), ra = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c1', 'CUSTOMER')", c1u);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", c1a, c1u);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c2', 'CUSTOMER')", c2u);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", c2a, c2u);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'r', 'RESTAURANT')", ru);
        jdbcTemplate.update("INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'R', 22.57, 88.36)", ra, ru);

        String c1Token = jwtService.issueToken(c1u, c1a, Role.CUSTOMER);
        String c2Token = jwtService.issueToken(c2u, c2a, Role.CUSTOMER);
        String riderToken = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), Role.RIDER);
        UUID orderId = orderService.createOrder(
                new Identity(c1u, c1a, Role.CUSTOMER),
                "rl-" + UUID.randomUUID(),
                new CreateOrderRequest(ra, List.of(new OrderItemRequest("Tea", 1, 5000L)), new DeliveryLocation(22.58, 88.37)))
                .response().id();

        // Unauth / wrong role rejected normally without consuming quota
        assertEquals(401, ask(null, orderId).statusCode());
        assertEquals(403, ask(riderToken, orderId).statusCode());
        assertEquals(0, GEMINI_CALLS.get());

        // 12 concurrent requests for owned order -> exactly 10 admitted (200) & 2 limited (429), only 10 Gemini calls
        List<HttpResponse<String>> responses = ConcurrencyTestUtils.runConcurrently(12, 30, () -> ask(c1Token, orderId));
        long admitted = responses.stream().filter(r -> r.statusCode() == 200).count();
        long limited = responses.stream().filter(r -> r.statusCode() == 429).count();
        assertEquals(10, admitted);
        assertEquals(2, limited);
        assertEquals(10, GEMINI_CALLS.get());
        for (HttpResponse<String> r : responses) {
            if (r.statusCode() == 429) {
                assertTrue(r.headers().firstValue("Retry-After").isPresent());
                assertTrue(r.body().contains("RATE_LIMITED"));
            }
        }

        // Separate customer B remains unaffected
        assertEquals(404, ask(c2Token, UUID.randomUUID()).statusCode());

        // After 2s fixed window expires, customer A succeeds again
        Thread.sleep(2300);
        assertEquals(200, ask(c1Token, orderId).statusCode());
    }
}
