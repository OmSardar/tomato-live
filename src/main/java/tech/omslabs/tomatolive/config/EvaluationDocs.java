package tech.omslabs.tomatolive.config;

import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.servers.Server;
import java.util.List;
import java.util.Map;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Refines generated OpenAPI metadata for public evaluation, webhook signature auth,
 * SSE tracking media type, and relative deployment server origin (Railway HTTPS or localhost).
 *
 * Complements OpenApiConfig without declaring a duplicate OpenAPI bean.
 */
@Configuration
public class EvaluationDocs {

    @Bean
    public OpenApiCustomizer evaluationOpenApiCustomizer() {
        return openApi -> {
            // Use relative origin so Swagger UI executes requests against the active host/HTTPS scheme.
            openApi.setServers(List.of(new Server().url("/").description("Current deployment origin")));

            if (openApi.getPaths() == null) {
                return;
            }

            // Public endpoints must NOT advertise mandatory JWT bearer auth.
            clearSecurity(openApi.getPaths(), "/api/health", "get");
            clearSecurity(openApi.getPaths(), "/actuator/health", "get");
            clearSecurity(openApi.getPaths(), "/api/eval/actors", "post");

            // Payment webhook authenticates strictly via HMAC-SHA256 X-Signature (no JWT).
            var webhookPath = openApi.getPaths().get("/api/payments/webhook");
            if (webhookPath != null && webhookPath.getPost() != null) {
                webhookPath.getPost().setSecurity(List.of(new SecurityRequirement().addList("webhookSignature")));
            }

            // Ensure SSE tracking documents text/event-stream instead of a single JSON payload.
            var trackPath = openApi.getPaths().get("/api/orders/{id}/track");
            if (trackPath != null && trackPath.getGet() != null && trackPath.getGet().getResponses() != null) {
                ApiResponse ok = trackPath.getGet().getResponses().get("200");
                if (ok != null) {
                    ok.setDescription(
                            "Continuous Server-Sent Events stream (events: snapshot, status, assignment, location; "
                            + "keep-alive comment every 15s; 15m max lifetime capped by JWT exp).");
                    Schema<?> sseSchema = new Schema<>()
                            .type("string")
                            .description("SSE frames carrying full TrackingSnapshot JSON in data: lines.")
                            .example("event: snapshot\ndata: {\"order_id\":\"...\",\"status\":\"PICKED_UP\",\"rider_id\":\"...\",\"rider_online\":true,\"location\":{\"lat\":22.57,\"lng\":88.36,\"updated_at\":\"...\"},\"eta_seconds\":180}\n\n");
                    ok.setContent(new Content().addMediaType("text/event-stream", new MediaType().schema(sseSchema)));
                }
            }
        };
    }

    private static void clearSecurity(Map<String, io.swagger.v3.oas.models.PathItem> paths, String path, String method) {
        var item = paths.get(path);
        if (item == null) {
            return;
        }
        var op = switch (method) {
            case "get" -> item.getGet();
            case "post" -> item.getPost();
            default -> null;
        };
        if (op != null) {
            op.setSecurity(List.of());
        }
    }
}
