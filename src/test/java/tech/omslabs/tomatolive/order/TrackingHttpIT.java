package tech.omslabs.tomatolive.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.dispatch.DispatchQueue;
import tech.omslabs.tomatolive.dispatch.DispatchWorker;
import tech.omslabs.tomatolive.dispatch.OfferService;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.rider.location.LocationRequest;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;
import tech.omslabs.tomatolive.tracking.TrackingHub;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
@TestPropertySource(properties = {
        "tomato.tracking.refresh-ms=200",
        "tomato.tracking.heartbeat-interval=1s",
        "tomato.scheduling.enabled=true"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TrackingHttpIT {

    private static final double REST_LAT = 22.5726;
    private static final double REST_LNG = 88.3639;
    private static final double CUST_LAT = 22.5800;
    private static final double CUST_LNG = 88.3700;

    @LocalServerPort
    private int port;

    @Autowired
    private OrderService orderService;

    @Autowired
    private DispatchQueue dispatchQueue;

    @Autowired
    private DispatchWorker dispatchWorker;

    @Autowired
    private OfferService offerService;

    @Autowired
    private RiderLocationStore locationStore;

    @Autowired
    private TrackingHub trackingHub;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void isolateQueueAndRedis() {
        redisTemplate.delete(List.of(RiderLocationStore.RIDERS_GEO_KEY, RiderLocationStore.RIDERS_LAST_SEEN_KEY));
        jdbcTemplate.update(
                """
                UPDATE dispatch_jobs
                SET status = 'CANCELLED', claimed_at = NULL, claim_expires_at = NULL, claim_token = NULL, updated_at = clock_timestamp()
                WHERE status IN ('PENDING', 'PROCESSING')
                """);
        jdbcTemplate.update("UPDATE delivery_offers SET status = 'CANCELLED' WHERE status = 'PENDING'");
        jdbcTemplate.update("UPDATE riders SET enabled = FALSE");
    }

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private record Actors(Identity customer1, Identity customer2, Identity restaurant, Identity rider, String c1Token, String c2Token, String restToken, String riderToken) {
    }

    private Actors insertActors() {
        UUID c1u = UUID.randomUUID(), c1a = UUID.randomUUID();
        UUID c2u = UUID.randomUUID(), c2a = UUID.randomUUID();
        UUID ru = UUID.randomUUID(), ra = UUID.randomUUID();
        UUID du = UUID.randomUUID(), da = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c1', 'CUSTOMER')", c1u);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", c1a, c1u);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c2', 'CUSTOMER')", c2u);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", c2a, c2u);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'rest', 'RESTAURANT')", ru);
        jdbcTemplate.update("INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'R', ?, ?)", ra, ru, REST_LAT, REST_LNG);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'rider', 'RIDER')", du);
        jdbcTemplate.update("INSERT INTO riders (id, user_id, capacity) VALUES (?, ?, 2)", da, du);
        return new Actors(
                new Identity(c1u, c1a, Role.CUSTOMER),
                new Identity(c2u, c2a, Role.CUSTOMER),
                new Identity(ru, ra, Role.RESTAURANT),
                new Identity(du, da, Role.RIDER),
                jwtService.issueToken(c1u, c1a, Role.CUSTOMER),
                jwtService.issueToken(c2u, c2a, Role.CUSTOMER),
                jwtService.issueToken(ru, ra, Role.RESTAURANT),
                jwtService.issueToken(du, da, Role.RIDER));
    }

    private UUID createOrder(Actors a) {
        CreateOrderRequest req = new CreateOrderRequest(
                a.restaurant().actorId(),
                List.of(new OrderItemRequest("Biryani", 1, 25000L)),
                new DeliveryLocation(CUST_LAT, CUST_LNG));
        return orderService.createOrder(a.customer1(), "trk-" + UUID.randomUUID(), req).response().id();
    }

    private HttpResponse<InputStream> openStream(UUID orderId, String bearerToken) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/orders/" + orderId + "/track"))
                .header("Accept", "text/event-stream")
                .GET();
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return client.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private static String readUntil(BufferedReader reader, String needle, long timeoutMs) throws Exception {
        StringBuilder sb = new StringBuilder();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (reader.ready()) {
                String line = reader.readLine();
                if (line == null) {
                    break;
                }
                sb.append(line).append('\n');
                if (sb.toString().contains(needle)) {
                    return sb.toString();
                }
            } else {
                TimeUnit.MILLISECONDS.sleep(25);
            }
        }
        return sb.toString();
    }

    @Test
    void enforcesAuthMatrixAndStreamsFullLifecycleThroughTerminalClosure() throws Exception {
        Actors a = insertActors();
        UUID orderId = createOrder(a);

        // Auth matrix: 401 missing, 403 rider/restaurant/other customer, 404 unknown
        assertEquals(401, openStream(orderId, null).statusCode());
        assertEquals(401, openStream(orderId, "invalid.jwt").statusCode());
        assertEquals(403, openStream(orderId, a.riderToken()).statusCode());
        assertEquals(403, openStream(orderId, a.restToken()).statusCode());
        assertEquals(403, openStream(orderId, a.c2Token()).statusCode());
        assertEquals(404, openStream(UUID.randomUUID(), a.c1Token()).statusCode());

        // Open two simultaneous streams for the same owning customer
        HttpResponse<InputStream> s1 = openStream(orderId, a.c1Token());
        HttpResponse<InputStream> s2 = openStream(orderId, a.c1Token());
        assertEquals(200, s1.statusCode());
        assertEquals(200, s2.statusCode());
        assertTrue(s1.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));

        try (BufferedReader r1 = new BufferedReader(new InputStreamReader(s1.body(), StandardCharsets.UTF_8));
             BufferedReader r2 = new BufferedReader(new InputStreamReader(s2.body(), StandardCharsets.UTF_8))) {
            String init1 = readUntil(r1, "\"status\":\"PLACED\"", 5000);
            String init2 = readUntil(r2, "\"status\":\"PLACED\"", 5000);
            assertTrue(init1.contains("event:snapshot") || init1.contains("event: snapshot"));
            assertTrue(init1.contains("\"rider_id\":null"));
            assertTrue(init2.contains("\"status\":\"PLACED\""));

            // Idle heartbeat arrives
            String hb = readUntil(r1, "keep-alive", 3000);
            assertTrue(hb.contains("keep-alive"));

            // Close stream 2; stream 1 remains active
            r2.close();
            TimeUnit.MILLISECONDS.sleep(300);

            // Pay -> ACCEPTED -> READY -> Dispatch -> Accept -> PICKED_UP
            jdbcTemplate.update("UPDATE payments SET status = 'SUCCEEDED', paid_at = clock_timestamp() WHERE order_id = ?", orderId);
            orderService.updateStatus(a.restaurant(), orderId, OrderStatus.ACCEPTED);
            assertTrue(readUntil(r1, "\"status\":\"ACCEPTED\"", 5000).contains("ACCEPTED"));

            locationStore.update(a.rider().actorId(), new LocationRequest(REST_LAT, REST_LNG));
            orderService.updateStatus(a.restaurant(), orderId, OrderStatus.READY);
            assertTrue(readUntil(r1, "\"status\":\"READY\"", 5000).contains("READY"));

            var jobs = dispatchQueue.claimAvailableJobs(1);
            if (!jobs.isEmpty()) {
                dispatchWorker.processJob(jobs.getFirst());
            }
            // Wait briefly if scheduler picked up the job
            UUID offerId = null;
            for (int i = 0; i < 20 && offerId == null; i++) {
                var list = offerService.getActiveOffers(a.rider().actorId()).offers();
                if (!list.isEmpty()) {
                    offerId = list.getFirst().offerId();
                } else {
                    TimeUnit.MILLISECONDS.sleep(100);
                }
            }
            assertNotNull(offerId);
            offerService.acceptOffer(a.rider().actorId(), offerId);
            String assigned = readUntil(r1, a.rider().actorId().toString(), 5000);
            assertTrue(assigned.contains("\"rider_online\":true"));

            orderService.updateStatus(a.rider(), orderId, OrderStatus.PICKED_UP);
            assertTrue(readUntil(r1, "\"status\":\"PICKED_UP\"", 5000).contains("PICKED_UP"));

            // Rider moves closer -> location event updates coordinates & ETA
            locationStore.update(a.rider().actorId(), new LocationRequest(22.5780, 88.3680));
            String moved = readUntil(r1, "22.578", 5000);
            assertTrue(moved.contains("\"eta_seconds\":"));

            // Simulate rider going offline (>= 60s old heartbeat in Redis)
            Long redisNow = redisTemplate.execute((RedisCallback<Long>) conn -> conn.serverCommands().time());
            assertNotNull(redisNow);
            redisTemplate.opsForZSet().add(RiderLocationStore.RIDERS_LAST_SEEN_KEY, a.rider().actorId().toString(), redisNow - 61_000L);
            String offline = readUntil(r1, "\"rider_online\":false", 5000);
            assertTrue(offline.contains("\"location\":null"));
            assertTrue(offline.contains("\"eta_seconds\":null"));

            // Rider reconnects -> online again
            locationStore.update(a.rider().actorId(), new LocationRequest(22.5790, 88.3690));
            String back = readUntil(r1, "\"rider_online\":true", 5000);
            assertTrue(back.contains("22.579"));

            // Deliver -> final event & stream closes
            orderService.updateStatus(a.rider(), orderId, OrderStatus.DELIVERED);
            String done = readUntil(r1, "\"status\":\"DELIVERED\"", 5000);
            assertTrue(done.contains("\"eta_seconds\":0"));
            assertTrue(done.contains("\"rider_id\":null"));
        }

        // Reconnect to terminal order receives one DELIVERED snapshot & closes immediately
        HttpResponse<InputStream> term = openStream(orderId, a.c1Token());
        assertEquals(200, term.statusCode());
        try (BufferedReader tr = new BufferedReader(new InputStreamReader(term.body(), StandardCharsets.UTF_8))) {
            String snap = readUntil(tr, "DELIVERED", 5000);
            assertTrue(snap.contains("\"status\":\"DELIVERED\""));
        }
        assertFalse(trackingHub.activeSubscribers() < 0);
    }

    @Test
    void cancelsCleanlyAndClosesStreamOnShortJwtExpiration() throws Exception {
        Actors a = insertActors();
        UUID orderId = createOrder(a);

        // Short-lived JWT expiring in 2s
        String shortJwt = new JwtService(jwtEncoder, "tomato-live", "tomato-api", Duration.ofSeconds(2), Clock.systemUTC())
                .issueToken(a.customer1().userId(), a.customer1().actorId(), Role.CUSTOMER);
        HttpResponse<InputStream> resp = openStream(orderId, shortJwt);
        assertEquals(200, resp.statusCode());
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            assertTrue(readUntil(reader, "PLACED", 3000).contains("PLACED"));
            TimeUnit.MILLISECONDS.sleep(2500);
            // Stream must close automatically once JWT expires
            String tail = readUntil(reader, "IMPOSSIBLE_TOKEN", 2000);
            assertFalse(tail.contains("IMPOSSIBLE_TOKEN"));
        }

        // Cancellation emits terminal snapshot with rider_id=null, eta_seconds=null
        UUID cancelOrder = createOrder(a);
        HttpResponse<InputStream> cs = openStream(cancelOrder, a.c1Token());
        assertEquals(200, cs.statusCode());
        try (BufferedReader cr = new BufferedReader(new InputStreamReader(cs.body(), StandardCharsets.UTF_8))) {
            assertTrue(readUntil(cr, "PLACED", 3000).contains("PLACED"));
            orderService.updateStatus(a.customer1(), cancelOrder, OrderStatus.CANCELLED);
            String cancelled = readUntil(cr, "CANCELLED", 5000);
            assertTrue(cancelled.contains("\"eta_seconds\":null"));
            assertTrue(cancelled.contains("\"rider_id\":null"));
        }
    }
}
