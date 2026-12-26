package tech.omslabs.tomatolive;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import tech.omslabs.tomatolive.testutil.SharedTestContainers;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@SpringBootTest
@ActiveProfiles("test")
@ContextConfiguration(initializers = {TestJwtSecrets.Initializer.class, SharedTestContainers.Initializer.class})
class TomatoLiveApplicationTests {

    @Test
    void contextLoadsWithPostgresAndRedis() {
        // Verifies Spring context, Flyway migrations V1-V6, HikariCP, Redis, Security, and OpenAPI wiring.
    }
}
