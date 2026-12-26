package tech.omslabs.tomatolive.tracking;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.common.exception.GlobalExceptionHandler;
import tech.omslabs.tomatolive.config.JwtConfig;
import tech.omslabs.tomatolive.config.SecurityConfig;
import tech.omslabs.tomatolive.order.OrderErrors;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;
import tech.omslabs.tomatolive.tracking.TrackingReader.TrackingSnapshot;

@WebMvcTest(TrackingController.class)
@Import({SecurityConfig.class, JwtConfig.class, JwtService.class, CurrentUserService.class, GlobalExceptionHandler.class})
@ContextConfiguration(initializers = TestJwtSecrets.Initializer.class)
@TestPropertySource(properties = "tomato.evaluation.enabled=false")
class TrackingWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private TrackingReader trackingReader;

    @MockitoBean
    private TrackingHub trackingHub;

    private String tokenFor(Role role, UUID actorId) {
        return "Bearer " + jwtService.issueToken(UUID.randomUUID(), actorId, role);
    }

    @Test
    void enforcesStrictCustomerOwnershipAndReturnsJsonErrorsEvenWithEventStreamAccept() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID otherCustomer = UUID.randomUUID();

        // Missing JWT -> 401
        mockMvc.perform(get("/api/orders/" + orderId + "/track").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        // Non-customer roles -> 403
        for (Role role : new Role[]{Role.RESTAURANT, Role.RIDER, Role.ADMIN}) {
            mockMvc.perform(get("/api/orders/" + orderId + "/track")
                            .header("Authorization", tokenFor(role, UUID.randomUUID()))
                            .accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        }

        // Cross-customer -> 403 JSON (not 406!)
        when(trackingReader.loadForCustomer(orderId, otherCustomer)).thenThrow(OrderErrors.accessDenied());
        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", tokenFor(Role.CUSTOMER, otherCustomer))
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));

        // Unknown order -> 404 JSON
        UUID missingOrder = UUID.randomUUID();
        when(trackingReader.loadForCustomer(missingOrder, ownerId)).thenThrow(OrderErrors.orderNotFound());
        mockMvc.perform(get("/api/orders/" + missingOrder + "/track")
                        .header("Authorization", tokenFor(Role.CUSTOMER, ownerId))
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));

        verifyNoInteractions(trackingHub);
    }

    @Test
    void setsAntiBufferingAndNoStoreHeadersForAuthorizedOwner() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        TrackingSnapshot snap = new TrackingSnapshot(orderId, OrderStatus.PLACED, null, null, null, null);
        SseEmitter emitter = new SseEmitter(5_000L);
        emitter.complete();

        when(trackingReader.loadForCustomer(orderId, ownerId)).thenReturn(snap);
        when(trackingHub.subscribe(eq(orderId), eq(ownerId), any(), eq(snap))).thenReturn(emitter);

        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", tokenFor(Role.CUSTOMER, ownerId))
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store, no-transform"))
                .andExpect(header().string("X-Accel-Buffering", "no"));
    }
}
