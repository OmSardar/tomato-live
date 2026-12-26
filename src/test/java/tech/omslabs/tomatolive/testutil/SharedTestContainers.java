package tech.omslabs.tomatolive.testutil;

import java.util.Map;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Singleton Testcontainers PostgreSQL 17 and Redis 7.4 shared across all integration test contexts
 * within the Maven Failsafe JVM.
 *
 * Prevents cached Spring ApplicationContexts from retaining stale JDBC/Lettuce connections
 * to stopped per-class containers (eliminating SQLState 08001/08006, Connection closed prematurely,
 * and RejectedExecutionException on cross-class context reuse).
 * Containers are stopped automatically by Testcontainers Ryuk on JVM exit.
 */
public final class SharedTestContainers {

    public static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(DockerImageName.parse("postgres:17"));

    public static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    private SharedTestContainers() {
    }

    public static final class Initializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            Map<String, Object> props = Map.of(
                    "spring.datasource.url", POSTGRES.getJdbcUrl(),
                    "spring.datasource.username", POSTGRES.getUsername(),
                    "spring.datasource.password", POSTGRES.getPassword(),
                    "spring.data.redis.host", REDIS.getHost(),
                    "spring.data.redis.port", Integer.toString(REDIS.getMappedPort(6379)));
            context.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("sharedTestContainers", props));
        }
    }
}
