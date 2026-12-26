package tech.omslabs.tomatolive.support;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.common.exception.GlobalExceptionHandler;
import tech.omslabs.tomatolive.config.JwtConfig;
import tech.omslabs.tomatolive.config.SecurityConfig;
import tech.omslabs.tomatolive.order.OrderErrors;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.support.DelayPolicy.DelayEvidence;
import tech.omslabs.tomatolive.support.DelayPolicy.DelayReason;
import tech.omslabs.tomatolive.support.DelayPolicy.RiderConnectivity;
import tech.omslabs.tomatolive.support.OrderTools.OrderFacts;
import tech.omslabs.tomatolive.support.ToolRouter.RouteDecision;
import tech.omslabs.tomatolive.support.ToolRouter.SupportTool;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@WebMvcTest(SupportController.class)
@Import({
        SecurityConfig.class,
        JwtConfig.class,
        JwtService.class,
        CurrentUserService.class,
        GlobalExceptionHandler.class,
        SupportService.class
})
@ContextConfiguration(initializers = TestJwtSecrets.Initializer.class)
@TestPropertySource(properties = "tomato.evaluation.enabled=false")
class SupportWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private OrderTools orderTools;

    @MockitoBean
    private ToolRouter toolRouter;

    @MockitoBean
    private SupportRateLimit supportRateLimit;

    private String tokenFor(Role role, UUID actorId) {
        return "Bearer " + jwtService.issueToken(UUID.randomUUID(), actorId, role);
    }

    @Test
    void enforcesAuthorizationMatrixAndValidationWithoutCallingProvider() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID otherCustomer = UUID.randomUUID();

        // Missing JWT -> 401
        mockMvc.perform(post("/api/support/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        // Non-customer roles rejected on /api/support/ask -> 403
        for (Role role : new Role[]{Role.RIDER, Role.RESTAURANT, Role.ADMIN}) {
            mockMvc.perform(post("/api/support/ask")
                            .header("Authorization", tokenFor(role, UUID.randomUUID()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        }

        // Validation errors rejected BEFORE contacting Gemini
        String tooLong = "a".repeat(501);
        for (String badJson : new String[]{
                "{}",
                "{\"order_id\":\"not-a-uuid\",\"question\":\"Where is my order?\"}",
                "{\"order_id\":\"" + orderId + "\",\"question\":\"\"}",
                "{\"order_id\":\"" + orderId + "\",\"question\":\"   \"}",
                "{\"order_id\":\"" + orderId + "\",\"question\":\"" + tooLong + "\"}"
        }) {
            mockMvc.perform(post("/api/support/ask")
                            .header("Authorization", tokenFor(Role.CUSTOMER, ownerId))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badJson))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }

        // Cross-customer order -> 404 (not 403) and zero provider calls
        doThrow(OrderErrors.orderNotFound()).when(orderTools).authorize(orderId, otherCustomer);
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", tokenFor(Role.CUSTOMER, otherCustomer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));

        // Non-admin roles denied on /api/admin/orders/{id}/delay -> 403
        for (Role role : new Role[]{Role.CUSTOMER, Role.RIDER, Role.RESTAURANT}) {
            mockMvc.perform(get("/api/admin/orders/" + orderId + "/delay")
                            .header("Authorization", tokenFor(role, UUID.randomUUID())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        }

        verifyNoInteractions(toolRouter);
    }

    @Test
    void returnsExactFourFieldSupportPayloadWithRouterHeadersAndAdminDiagnostics() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        DelayEvidence evidence = new DelayEvidence(
                OrderStatus.PICKED_UP, "SUCCEEDED", true, RiderConnectivity.ONLINE,
                600L, 180L, "COMPLETED", null, 0, false);
        OrderFacts facts = new OrderFacts(
                orderId, OrderStatus.PICKED_UP, "SUCCEEDED", true, RiderConnectivity.ONLINE,
                null, 150L, DelayReason.UNKNOWN, evidence);

        when(toolRouter.route(any())).thenReturn(new RouteDecision(SupportTool.GET_ORDER_PROGRESS, ToolRouter.SOURCE_GEMINI));
        when(orderTools.progress(orderId, ownerId)).thenReturn(facts);
        when(orderTools.operations(orderId)).thenReturn(facts);

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", tokenFor(Role.CUSTOMER, ownerId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(header().string("X-Support-Router", "gemini"))
                .andExpect(header().string("X-Support-Tool", "get_order_progress"))
                .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PICKED_UP"))
                .andExpect(jsonPath("$.answer").value("Your order has been picked up. Estimated arrival in about 3 min."))
                .andExpect(jsonPath("$.delay_reason").value("UNKNOWN"));

        mockMvc.perform(get("/api/admin/orders/" + orderId + "/delay")
                        .header("Authorization", tokenFor(Role.ADMIN, UUID.randomUUID())))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PICKED_UP"))
                .andExpect(jsonPath("$.delay_reason").value("UNKNOWN"))
                .andExpect(jsonPath("$.evidence.rider_connectivity").value("ONLINE"))
                .andExpect(jsonPath("$.evidence.eta_seconds").value(150));
    }

    @Test
    void returns429WithRetryAfterHeaderWithoutCallingOrderToolsOrProvider() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        doThrow(new SupportRateLimit.RateLimitedException(27L)).when(supportRateLimit).enforce(ownerId);

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", tokenFor(Role.CUSTOMER, ownerId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "27"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.message").value("Support request limit reached. Retry later."));

        verifyNoInteractions(orderTools, toolRouter);
    }
}
