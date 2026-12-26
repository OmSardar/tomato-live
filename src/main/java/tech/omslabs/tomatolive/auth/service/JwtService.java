package tech.omslabs.tomatolive.auth.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import tech.omslabs.tomatolive.auth.enums.Role;

@Service
public class JwtService {

    private final JwtEncoder jwtEncoder;
    private final String issuer;
    private final String audience;
    private final Duration tokenTtl;
    private final Clock clock;

    public JwtService(
            JwtEncoder jwtEncoder,
            @Value("${tomato.jwt.issuer:tomato-live}") String issuer,
            @Value("${tomato.jwt.audience:tomato-api}") String audience,
            @Value("${tomato.jwt.ttl:3600s}") Duration tokenTtl,
            Clock clock) {
        this.jwtEncoder = jwtEncoder;
        this.issuer = issuer;
        this.audience = audience;
        this.tokenTtl = tokenTtl;
        this.clock = clock;
    }

    public String issueToken(UUID userId, UUID actorId, Role role) {
        if (userId == null || actorId == null || role == null) {
            throw new IllegalArgumentException("userId, actorId, and role are required");
        }
        Instant now = Instant.now(clock);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(userId.toString())
                .audience(List.of(audience))
                .issuedAt(now)
                .expiresAt(now.plus(tokenTtl))
                .claim("actor_id", actorId.toString())
                .claim("role", role.name())
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }
}
