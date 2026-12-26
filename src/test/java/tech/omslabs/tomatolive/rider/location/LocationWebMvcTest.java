package tech.omslabs.tomatolive.rider.location;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.common.exception.GlobalExceptionHandler;
import tech.omslabs.tomatolive.config.JwtConfig;
import tech.omslabs.tomatolive.config.SecurityConfig;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@WebMvcTest(LocationController.class)
@Import({SecurityConfig.class, JwtConfig.class, JwtService.class, CurrentUserService.class, GlobalExceptionHandler.class})
@ContextConfiguration(initializers = TestJwtSecrets.Initializer.class)
@TestPropertySource(properties = "tomato.evaluation.enabled=false")
class LocationWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private RiderLocationStore locationStore;

    private String tokenFor(Role role, UUID actorId) {
        return "Bearer " + jwtService.issueToken(UUID.randomUUID(), actorId, role);
    }

    @Test
    void allowsSelfRiderUpdateAndReturnsRedisTimestamp() throws Exception {
        UUID riderId = UUID.randomUUID();
        Instant ts = Instant.parse("2026-12-25T13:30:00.123Z");
        when(locationStore.update(eq(riderId), any(LocationRequest.class))).thenReturn(ts);

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", tokenFor(Role.RIDER, riderId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":22.5726,\"lng\":88.3639}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated_at").value("2026-12-25T13:30:00.123Z"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void enforcesFullAuthorizationMatrixOnLocationEndpoint() throws Exception {
        UUID riderA = UUID.randomUUID();
        UUID riderB = UUID.randomUUID();
        String validBody = "{\"lat\":22.5726,\"lng\":88.3639}";

        // Unauthenticated -> 401
        mockMvc.perform(post("/api/riders/" + riderA + "/location")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        // Wrong rider -> 403
        mockMvc.perform(post("/api/riders/" + riderB + "/location")
                        .header("Authorization", tokenFor(Role.RIDER, riderA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));

        // Customer, Restaurant, Admin -> 403
        for (Role role : new Role[]{Role.CUSTOMER, Role.RESTAURANT, Role.ADMIN}) {
            mockMvc.perform(post("/api/riders/" + riderA + "/location")
                            .header("Authorization", tokenFor(role, UUID.randomUUID()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(validBody))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        }

        verifyNoInteractions(locationStore);
    }

    @Test
    void rejectsInvalidCoordinatesMissingFieldsBadUuidAndMapsRedisOutageTo503() throws Exception {
        UUID riderId = UUID.randomUUID();
        String riderToken = tokenFor(Role.RIDER, riderId);

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":89.0,\"lng\":88.3639}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_COORDINATES"));

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":22.5726}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_COORDINATES"));

        mockMvc.perform(post("/api/riders/not-a-uuid/location")
                        .header("Authorization", riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":22.5726,\"lng\":88.3639}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        when(locationStore.update(eq(riderId), any(LocationRequest.class)))
                .thenThrow(new RedisConnectionFailureException("Connection refused"));

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":22.5726,\"lng\":88.3639}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @Test
    void validatesCoordinateBoundsAndCleanupResilience() {
        assertDoesNotThrow(() -> RiderLocationStore.validateCoordinates(85.05112878, 180.0));
        assertDoesNotThrow(() -> RiderLocationStore.validateCoordinates(-85.05112878, -180.0));
        assertThrows(IllegalArgumentException.class, () -> RiderLocationStore.validateCoordinates(85.05112879, 0.0));
        assertThrows(IllegalArgumentException.class, () -> RiderLocationStore.validateCoordinates(0.0, 180.0001));
        assertThrows(IllegalArgumentException.class, () -> RiderLocationStore.validateCoordinates(Double.NaN, 0.0));
        assertThrows(IllegalArgumentException.class, () -> RiderLocationStore.validateCoordinates(Double.POSITIVE_INFINITY, 0.0));

        doThrow(new RedisConnectionFailureException("temp")).when(locationStore).cleanup();
        LocationCleanup cleanup = new LocationCleanup(locationStore);
        assertDoesNotThrow(cleanup::purgeStaleLocations);
        assertDoesNotThrow(cleanup::purgeStaleLocations);
        verify(locationStore, org.mockito.Mockito.times(2)).cleanup();
    }
}
