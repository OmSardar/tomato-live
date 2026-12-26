package tech.omslabs.tomatolive.config;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import tech.omslabs.tomatolive.auth.enums.Role;

@Configuration
public class JwtConfig {

    private static final int MIN_KEY_BYTES = 32;

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public SecretKey jwtSecretKey(@Value("${tomato.jwt.secret:}") String base64Secret) {
        return parseAndValidateSecret(base64Secret);
    }

    @Bean
    public JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtSecretKey));
    }

    @Bean
    public JwtDecoder jwtDecoder(
            SecretKey jwtSecretKey,
            @Value("${tomato.jwt.issuer:tomato-live}") String issuer,
            @Value("${tomato.jwt.audience:tomato-api}") String audience,
            @Value("${tomato.jwt.clock-skew:30s}") Duration clockSkew,
            Clock clock) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSecretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(buildValidator(issuer, audience, clockSkew, clock));
        return decoder;
    }

    public static SecretKey parseAndValidateSecret(String base64Secret) {
        if (base64Secret == null || base64Secret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET must be configured with at least 32 Base64-encoded random bytes.");
        }
        final byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(base64Secret.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("JWT_SECRET is not valid Base64.");
        }
        if (keyBytes.length < MIN_KEY_BYTES) {
            throw new IllegalStateException("JWT_SECRET must decode to at least 32 bytes (256 bits).");
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    private static final Duration MAX_CLOCK_SKEW = Duration.ofMinutes(5);

    public static OAuth2TokenValidator<Jwt> buildValidator(
            String issuer,
            String audience,
            Duration clockSkew,
            Clock clock) {
        if (clockSkew == null || clockSkew.isNegative() || clockSkew.compareTo(MAX_CLOCK_SKEW) > 0) {
            throw new IllegalStateException("tomato.jwt.clock-skew must be between 0s and 5m.");
        }
        JwtTimestampValidator timestampValidator = new JwtTimestampValidator(clockSkew);
        timestampValidator.setClock(clock);
        OAuth2TokenValidator<Jwt> issuerValidator = new JwtIssuerValidator(issuer);
        OAuth2TokenValidator<Jwt> strictClaimsValidator = jwt -> validateRequiredClaims(jwt, audience);
        return new DelegatingOAuth2TokenValidator<>(timestampValidator, issuerValidator, strictClaimsValidator);
    }

    private static OAuth2TokenValidatorResult validateRequiredClaims(Jwt jwt, String expectedAudience) {
        if (jwt.getExpiresAt() == null) {
            return failure("exp claim is required");
        }
        List<String> audiences = jwt.getAudience();
        if (audiences == null || !audiences.contains(expectedAudience)) {
            return failure("Invalid or missing aud claim");
        }
        if (!isValidUuid(jwt.getSubject())) {
            return failure("sub claim must be a valid UUID");
        }
        Object actorClaim = jwt.getClaims().get("actor_id");
        if (!(actorClaim instanceof String actorId) || !isValidUuid(actorId)) {
            return failure("actor_id claim must be a valid UUID string");
        }
        Object roleClaim = jwt.getClaims().get("role");
        if (!(roleClaim instanceof String roleName) || !isKnownRole(roleName)) {
            return failure("role claim must be a valid Role");
        }
        return OAuth2TokenValidatorResult.success();
    }

    private static boolean isValidUuid(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isKnownRole(String value) {
        try {
            Role.valueOf(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static OAuth2TokenValidatorResult failure(String description) {
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", description, null));
    }
}
