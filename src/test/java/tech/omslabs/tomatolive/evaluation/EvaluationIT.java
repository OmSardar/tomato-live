package tech.omslabs.tomatolive.evaluation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsRequest;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsResponse;
import tech.omslabs.tomatolive.evaluation.service.EvaluationService;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@SpringBootTest
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
@TestPropertySource(properties = "tomato.evaluation.enabled=true")
class EvaluationIT {

    @Autowired
    private EvaluationService evaluationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    void provisionsSmallBatchAndInitializesPostgresAndRedis() {
        CreateActorsRequest req = new CreateActorsRequest(
                2, 1, 2, new CreateActorsRequest.Coordinates(22.5726, 88.3639), 2);
        CreateActorsResponse res = evaluationService.createActors(req);

        assertEquals(2, res.riders().size());
        assertEquals(1, res.restaurants().size());
        assertEquals(2, res.customers().size());

        for (CreateActorsResponse.RiderActor rider : res.riders()) {
            Integer activeOrders = jdbcTemplate.queryForObject(
                    "SELECT active_orders FROM riders WHERE id = ? AND capacity = 2 AND enabled = TRUE",
                    Integer.class, rider.id());
            assertEquals(0, activeOrders);
            assertNotNull(redisTemplate.opsForGeo().position("riders:geo", rider.id().toString()));
            Double lastSeen = redisTemplate.opsForZSet().score("riders:last_seen", rider.id().toString());
            assertNotNull(lastSeen);
            assertTrue(lastSeen > 0);
        }
    }

    @Test
    void provisionsEvaluationScaleBatch() {
        CreateActorsRequest req = new CreateActorsRequest(
                100, 10, 300, new CreateActorsRequest.Coordinates(22.5726, 88.3639), 2);
        long startNs = System.nanoTime();
        CreateActorsResponse res = evaluationService.createActors(req);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;

        assertEquals(100, res.riders().size());
        assertEquals(10, res.restaurants().size());
        assertEquals(300, res.customers().size());
        assertTrue(elapsedMs >= 0);

        List<UUID> distinctRiderIds = res.riders().stream().map(CreateActorsResponse.RiderActor::id).distinct().toList();
        assertEquals(100, distinctRiderIds.size());
    }

    @Test
    void handlesZeroRiderRequestWithoutRedisError() {
        CreateActorsRequest req = new CreateActorsRequest(
                0, 1, 1, new CreateActorsRequest.Coordinates(22.5726, 88.3639), 2);
        CreateActorsResponse res = evaluationService.createActors(req);

        assertTrue(res.riders().isEmpty());
        assertEquals(1, res.restaurants().size());
        assertEquals(1, res.customers().size());
    }
}
