package tech.omslabs.tomatolive.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.order.CreateOrderRequest;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.order.OrderService;
import tech.omslabs.tomatolive.payment.PaymentEvent;
import tech.omslabs.tomatolive.rider.location.LocationRequest;
import tech.omslabs.tomatolive.rider.location.RiderCandidateService;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Candidate;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;
import tech.omslabs.tomatolive.tracking.TrackingReader;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
class SecurityHardeningIT {

    @LocalServerPort
    private int port;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private TrackingReader trackingReader;

    @Autowired
    private RiderLocationStore locationStore;

    @Autowired
    private RiderCandidateService candidateService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private HttpResponse<String> send(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if ("POST".equals(method)) {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body != null ? body : "", StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void disabledAccountsCannotUseUnexpiredJwtsAcrossProtectedEndpoints() throws Exception {
        UUID cUser = UUID.randomUUID(), cActor = UUID.randomUUID();
        UUID rUser = UUID.randomUUID(), rActor = UUID.randomUUID();
        UUID dUser = UUID.randomUUID(), dActor = UUID.randomUUID();
        UUID aUser = UUID.randomUUID();

        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'c', 'CUSTOMER', TRUE)", cUser);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", cActor, cUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'r', 'RESTAURANT', TRUE)", rUser);
        jdbcTemplate.update("INSERT INTO restaurants (id, user_id, name, latitude, longitude, enabled) VALUES (?, ?, 'R', 22.57, 88.36, TRUE)", rActor, rUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'd', 'RIDER', TRUE)", dUser);
        jdbcTemplate.update("INSERT INTO riders (id, user_id, capacity, enabled) VALUES (?, ?, 2, TRUE)", dActor, dUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'a', 'ADMIN', TRUE)", aUser);

        String cToken = jwtService.issueToken(cUser, cActor, Role.CUSTOMER);
        String rToken = jwtService.issueToken(rUser, rActor, Role.RESTAURANT);
        String dToken = jwtService.issueToken(dUser, dActor, Role.RIDER);
        String aToken = jwtService.issueToken(aUser, aUser, Role.ADMIN);

        UUID orderId = orderService.createOrder(
                new Identity(cUser, cActor, Role.CUSTOMER),
                "sec-dis-" + UUID.randomUUID(),
                new CreateOrderRequest(
                        rActor,
                        List.of(new OrderItemRequest("Tea", 1, 5000L)),
                        new DeliveryLocation(22.58, 88.37)))
                .response().id();

        // Create a pending offer for rider before disabling accounts
        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update("UPDATE payments SET status = 'SUCCEEDED', paid_at = clock_timestamp() WHERE order_id = ?", orderId);
        jdbcTemplate.update("UPDATE orders SET status = 'READY', accepted_at = clock_timestamp(), ready_at = clock_timestamp() WHERE id = ?", orderId);
        jdbcTemplate.update(
                "INSERT INTO delivery_offers (id, order_id, rider_id, status, distance_meters, attempt_number) VALUES (?, ?, ?, 'PENDING', 100.0, 1)",
                offerId, orderId, dActor);

        // Disable all users after issuing valid JWTs
        jdbcTemplate.update("UPDATE users SET enabled = FALSE WHERE id IN (?, ?, ?, ?)", cUser, rUser, dUser, aUser);

        String orderJson = "{\"restaurant_id\":\"" + rActor + "\",\"items\":[{\"name\":\"Tea\",\"quantity\":1,\"unit_price\":5000}],\"delivery_location\":{\"lat\":22.58,\"lng\":88.37}}";
        HttpRequest createReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/orders"))
                .header("Authorization", "Bearer " + cToken)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "sec-dis-new-" + UUID.randomUUID())
                .POST(HttpRequest.BodyPublishers.ofString(orderJson, StandardCharsets.UTF_8))
                .build();
        assertEquals(403, client.send(createReq, HttpResponse.BodyHandlers.ofString()).statusCode());

        assertEquals(403, send("GET", "/api/me", cToken, null).statusCode());
        assertEquals(403, send("GET", "/api/orders/" + orderId, cToken, null).statusCode());
        assertEquals(403, send("POST", "/api/orders/" + orderId + "/status", cToken, "{\"status\":\"CANCELLED\"}").statusCode());
        assertEquals(403, send("POST", "/api/orders/" + orderId + "/status", rToken, "{\"status\":\"CANCELLED\"}").statusCode());
        assertEquals(403, send("GET", "/api/orders/" + orderId + "/track", cToken, null).statusCode());
        assertEquals(404, send("POST", "/api/support/ask", cToken,
                "{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}").statusCode());
        assertTrue(trackingReader.loadBatch(List.of(orderId)).isEmpty());

        assertEquals(403, send("POST", "/api/riders/" + dActor + "/location", dToken, "{\"lat\":22.57,\"lng\":88.36}").statusCode());
        HttpResponse<String> offersRes = send("GET", "/api/riders/" + dActor + "/offers", dToken, null);
        assertEquals(200, offersRes.statusCode());
        assertTrue(offersRes.body().contains("[]"));
        locationStore.update(dActor, new LocationRequest(22.57, 88.36));
        assertEquals(409, send("POST", "/api/riders/" + dActor + "/offers/" + offerId + "/accept", dToken, "").statusCode());
        assertEquals(403, send("GET", "/api/admin/me", aToken, null).statusCode());
        assertEquals(403, send("GET", "/api/admin/orders/" + orderId + "/delay", aToken, null).statusCode());
        redisTemplate.opsForZSet().remove(RiderLocationStore.RIDERS_GEO_KEY, dActor.toString());
        redisTemplate.opsForZSet().remove(RiderLocationStore.RIDERS_LAST_SEEN_KEY, dActor.toString());
    }

    @Test
    void enforcesSecurityHeadersOnApiAndSwaggerAndRejectsOversizedWebhookWith413() throws Exception {
        HttpResponse<String> apiRes = send("GET", "/api/health", null, null);
        assertEquals(200, apiRes.statusCode());
        assertEquals("nosniff", apiRes.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertEquals("DENY", apiRes.headers().firstValue("X-Frame-Options").orElse(""));
        assertEquals("no-referrer", apiRes.headers().firstValue("Referrer-Policy").orElse(""));
        assertEquals("same-origin", apiRes.headers().firstValue("Cross-Origin-Resource-Policy").orElse(""));
        assertTrue(apiRes.headers().firstValue("Permissions-Policy").orElse("").contains("geolocation=()"));
        assertEquals("default-src 'none'; frame-ancestors 'none'; base-uri 'none'",
                apiRes.headers().firstValue("Content-Security-Policy").orElse(""));

        HttpResponse<String> docsRes = send("GET", "/docs", null, null);
        assertTrue(docsRes.statusCode() == 200 || docsRes.statusCode() == 302);
        String docsCsp = docsRes.headers().firstValue("Content-Security-Policy").orElse("");
        assertFalse(docsCsp.contains("default-src 'none'"));

        String oversized = "{\"pad\":\"" + "x".repeat(PaymentEvent.MAX_BODY_BYTES + 128) + "\"}";
        HttpResponse<String> whRes = send("POST", "/api/payments/webhook", null, oversized);
        assertEquals(413, whRes.statusCode());
        assertTrue(whRes.body().contains("PAYLOAD_TOO_LARGE"));
    }

    @Test
    void preservesRawBytesForChunkedSignedWebhookAndExpandsGeoSearchPast2000StaleRiders() throws Exception {
        // 1. Chunked signed payment webhook preserves exact raw bytes through RequestSizeLimitFilter
        UUID cUser = UUID.randomUUID(), cActor = UUID.randomUUID();
        UUID rUser = UUID.randomUUID(), rActor = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'c', 'CUSTOMER', TRUE)", cUser);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", cActor, cUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'r', 'RESTAURANT', TRUE)", rUser);
        jdbcTemplate.update("INSERT INTO restaurants (id, user_id, name, latitude, longitude, enabled) VALUES (?, ?, 'R', 22.57, 88.36, TRUE)", rActor, rUser);
        UUID orderId = orderService.createOrder(
                new Identity(cUser, cActor, Role.CUSTOMER),
                "chunk-" + UUID.randomUUID(),
                new CreateOrderRequest(
                        rActor,
                        List.of(new OrderItemRequest("Dosa", 1, 12000L)),
                        new DeliveryLocation(22.58, 88.37)))
                .response().id();

        byte[] rawBody = ("{ \"id\" : \"evt_chunk_" + UUID.randomUUID().toString().substring(0, 8)
                + "\" , \"type\" : \"payment.succeeded\" , \"data\" : { \"order_id\" : \""
                + orderId + "\" , \"amount\" : 12000 } }").getBytes(StandardCharsets.UTF_8);
        String ts = Long.toString(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_aiopen_r2_test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + ".").getBytes(StandardCharsets.UTF_8));
        String sig = "t=" + ts + ",v1=" + HexFormat.of().formatHex(mac.doFinal(rawBody));

        // BodyPublishers.ofInputStream sends Transfer-Encoding: chunked (unknown Content-Length)
        HttpRequest chunkedWh = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/payments/webhook"))
                .header("Content-Type", "application/json")
                .header("X-Signature", sig)
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(rawBody)))
                .build();
        HttpResponse<String> chunkedRes = client.send(chunkedWh, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, chunkedRes.statusCode());
        assertTrue(chunkedRes.body().contains("SUCCEEDED"));

        // 2. Bounded GEOSEARCH expansion finds eligible online rider #2001 behind 2000 closer offline/stale/orphan members
        //    (including when another closer online orphan member exists in the first 2000 slice).
        redisTemplate.delete(List.of(RiderLocationStore.RIDERS_GEO_KEY, RiderLocationStore.RIDERS_LAST_SEEN_KEY));
        List<Object> seededIds = new ArrayList<>(2002);
        Long nowMs = redisTemplate.execute((RedisCallback<Long>) conn -> conn.serverCommands().time());
        double staleTs = (nowMs != null ? nowMs : Instant.now().toEpochMilli()) - 120_000.0;
        UUID eligibleFarUser = UUID.randomUUID();
        UUID eligibleFar = UUID.randomUUID();
        UUID onlineOrphanNear = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'far', 'RIDER', TRUE)", eligibleFarUser);
        jdbcTemplate.update("INSERT INTO riders (id, user_id, capacity, enabled) VALUES (?, ?, 2, TRUE)", eligibleFar, eligibleFarUser);
        try {
            redisTemplate.executePipelined((RedisCallback<Object>) conn -> {
                for (int i = 0; i < 2000; i++) {
                    String id = UUID.randomUUID().toString();
                    seededIds.add(id);
                    byte[] member = id.getBytes(StandardCharsets.UTF_8);
                    conn.geoCommands().geoAdd(
                            RiderLocationStore.RIDERS_GEO_KEY.getBytes(StandardCharsets.UTF_8),
                            new Point(88.3639, 22.5726 + (i * 0.000001)),
                            member);
                    conn.zSetCommands().zAdd(
                            RiderLocationStore.RIDERS_LAST_SEEN_KEY.getBytes(StandardCharsets.UTF_8),
                            staleTs,
                            member);
                }
                return null;
            });
            seededIds.add(onlineOrphanNear.toString());
            locationStore.update(onlineOrphanNear, new LocationRequest(22.5727, 88.3639));
            seededIds.add(eligibleFar.toString());
            locationStore.update(eligibleFar, new LocationRequest(22.5760, 88.3639));

            assertEquals(eligibleFar, candidateService.nearestEligible(22.5726, 88.3639, java.util.Set.of())
                    .map(Candidate::riderId)
                    .orElse(null),
                    "Expected eligible online rider behind 2000 stale + 1 online orphan to be discovered");
        } finally {
            Object[] members = seededIds.toArray();
            redisTemplate.opsForZSet().remove(RiderLocationStore.RIDERS_GEO_KEY, members);
            redisTemplate.opsForZSet().remove(RiderLocationStore.RIDERS_LAST_SEEN_KEY, members);
        }
    }
}
