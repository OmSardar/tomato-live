package tech.omslabs.tomatolive.config;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import tech.omslabs.tomatolive.common.exception.GlobalExceptionHandler;

@Configuration
public class SecurityConfig {

    private static final String API_CSP = "default-src 'none'; frame-ancestors 'none'; base-uri 'none'";
    private static final String SWAGGER_CSP =
            "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data:; font-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'";

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            @Value("${tomato.evaluation.enabled:false}") boolean evaluationEnabled) throws Exception {
        AuthenticationEntryPoint entryPoint = (req, res, ex) ->
                writeError(req, res, HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "A valid bearer token is required.");
        AccessDeniedHandler deniedHandler = (req, res, ex) ->
                writeError(req, res, HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Access to this resource is denied.");

        return http
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/**"))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .headers(headers -> headers
                        .contentTypeOptions(Customizer.withDefaults())
                        .frameOptions(frame -> frame.deny())
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .permissionsPolicyHeader(perm -> perm.policy(
                                "geolocation=(), camera=(), microphone=(), payment=(), usb=()"))
                        .httpStrictTransportSecurity(hsts -> hsts
                                .includeSubDomains(true)
                                .maxAgeInSeconds(31_536_000L))
                        .addHeaderWriter(new StaticHeadersWriter("Cross-Origin-Resource-Policy", "same-origin"))
                        .addHeaderWriter((req, res) -> {
                            String uri = req.getRequestURI();
                            boolean isDocsUi = uri != null
                                    && (uri.equals("/docs") || uri.startsWith("/docs/") || uri.startsWith("/swagger-ui/"));
                            res.setHeader("Content-Security-Policy", isDocsUi ? SWAGGER_CSP : API_CSP);
                        }))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(deniedHandler))
                .oauth2ResourceServer(oauth2 -> oauth2
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(deniedHandler)
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter())))
                .authorizeHttpRequests(auth -> {
                    auth.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                            .requestMatchers(HttpMethod.GET,
                                    "/api/health",
                                    "/actuator/health",
                                    "/docs",
                                    "/docs/**",
                                    "/swagger-ui/**",
                                    "/v3/api-docs",
                                    "/v3/api-docs/**")
                            .permitAll();
                    if (evaluationEnabled) {
                        auth.requestMatchers(HttpMethod.POST, "/api/eval/actors").permitAll();
                    }
                    auth.requestMatchers(HttpMethod.GET, "/api/admin/me").hasRole("ADMIN")
                            .requestMatchers(HttpMethod.GET, "/api/admin/orders/{id}/delay").hasRole("ADMIN")
                            .requestMatchers(HttpMethod.GET, "/api/me").authenticated()
                            .requestMatchers(HttpMethod.POST, "/api/orders").hasRole("CUSTOMER")
                            .requestMatchers(HttpMethod.GET, "/api/orders/{id}/track").hasRole("CUSTOMER")
                            .requestMatchers(HttpMethod.GET, "/api/orders/{id}").authenticated()
                            .requestMatchers(HttpMethod.POST, "/api/orders/{id}/status").authenticated()
                            .requestMatchers(HttpMethod.POST, "/api/payments/webhook").permitAll()
                            .requestMatchers(HttpMethod.POST, "/api/riders/{id}/location").hasRole("RIDER")
                            .requestMatchers(HttpMethod.GET, "/api/riders/{id}/offers").hasRole("RIDER")
                            .requestMatchers(HttpMethod.POST, "/api/riders/{id}/offers/{offerId}/accept").hasRole("RIDER")
                            .requestMatchers(HttpMethod.POST, "/api/support/ask").hasRole("CUSTOMER")
                            .anyRequest().denyAll();
                })
                .build();
    }

    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            String role = jwt.getClaimAsString("role");
            if (role == null || role.isBlank()) {
                return List.of();
            }
            return List.of(new SimpleGrantedAuthority("ROLE_" + role));
        });
        return converter;
    }

    private static void writeError(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpStatus status,
            String code,
            String message) throws IOException {
        String requestId = GlobalExceptionHandler.resolveRequestId(request);
        String json = "{\"timestamp\":\"" + Instant.now() + "\""
                + ",\"status\":" + status.value()
                + ",\"code\":\"" + escapeJson(code) + "\""
                + ",\"message\":\"" + escapeJson(message) + "\""
                + ",\"path\":\"" + escapeJson(request.getRequestURI()) + "\""
                + ",\"request_id\":\"" + escapeJson(requestId) + "\"}";
        response.setStatus(status.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(json);
    }

    static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                sb.append("\\\\");
            } else if (c == '"') {
                sb.append("\\\"");
            } else if (c < 0x20 || c == 0x7F) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
