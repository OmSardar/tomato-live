package tech.omslabs.tomatolive.testutil;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * Generates an ephemeral, cryptographically secure 256-bit HS256 signing key once per test JVM.
 *
 * Lives exclusively under src/test/java (never packaged into the production JAR).
 * Using a static JVM-scoped key keeps Spring test-context caching intact and guarantees token
 * issuance and verification share the same key inside every test context.
 */
public final class TestJwtSecrets {

    public static final String SECRET = generateTestSecret();
    private static final String PROPERTY_NAME = "tomato.jwt.secret";

    private TestJwtSecrets() {
    }

    public static String generateTestSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Supplies tomato.jwt.secret when unset or blank (application.yml defaults ${JWT_SECRET:} to empty string),
     * while preserving any non-blank @TestPropertySource or @DynamicPropertySource override.
     */
    public static final class Initializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            String existing = context.getEnvironment().getProperty(PROPERTY_NAME);
            if (existing == null || existing.isBlank()) {
                context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("testJwtSecret", Map.of(PROPERTY_NAME, SECRET)));
            }
        }
    }
}
