package tech.omslabs.tomatolive.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tech.omslabs.tomatolive.auth.controller.IdentityController;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.common.exception.GlobalExceptionHandler;
import tech.omslabs.tomatolive.config.JwtConfig;
import tech.omslabs.tomatolive.config.SecurityConfig;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@WebMvcTest(IdentityController.class)
@Import({SecurityConfig.class, JwtConfig.class, JwtService.class, CurrentUserService.class, GlobalExceptionHandler.class})
@ContextConfiguration(initializers = TestJwtSecrets.Initializer.class)
@TestPropertySource(properties = "tomato.evaluation.enabled=false")
class IdentityAndSecurityWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Test
    void authenticatesCustomerRestaurantAndRider() throws Exception {
        for (Role role : new Role[]{Role.CUSTOMER, Role.RESTAURANT, Role.RIDER}) {
            UUID userId = UUID.randomUUID();
            UUID actorId = UUID.randomUUID();
            String token = jwtService.issueToken(userId, actorId, role);

            mockMvc.perform(get("/api/me").header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.user_id").value(userId.toString()))
                    .andExpect(jsonPath("$.actor_id").value(actorId.toString()))
                    .andExpect(jsonPath("$.role").value(role.name()));
        }
    }

    @Test
    void rejectsMissingInvalidAndExpiredTokensWithApiError() throws Exception {
        mockMvc.perform(get("/api/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"))
                .andExpect(jsonPath("$.path").value("/api/me"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());

        mockMvc.perform(get("/api/me").header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        Clock pastClock = Clock.fixed(Instant.now().minusSeconds(7200), java.time.ZoneOffset.UTC);
        String expired = new JwtService(jwtEncoder, "tomato-live", "tomato-api", Duration.ofSeconds(60), pastClock)
                .issueToken(UUID.randomUUID(), UUID.randomUUID(), Role.CUSTOMER);
        mockMvc.perform(get("/api/me").header("Authorization", "Bearer " + expired))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));
    }

    @Test
    void enforcesAdminRoleOnAdminEndpoint() throws Exception {
        String customerToken = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), Role.CUSTOMER);
        mockMvc.perform(get("/api/admin/me").header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));

        UUID adminUser = UUID.randomUUID();
        UUID adminActor = UUID.randomUUID();
        String adminToken = jwtService.issueToken(adminUser, adminActor, Role.ADMIN);
        mockMvc.perform(get("/api/admin/me").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user_id").value(adminUser.toString()))
                .andExpect(jsonPath("$.role").value("ADMIN"));
    }

    @Test
    void blocksEvaluationEndpointWhenDisabled() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":22.5726,\"lng\":88.3639},\"rider_capacity\":2}"))
                .andExpect(status().isUnauthorized());

        String customerToken = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), Role.CUSTOMER);
        mockMvc.perform(post("/api/eval/actors")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":22.5726,\"lng\":88.3639},\"rider_capacity\":2}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
    }
}
