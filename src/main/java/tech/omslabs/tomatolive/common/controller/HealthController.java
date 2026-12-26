package tech.omslabs.tomatolive.common.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.common.dto.HealthResponse;

@RestController
@RequestMapping("/api/health")
@Tag(name = "Health", description = "Lightweight application routing health endpoint")
public class HealthController {

    @GetMapping
    @Operation(summary = "Application health check", description = "Returns UP with current UTC timestamp without querying DB or Redis.")
    public ResponseEntity<HealthResponse> health() {
        return ResponseEntity.ok(new HealthResponse("Tomato Live", "UP", Instant.now()));
    }
}
