package tech.omslabs.tomatolive.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI tomatoLiveOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Tomato Live API")
                        .version("1.0.0")
                        .description(
                                "Real-time food delivery dispatch and live tracking backend. "
                                + "Currently implemented (Phases 10-17): infrastructure health, HS256 JWT identity endpoints, "
                                + "environment-gated evaluation actor provisioning, idempotent order lifecycle management, "
                                + "HMAC-SHA256 authenticated payment webhooks, Redis GEO rider location ingestion, "
                                + "asynchronous dispatch with 30-second delivery offers and concurrency-safe assignment, "
                                + "authorized real-time SSE order tracking with dynamic ETA, and grounded AI customer support "
                                + "with Gemini function-calling intent selection and deterministic administrative delay diagnostics. "
                                + "See docs/api/tomato-openapi.yaml for the full target Phase 08 business contract."))
                .components(new Components()
                        .addSecuritySchemes("bearerAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("Bearer JWT authentication."))
                        .addSecuritySchemes("webhookSignature", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-Signature")
                                .description("HMAC-SHA256 raw-body signature header: t=<unix_seconds>,v1=<64-hex>.")));
    }
}
