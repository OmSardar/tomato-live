package tech.omslabs.tomatolive.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.config.JwtConfig;

class JwtConfigTest {

    // Test-only 32-byte keys (never used outside unit tests).
    private static final String TEST_SECRET = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final String OTHER_SECRET = Base64.getEncoder()
            .encodeToString("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8));
    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T10:00:00Z");

    private Clock clock;
    private JwtConfig jwtConfig;
    private JwtEncoder encoder;
    private JwtDecoder decoder;
    private JwtService jwtService;
    private CurrentUserService currentUserService;

    @BeforeEach
    void setUp() {
        clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        jwtConfig = new JwtConfig();
        SecretKey key = jwtConfig.jwtSecretKey(TEST_SECRET);
        encoder = jwtConfig.jwtEncoder(key);
        decoder = jwtConfig.jwtDecoder(key, "tomato-live", "tomato-api", Duration.ofSeconds(30), clock);
        jwtService = new JwtService(encoder, "tomato-live", "tomato-api", Duration.ofHours(1), clock);
        currentUserService = new CurrentUserService();
    }

    @Test
    void roundTripsAllFourRolesWithDistinctUserAndActorIds() {
        for (Role role : Role.values()) {
            UUID userId = UUID.randomUUID();
            UUID actorId = UUID.randomUUID();
            String token = jwtService.issueToken(userId, actorId, role);
            Jwt jwt = decoder.decode(token);
            CurrentUserService.Identity identity = currentUserService.from(jwt);
            assertEquals(userId, identity.userId());
            assertEquals(actorId, identity.actorId());
            assertEquals(role, identity.role());
            currentUserService.requireOwner(jwt, role, actorId);
        }
    }

    @Test
    void rejectsWrongSignature() {
        JwtEncoder otherEncoder = new NimbusJwtEncoder(new ImmutableSecret<>(
                new SecretKeySpec(Base64.getDecoder().decode(OTHER_SECRET), "HmacSHA256")));
        String token = new JwtService(otherEncoder, "tomato-live", "tomato-api", Duration.ofHours(1), clock)
                .issueToken(UUID.randomUUID(), UUID.randomUUID(), Role.CUSTOMER);
        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void rejectsWrongIssuer() {
        String token = encodeCustom("other-issuer", List.of("tomato-api"), FIXED_NOW.plusSeconds(3600),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "CUSTOMER");
        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void rejectsWrongAudience() {
        String token = encodeCustom("tomato-live", List.of("other-api"), FIXED_NOW.plusSeconds(3600),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "CUSTOMER");
        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void rejectsExpiredToken() {
        JwtClaimsSet expired = JwtClaimsSet.builder()
                .issuer("tomato-live")
                .subject(UUID.randomUUID().toString())
                .audience(List.of("tomato-api"))
                .issuedAt(FIXED_NOW.minusSeconds(3600))
                .expiresAt(FIXED_NOW.minusSeconds(120))
                .claim("actor_id", UUID.randomUUID().toString())
                .claim("role", "RIDER")
                .build();
        String token = encoder.encode(JwtEncoderParametersHelper.wrap(expired)).getTokenValue();
        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void rejectsMissingExpiration() {
        String token = encodeCustom("tomato-live", List.of("tomato-api"), null,
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "RIDER");
        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void rejectsMissingAndInvalidClaims() {
        String badSub = encodeCustom("tomato-live", List.of("tomato-api"), FIXED_NOW.plusSeconds(3600),
                "not-a-uuid", UUID.randomUUID().toString(), "CUSTOMER");
        String badActor = encodeCustom("tomato-live", List.of("tomato-api"), FIXED_NOW.plusSeconds(3600),
                UUID.randomUUID().toString(), "bad-actor", "CUSTOMER");
        String unknownRole = encodeCustom("tomato-live", List.of("tomato-api"), FIXED_NOW.plusSeconds(3600),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "SUPERADMIN");
        JwtClaimsSet missingRole = JwtClaimsSet.builder()
                .issuer("tomato-live")
                .subject(UUID.randomUUID().toString())
                .audience(List.of("tomato-api"))
                .issuedAt(FIXED_NOW)
                .expiresAt(FIXED_NOW.plusSeconds(3600))
                .claim("actor_id", UUID.randomUUID().toString())
                .build();
        String missingRoleToken = encoder.encode(JwtEncoderParametersHelper.wrap(missingRole)).getTokenValue();

        assertThrows(JwtException.class, () -> decoder.decode(badSub));
        assertThrows(JwtException.class, () -> decoder.decode(badActor));
        assertThrows(JwtException.class, () -> decoder.decode(unknownRole));
        assertThrows(JwtException.class, () -> decoder.decode(missingRoleToken));
    }

    @Test
    void rejectsInvalidSecretEncodingAndLength() {
        assertThrows(IllegalStateException.class, () -> JwtConfig.parseAndValidateSecret(""));
        assertThrows(IllegalStateException.class, () -> JwtConfig.parseAndValidateSecret("%%%invalid%%%"));
        String shortKey = Base64.getEncoder().encodeToString("too-short".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalStateException.class, () -> JwtConfig.parseAndValidateSecret(shortKey));
    }

    @Test
    void rejectsWrongOwnershipAndWrongRole() {
        UUID userId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        Jwt jwt = decoder.decode(jwtService.issueToken(userId, actorId, Role.CUSTOMER));

        assertThrows(AccessDeniedException.class, () -> currentUserService.requireOwner(jwt, Role.CUSTOMER, UUID.randomUUID()));
        assertThrows(AccessDeniedException.class, () -> currentUserService.requireOwner(jwt, Role.RIDER, actorId));
    }

    private String encodeCustom(String iss, List<String> aud, Instant exp, String sub, String actorId, String role) {
        JwtClaimsSet.Builder b = JwtClaimsSet.builder()
                .issuer(iss)
                .subject(sub)
                .audience(aud)
                .issuedAt(FIXED_NOW)
                .claim("actor_id", actorId)
                .claim("role", role);
        if (exp != null) {
            b.expiresAt(exp);
        }
        return encoder.encode(JwtEncoderParametersHelper.wrap(b.build())).getTokenValue();
    }

    private static final class JwtEncoderParametersHelper {
        static org.springframework.security.oauth2.jwt.JwtEncoderParameters wrap(JwtClaimsSet claims) {
            return org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(
                    JwsHeader.with(MacAlgorithm.HS256).build(), claims);
        }
    }
}
