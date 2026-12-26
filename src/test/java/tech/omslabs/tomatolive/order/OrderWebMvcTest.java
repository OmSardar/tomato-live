package tech.omslabs.tomatolive.order;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import tech.omslabs.tomatolive.order.OrderService.CreationResult;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@WebMvcTest(OrderController.class)
@Import({SecurityConfig.class, JwtConfig.class, JwtService.class, CurrentUserService.class, GlobalExceptionHandler.class})
@ContextConfiguration(initializers = TestJwtSecrets.Initializer.class)
@TestPropertySource(properties = "tomato.evaluation.enabled=false")
class OrderWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private OrderService orderService;

    private String tokenFor(Role role) {
        return "Bearer " + jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), role);
    }

    private static String validOrderJson(UUID restaurantId) {
        return """
                {
                  "restaurant_id": "%s",
                  "items": [
                    { "name": "Chicken Biryani", "quantity": 2, "unit_price": 25000 },
                    { "name": "Cold Drink", "quantity": 1, "unit_price": 5000 }
                  ],
                  "delivery_location": { "lat": 22.5726, "lng": 88.3639 }
                }
                """.formatted(restaurantId);
    }

    @Test
    void createsOrderWith201LocationAndBareResponseIncludingNullRider() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        OrderResponse response = new OrderResponse(orderId, OrderStatus.PLACED, 55000L, "PENDING", null);
        when(orderService.createOrder(any(), eq("order-om-001"), any()))
                .thenReturn(new CreationResult(response, 201));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", tokenFor(Role.CUSTOMER))
                        .header("Idempotency-Key", "order-om-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(restaurantId)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/orders/" + orderId))
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(55000))
                .andExpect(jsonPath("$.payment_status").value("PENDING"))
                .andExpect(jsonPath("$.rider_id").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.result").doesNotExist());
    }

    @Test
    void enforcesAuthenticationAndRoleOnOrderRoutes() throws Exception {
        UUID orderId = UUID.randomUUID();

        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(UUID.randomUUID())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        mockMvc.perform(get("/api/orders/" + orderId))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", tokenFor(Role.RESTAURANT))
                        .header("Idempotency-Key", "k-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validOrderJson(UUID.randomUUID())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));

        mockMvc.perform(put("/api/orders/" + orderId + "/status")
                        .header("Authorization", tokenFor(Role.RESTAURANT))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
    }

    @Test
    void rejectsFractionalQuantityAndPriceViaApplicationYamlJacksonSetting() throws Exception {
        String fractionalQty = """
                {
                  "restaurant_id": "%s",
                  "items": [{ "name": "Biryani", "quantity": 1.5, "unit_price": 25000 }],
                  "delivery_location": { "lat": 22.5726, "lng": 88.3639 }
                }
                """.formatted(UUID.randomUUID());

        String fractionalPrice = """
                {
                  "restaurant_id": "%s",
                  "items": [{ "name": "Biryani", "quantity": 1, "unit_price": 250.5 }],
                  "delivery_location": { "lat": 22.5726, "lng": 88.3639 }
                }
                """.formatted(UUID.randomUUID());

        String floatWholeQty = """
                {
                  "restaurant_id": "%s",
                  "items": [{ "name": "Biryani", "quantity": 1.0, "unit_price": 25000 }],
                  "delivery_location": { "lat": 22.5726, "lng": 88.3639 }
                }
                """.formatted(UUID.randomUUID());

        for (String payload : new String[]{fractionalQty, fractionalPrice, floatWholeQty}) {
            mockMvc.perform(post("/api/orders")
                            .header("Authorization", tokenFor(Role.CUSTOMER))
                            .header("Idempotency-Key", "k-float")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
    }

    @Test
    void rejectsInvalidCoordinatesBadUuidBadStatusAndMapsOrderException() throws Exception {
        String badLat = """
                {
                  "restaurant_id": "%s",
                  "items": [{ "name": "Biryani", "quantity": 1, "unit_price": 25000 }],
                  "delivery_location": { "lat": 89.5, "lng": 88.3639 }
                }
                """.formatted(UUID.randomUUID());

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", tokenFor(Role.CUSTOMER))
                        .header("Idempotency-Key", "k-coord")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badLat))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_COORDINATES"));

        mockMvc.perform(get("/api/orders/not-a-uuid")
                        .header("Authorization", tokenFor(Role.CUSTOMER)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        UUID orderId = UUID.randomUUID();
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", tokenFor(Role.RESTAURANT))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"UNKNOWN\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        when(orderService.updateStatus(any(), eq(orderId), eq(OrderStatus.ACCEPTED)))
                .thenThrow(OrderErrors.paymentRequired());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", tokenFor(Role.RESTAURANT))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED_FOR_ACCEPTANCE"))
                .andExpect(jsonPath("$.path").value("/api/orders/" + orderId + "/status"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());
    }
}
