package tech.omslabs.tomatolive.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.omslabs.tomatolive.support.ToolRouter.RouteDecision;
import tech.omslabs.tomatolive.support.ToolRouter.SupportTool;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GeminiRouterTest {

    private static final String TEST_API_KEY = "test-only-dummy-key-never-real";
    private static final String TEST_MODEL = "gemini-3.5-flash";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastQuery = new AtomicReference<>();
    private final AtomicReference<String> lastApiKeyHeader = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile HandlerBehavior behavior = exchange -> respondJson(exchange, 200, functionCallBody("get_order_progress", null));

    @FunctionalInterface
    interface HandlerBehavior {
        void handle(HttpExchange exchange) throws IOException;
    }

    @BeforeEach
    void setUp() throws IOException {
        requestCount.set(0);
        lastPath.set(null);
        lastQuery.set(null);
        lastApiKeyHeader.set(null);
        lastBody.set(null);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            lastPath.set(exchange.getRequestURI().getPath());
            lastQuery.set(exchange.getRequestURI().getRawQuery());
            lastApiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            behavior.handle(exchange);
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private GeminiRouter router(String apiKey, Duration timeout, int maxConcurrent) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        return new GeminiRouter(client, true, baseUrl, TEST_MODEL, apiKey, timeout, maxConcurrent);
    }

    @Test
    void selectsProgressAndDelayToolsWithExactRequestContractAndHeaderAuth() {
        GeminiRouter router = router(TEST_API_KEY, Duration.ofSeconds(3), 4);
        assertTrue(router.isGeminiConfigured());

        // 1. Progress selection + empty args object allowed
        behavior = ex -> respondJson(ex, 200, functionCallBody("get_order_progress", "{}"));
        RouteDecision progress = router.route("Where is my food?");
        assertEquals(SupportTool.GET_ORDER_PROGRESS, progress.tool());
        assertEquals(ToolRouter.SOURCE_GEMINI, progress.source());
        assertEquals("/v1beta/models/" + TEST_MODEL + ":generateContent", lastPath.get());
        assertNull(lastQuery.get());
        assertEquals(TEST_API_KEY, lastApiKeyHeader.get());

        // Validate outbound JSON structure and absence of sensitive backend fields
        JsonNode req = MAPPER.readTree(lastBody.get());
        assertTrue(req.path("systemInstruction").path("parts").get(0).path("text").stringValue()
                .contains("read-only"));
        assertEquals("user", req.path("contents").get(0).path("role").stringValue());
        assertEquals("Where is my food?", req.path("contents").get(0).path("parts").get(0).path("text").stringValue());
        assertEquals("ANY", req.path("toolConfig").path("functionCallingConfig").path("mode").stringValue());
        assertEquals(2, req.path("tools").get(0).path("functionDeclarations").size());
        assertEquals(2, req.path("toolConfig").path("functionCallingConfig").path("allowedFunctionNames").size());
        String rawReq = lastBody.get();
        assertFalse(rawReq.contains(TEST_API_KEY));
        assertFalse(rawReq.contains("order_id"));
        assertFalse(rawReq.contains("customer_id"));
        assertFalse(rawReq.contains("Bearer"));

        // 2. Delay selection + absent args allowed + thought part tolerated
        behavior = ex -> respondJson(ex, 200,
                """
                {"candidates":[{"content":{"parts":[
                  {"text":"internal thought","thought":true},
                  {"functionCall":{"name":"diagnose_delay"}}
                ]}}]}
                """);
        RouteDecision delay = router.route("Why is my order late?");
        assertEquals(SupportTool.DIAGNOSE_DELAY, delay.tool());
        assertEquals(ToolRouter.SOURCE_GEMINI, delay.source());
    }

    @Test
    void rejectsInvalidProviderResponsesAndFallsBackLocallyAndReleasesPermits() {
        GeminiRouter router = router(TEST_API_KEY, Duration.ofSeconds(2), 2);
        String[] badPayloads = {
                // Unknown tool
                functionCallBody("cancel_order", null),
                // Model-supplied order_id argument
                functionCallBody("get_order_progress", "{\"order_id\":\"9125e785-462d-40ad-bd07-e63c517b2648\"}"),
                // Arbitrary argument
                functionCallBody("diagnose_delay", "{\"refund\":true}"),
                // Multiple tool calls
                """
                {"candidates":[{"content":{"parts":[
                  {"functionCall":{"name":"get_order_progress"}},
                  {"functionCall":{"name":"diagnose_delay"}}
                ]}}]}
                """,
                // Malformed JSON
                "{not valid json",
                // Duplicate JSON key (hardened mapper)
                """
                {"candidates":[{"content":{"parts":[
                  {"functionCall":{"name":"get_order_progress","name":"cancel_order"}}
                ]}}]}
                """,
                // Missing function call
                """
                {"candidates":[{"content":{"parts":[]}}]}
                """,
                // Free-text answer without function call
                """
                {"candidates":[{"content":{"parts":[{"text":"Your order was delivered!"}]}}]}
                """
        };

        for (String payload : badPayloads) {
            behavior = ex -> respondJson(ex, 200, payload);
            RouteDecision decision = router.route("Why is my food taking so long?");
            assertEquals(ToolRouter.SOURCE_LOCAL, decision.source(), "Expected fallback for: " + payload);
            assertEquals(SupportTool.DIAGNOSE_DELAY, decision.tool());
            assertEquals(2, router.availablePermits(), "Permit must be released after invalid response");
        }
    }

    @Test
    void handlesHttpErrorsTimeoutsAndMissingApiKeySafely() {
        GeminiRouter router = router(TEST_API_KEY, Duration.ofMillis(250), 2);

        // HTTP 429
        behavior = ex -> respondJson(ex, 429, "{\"error\":{\"message\":\"rate limited\"}}");
        RouteDecision r429 = router.route("Where is my order?");
        assertEquals(ToolRouter.SOURCE_LOCAL, r429.source());
        assertEquals(SupportTool.GET_ORDER_PROGRESS, r429.tool());
        assertEquals(2, router.availablePermits());

        // HTTP 500
        behavior = ex -> respondJson(ex, 500, "{\"error\":{\"message\":\"server error\"}}");
        RouteDecision r500 = router.route("Why is my delivery slow?");
        assertEquals(ToolRouter.SOURCE_LOCAL, r500.source());
        assertEquals(SupportTool.DIAGNOSE_DELAY, r500.tool());
        assertEquals(2, router.availablePermits());

        // Timeout
        behavior = ex -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respondJson(ex, 200, functionCallBody("get_order_progress", null));
        };
        RouteDecision timeout = router.route("Where is my order?");
        assertEquals(ToolRouter.SOURCE_LOCAL, timeout.source());
        assertEquals(2, router.availablePermits());

        // Missing API key -> zero outbound calls
        int before = requestCount.get();
        GeminiRouter unconfigured = router("", Duration.ofSeconds(2), 2);
        assertFalse(unconfigured.isGeminiConfigured());
        RouteDecision missingKey = unconfigured.route("Why is my order late?");
        assertEquals(ToolRouter.SOURCE_LOCAL, missingKey.source());
        assertEquals(SupportTool.DIAGNOSE_DELAY, missingKey.tool());
        assertEquals(before, requestCount.get());
    }

    @Test
    void enforcesNonBlockingSemaphoreLimitUnderConcurrency() throws Exception {
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        behavior = ex -> {
            inFlight.countDown();
            try {
                release.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respondJson(ex, 200, functionCallBody("get_order_progress", null));
        };

        GeminiRouter router = router(TEST_API_KEY, Duration.ofSeconds(3), 1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<RouteDecision> first = pool.submit(() -> router.route("Where is my order?"));
            assertTrue(inFlight.await(2, TimeUnit.SECONDS));

            // Second call immediately falls back locally without blocking on exhausted permit.
            RouteDecision second = router.route("Why is my order late?");
            assertEquals(ToolRouter.SOURCE_LOCAL, second.source());
            assertEquals(SupportTool.DIAGNOSE_DELAY, second.tool());

            release.countDown();
            RouteDecision firstResult = first.get(3, TimeUnit.SECONDS);
            assertEquals(ToolRouter.SOURCE_GEMINI, firstResult.source());
            assertEquals(1, router.availablePermits());
        }
    }

    @Test
    void localFallbackUsesLocaleRootIntentMapping() {
        assertEquals(SupportTool.GET_ORDER_PROGRESS, ToolRouter.localFallback("Where is my order?").tool());
        assertEquals(SupportTool.GET_ORDER_PROGRESS, ToolRouter.localFallback("Has my food been picked up?").tool());
        assertEquals(SupportTool.DIAGNOSE_DELAY, ToolRouter.localFallback("WHY IS MY ORDER LATE?").tool());
        assertEquals(SupportTool.DIAGNOSE_DELAY, ToolRouter.localFallback("Why is my food taking so long?").tool());
        assertEquals(SupportTool.DIAGNOSE_DELAY, ToolRouter.localFallback("Why is my delivery slow?").tool());
    }

    private static String functionCallBody(String toolName, String rawArgsJson) {
        String argsPart = rawArgsJson != null ? ",\"args\":" + rawArgsJson : "";
        return "{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\""
                + toolName + "\"" + argsPart + "}}]}}]}";
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
