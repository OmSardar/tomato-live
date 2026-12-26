package tech.omslabs.tomatolive.evaluation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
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
import tech.omslabs.tomatolive.common.exception.GlobalExceptionHandler;
import tech.omslabs.tomatolive.config.JwtConfig;
import tech.omslabs.tomatolive.config.SecurityConfig;
import tech.omslabs.tomatolive.evaluation.controller.EvaluationController;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsResponse;
import tech.omslabs.tomatolive.evaluation.service.EvaluationService;
import tech.omslabs.tomatolive.testutil.TestJwtSecrets;

@WebMvcTest(EvaluationController.class)
@Import({SecurityConfig.class, JwtConfig.class, GlobalExceptionHandler.class})
@ContextConfiguration(initializers = TestJwtSecrets.Initializer.class)
@TestPropertySource(properties = "tomato.evaluation.enabled=true")
class EvaluationEnabledWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private EvaluationService evaluationService;

    @Test
    void returnsBareEvaluationResponseWithoutWrapperWhenEnabled() throws Exception {
        UUID riderId = UUID.randomUUID();
        when(evaluationService.createActors(any())).thenReturn(new CreateActorsResponse(
                List.of(new CreateActorsResponse.RiderActor(riderId, "test.jwt.token", 2)),
                List.of(),
                List.of()));

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riders\":1,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":22.5726,\"lng\":88.3639},\"rider_capacity\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders[0].id").value(riderId.toString()))
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andExpect(jsonPath("$.restaurants").isArray())
                .andExpect(jsonPath("$.customers").isArray())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void rejectsPolarLatitudeWithInvalidCoordinatesCode() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riders\":1,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":89.0,\"lng\":88.3639},\"rider_capacity\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_COORDINATES"));
    }

    @Test
    void rejectsNegativeCountsAndZeroCapacity() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riders\":-1,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":22.5,\"lng\":88.3},\"rider_capacity\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riders\":1,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":22.5,\"lng\":88.3},\"rider_capacity\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }
}
