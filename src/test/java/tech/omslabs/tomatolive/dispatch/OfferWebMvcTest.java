package tech.omslabs.tomatolive.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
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
import tech.omslabs.tomatolive.dispatch.OfferService.AcceptOfferResponse;
import tech.omslabs.tomatolive.dispatch.OfferService.OfferItem;
import tech.omslabs.tomatolive.dispatch.OfferService.OfferListResponse;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@WebMvcTest(OfferController.class)
@Import({SecurityConfig.class, JwtConfig.class, JwtService.class, CurrentUserService.class, GlobalExceptionHandler.class})
@ContextConfiguration(initializers = TestJwtSecrets.Initializer.class)
@TestPropertySource(properties = "tomato.evaluation.enabled=false")
class OfferWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private OfferService offerService;

    private String tokenFor(Role role, UUID actorId) {
        return "Bearer " + jwtService.issueToken(UUID.randomUUID(), actorId, role);
    }

    @Test
    void retrievesOffersAndEmptyListAndAcceptsOfferWithExactContract() throws Exception {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String token = tokenFor(Role.RIDER, riderId);

        when(offerService.getActiveOffers(riderId))
                .thenReturn(new OfferListResponse(List.of(new OfferItem(offerId, orderId))));
        mockMvc.perform(get("/api/riders/" + riderId + "/offers").header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers[0].offer_id").value(offerId.toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.data").doesNotExist());

        when(offerService.getActiveOffers(riderId)).thenReturn(new OfferListResponse(List.of()));
        mockMvc.perform(get("/api/riders/" + riderId + "/offers").header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers").isArray())
                .andExpect(jsonPath("$.offers.length()").value(0));

        when(offerService.acceptOffer(riderId, offerId))
                .thenReturn(new AcceptOfferResponse(orderId, riderId, offerId));
        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.rider_id").value(riderId.toString()))
                .andExpect(jsonPath("$.offer_id").value(offerId.toString()))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void enforcesOwnershipAndRolesAndMapsDispatchErrors() throws Exception {
        UUID riderA = UUID.randomUUID();
        UUID riderB = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();

        mockMvc.perform(get("/api/riders/" + riderA + "/offers"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        mockMvc.perform(post("/api/riders/" + riderA + "/offers/" + offerId + "/accept"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        mockMvc.perform(get("/api/riders/" + riderB + "/offers")
                        .header("Authorization", tokenFor(Role.RIDER, riderA)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));

        mockMvc.perform(post("/api/riders/" + riderB + "/offers/" + offerId + "/accept")
                        .header("Authorization", tokenFor(Role.RIDER, riderA)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));

        for (Role role : new Role[]{Role.CUSTOMER, Role.RESTAURANT, Role.ADMIN}) {
            mockMvc.perform(get("/api/riders/" + riderA + "/offers")
                            .header("Authorization", tokenFor(role, UUID.randomUUID())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        }

        verifyNoInteractions(offerService);

        when(offerService.acceptOffer(riderA, offerId)).thenThrow(DispatchErrors.offerExpired());
        mockMvc.perform(post("/api/riders/" + riderA + "/offers/" + offerId + "/accept")
                        .header("Authorization", tokenFor(Role.RIDER, riderA)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_EXPIRED"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());

        UUID offerId2 = UUID.randomUUID();
        when(offerService.acceptOffer(riderA, offerId2)).thenThrow(DispatchErrors.riderCapacityExceeded());
        mockMvc.perform(post("/api/riders/" + riderA + "/offers/" + offerId2 + "/accept")
                        .header("Authorization", tokenFor(Role.RIDER, riderA)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RIDER_CAPACITY_EXCEEDED"));
    }

    @Test
    void computesBoundedOverflowSafeExponentialBackoff() {
        DispatchQueue queue = new DispatchQueue(
                mock(JdbcTemplate.class),
                Duration.ofSeconds(15),
                Duration.ofSeconds(1),
                Duration.ofSeconds(10));

        assertEquals(1000L, queue.computeRetryDelayMs(1));
        assertEquals(2000L, queue.computeRetryDelayMs(2));
        assertEquals(4000L, queue.computeRetryDelayMs(3));
        assertEquals(8000L, queue.computeRetryDelayMs(4));
        assertEquals(10000L, queue.computeRetryDelayMs(5));
        assertEquals(10000L, queue.computeRetryDelayMs(1000));
        assertEquals(1000L, queue.computeRetryDelayMs(0));
    }
}
