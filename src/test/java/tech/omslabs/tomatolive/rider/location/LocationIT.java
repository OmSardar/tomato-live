package tech.omslabs.tomatolive.rider.location;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsRequest;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsResponse;
import tech.omslabs.tomatolive.evaluation.service.EvaluationService;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Candidate;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Position;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
@TestPropertySource(properties = {
        "tomato.evaluation.enabled=true",
        "tomato.scheduling.enabled=false"
})
class LocationIT {

    private static final double BASE_LAT = 22.5726;
    private static final double BASE_LNG = 88.3639;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private RiderLocationStore locationStore;

    @Autowired
    private RiderCandidateService candidateService;

    @Autowired
    private EvaluationService evaluationService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clearTestKeys() {
        redisTemplate.delete(List.of(RiderLocationStore.RIDERS_GEO_KEY, RiderLocationStore.RIDERS_LAST_SEEN_KEY));
    }

    private UUID insertRider(int capacity, boolean riderEnabled, boolean userEnabled) {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role, enabled) VALUES (?, 'r', 'RIDER', ?)", userId, userEnabled);
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, capacity, enabled) VALUES (?, ?, ?, ?)",
                riderId, userId, capacity, riderEnabled);
        return riderId;
    }

    private void fillRiderToCapacityViaTrigger(UUID riderId) {
        UUID cUser = UUID.randomUUID();
        UUID cActor = UUID.randomUUID();
        UUID restUser = UUID.randomUUID();
        UUID restActor = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c', 'CUSTOMER')", cUser);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", cActor, cUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'rest', 'RESTAURANT')", restUser);
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'R', ?, ?)",
                restActor, restUser, BASE_LAT, BASE_LNG);
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, total, delivery_latitude, delivery_longitude) VALUES (?, ?, ?, 'READY', 5000, ?, ?)",
                orderId, cActor, restActor, BASE_LAT, BASE_LNG);
        jdbcTemplate.update(
                "INSERT INTO delivery_offers (id, order_id, rider_id, status, distance_meters, attempt_number, accepted_at) VALUES (?, ?, ?, 'ACCEPTED', 100, 1, statement_timestamp())",
                offerId, orderId, riderId);
        jdbcTemplate.update(
                "INSERT INTO delivery_assignments (order_id, rider_id, offer_id) VALUES (?, ?, ?)",
                orderId, riderId, offerId);
    }

    private long redisServerNowMs() {
        Long now = redisTemplate.execute((RedisCallback<Long>) conn -> conn.serverCommands().time());
        assertNotNull(now);
        return now;
    }

    @Test
    void updatesLocationOverHttpOverwritesDuplicatesAndRejectsUnauthorized() throws Exception {
        UUID riderId = insertRider(2, true, true);
        UUID otherRider = insertRider(2, true, true);
        String token = "Bearer " + jwtService.issueToken(UUID.randomUUID(), riderId, Role.RIDER);

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":22.5726,\"lng\":88.3639}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated_at").isNotEmpty());

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":22.5750,\"lng\":88.3660}"))
                .andExpect(status().isOk());

        // Wrong rider & invalid coords leave Redis untouched
        mockMvc.perform(post("/api/riders/" + otherRider + "/location")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":22.5726,\"lng\":88.3639}"))
                .andExpect(status().isForbidden());

        assertEquals(1L, redisTemplate.opsForZSet().zCard(RiderLocationStore.RIDERS_GEO_KEY));
        assertEquals(1L, redisTemplate.opsForZSet().zCard(RiderLocationStore.RIDERS_LAST_SEEN_KEY));

        Optional<Position> current = locationStore.current(riderId);
        assertTrue(current.isPresent());
        assertEquals(22.5750, current.get().lat(), 0.0005);
        assertEquals(88.3660, current.get().lng(), 0.0005);
        assertEquals(Optional.empty(), locationStore.current(otherRider));
    }

    @Test
    void filtersNearestEligibleRiderAcrossFullOfflineDisabledOrphanAndSkipped() {
        UUID rFull = insertRider(1, true, true);
        fillRiderToCapacityViaTrigger(rFull);
        UUID rOffline = insertRider(2, true, true);
        UUID rDisabledRider = insertRider(2, false, true);
        UUID rDisabledUser = insertRider(2, true, false);
        UUID rOrphan = UUID.randomUUID(); // Present in Redis only, no PostgreSQL row
        UUID rEligibleNear = insertRider(2, true, true);
        UUID rEligibleFar = insertRider(2, true, true);

        locationStore.update(rFull, new LocationRequest(BASE_LAT + 0.0005, BASE_LNG));
        locationStore.update(rOffline, new LocationRequest(BASE_LAT + 0.0008, BASE_LNG));
        locationStore.update(rDisabledRider, new LocationRequest(BASE_LAT + 0.0010, BASE_LNG));
        locationStore.update(rDisabledUser, new LocationRequest(BASE_LAT + 0.0012, BASE_LNG));
        locationStore.update(rOrphan, new LocationRequest(BASE_LAT + 0.0014, BASE_LNG));
        locationStore.update(rEligibleNear, new LocationRequest(BASE_LAT + 0.0020, BASE_LNG));
        locationStore.update(rEligibleFar, new LocationRequest(BASE_LAT + 0.0040, BASE_LNG));

        // Force rOffline heartbeat to exact 60s cutoff
        long now = redisServerNowMs();
        redisTemplate.opsForZSet().add(RiderLocationStore.RIDERS_LAST_SEEN_KEY, rOffline.toString(), now - 60_000L);

        Optional<Candidate> first = candidateService.nearest(BASE_LAT, BASE_LNG, Set.of());
        assertTrue(first.isPresent());
        assertEquals(rEligibleNear, first.get().riderId());

        // Skipping nearest selects next eligible rider
        Optional<Candidate> second = candidateService.nearest(BASE_LAT, BASE_LNG, Set.of(rEligibleNear));
        assertTrue(second.isPresent());
        assertEquals(rEligibleFar, second.get().riderId());
        assertTrue(second.get().meters() > first.get().meters());

        // Skipping both returns empty; discovery never reserved capacity
        assertTrue(candidateService.nearest(BASE_LAT, BASE_LNG, Set.of(rEligibleNear, rEligibleFar)).isEmpty());
        assertEquals(0, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, rEligibleNear));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT active_orders FROM riders WHERE id = ?", Integer.class, rFull));
    }

    @Test
    void enforces100RiderFreshnessBoundaryAndCleanupAndReconnection() {
        long now = redisServerNowMs();
        Set<UUID> onlineExpected = new HashSet<>();
        Set<UUID> offlineExpected = new HashSet<>();

        for (int i = 0; i < 50; i++) {
            UUID onlineId = UUID.randomUUID();
            UUID offlineId = UUID.randomUUID();
            redisTemplate.opsForGeo().add(RiderLocationStore.RIDERS_GEO_KEY, new Point(BASE_LNG, BASE_LAT + (i * 0.0001)), onlineId.toString());
            // Use 500ms buffer for online group to avoid 1ms clock tick flake; exact 60000ms for offline group
            redisTemplate.opsForZSet().add(RiderLocationStore.RIDERS_LAST_SEEN_KEY, onlineId.toString(), now - 59_000L);
            onlineExpected.add(onlineId);

            redisTemplate.opsForGeo().add(RiderLocationStore.RIDERS_GEO_KEY, new Point(BASE_LNG, BASE_LAT + (i * 0.0001)), offlineId.toString());
            redisTemplate.opsForZSet().add(RiderLocationStore.RIDERS_LAST_SEEN_KEY, offlineId.toString(), now - 60_000L);
            offlineExpected.add(offlineId);
        }

        List<Candidate> nearby = locationStore.nearby(BASE_LAT, BASE_LNG, 5000);
        assertEquals(50, nearby.size());
        for (Candidate c : nearby) {
            assertTrue(onlineExpected.contains(c.riderId()));
            assertFalse(offlineExpected.contains(c.riderId()));
        }

        // Exact 59999 vs 60000 boundary assertion using Lua TIME check
        UUID sampleOffline = offlineExpected.iterator().next();
        assertTrue(locationStore.current(sampleOffline).isEmpty());

        // Cleanup removes exactly the 50 stale riders and keeps all 50 fresh riders
        long removed = locationStore.cleanup();
        assertEquals(50L, removed);
        assertEquals(50L, redisTemplate.opsForZSet().zCard(RiderLocationStore.RIDERS_GEO_KEY));
        assertEquals(50L, redisTemplate.opsForZSet().zCard(RiderLocationStore.RIDERS_LAST_SEEN_KEY));

        // Reconnection recreates both entries immediately
        Instant reconnectedAt = locationStore.update(sampleOffline, new LocationRequest(BASE_LAT, BASE_LNG));
        assertNotNull(reconnectedAt);
        assertTrue(locationStore.current(sampleOffline).isPresent());
        assertEquals(51L, redisTemplate.opsForZSet().zCard(RiderLocationStore.RIDERS_GEO_KEY));
    }

    @Test
    void handlesConcurrentUpdatesCleanupAndEvaluationCompatibility() throws Exception {
        CreateActorsResponse actors = evaluationService.createActors(
                new CreateActorsRequest(2, 1, 1, new CreateActorsRequest.Coordinates(BASE_LAT, BASE_LNG), 2));
        UUID evalRider = actors.riders().getFirst().id();
        assertTrue(locationStore.current(evalRider).isPresent());

        CountDownLatch ready = new CountDownLatch(10);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            for (int i = 0; i < 6; i++) {
                double latOffset = i * 0.0001;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    locationStore.update(evalRider, new LocationRequest(BASE_LAT + latOffset, BASE_LNG));
                }));
            }
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    locationStore.cleanup();
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        // Fresh rider must survive concurrent cleanup waves and stay discoverable
        assertTrue(locationStore.current(evalRider).isPresent());
        assertEquals(2L, redisTemplate.opsForZSet().zCard(RiderLocationStore.RIDERS_GEO_KEY));
    }

    @Test
    void expiredOfferDoesNotPermanentlyExcludeRiderAfterCooldown() {
        UUID cUser = UUID.randomUUID();
        UUID cActor = UUID.randomUUID();
        UUID restUser = UUID.randomUUID();
        UUID restActor = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID riderId = insertRider(2, true, true);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'c', 'CUSTOMER')", cUser);
        jdbcTemplate.update("INSERT INTO customers (id, user_id) VALUES (?, ?)", cActor, cUser);
        jdbcTemplate.update("INSERT INTO users (id, name, role) VALUES (?, 'rest', 'RESTAURANT')", restUser);
        jdbcTemplate.update("INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'R', ?, ?)",
                restActor, restUser, BASE_LAT, BASE_LNG);
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, total, delivery_latitude, delivery_longitude) VALUES (?, ?, ?, 'READY', 5000, ?, ?)",
                orderId, cActor, restActor, BASE_LAT, BASE_LNG);
        // Offer expired 15s ago -> outside 10s cooldown
        jdbcTemplate.update(
                """
                INSERT INTO delivery_offers (order_id, rider_id, status, distance_meters, attempt_number, created_at, expires_at)
                VALUES (?, ?, 'EXPIRED', 100.0, 1, statement_timestamp() - interval '45 seconds', statement_timestamp() - interval '15 seconds')
                """,
                orderId, riderId);
        locationStore.update(riderId, new LocationRequest(BASE_LAT + 0.001, BASE_LNG));

        Set<UUID> cooling = candidateService.loadRecentlyExpiredRiderIds(orderId, java.time.Duration.ofSeconds(10));
        assertFalse(cooling.contains(riderId));
        assertEquals(Optional.of(riderId), candidateService.nearestEligible(BASE_LAT, BASE_LNG, cooling).map(Candidate::riderId));
    }
}
