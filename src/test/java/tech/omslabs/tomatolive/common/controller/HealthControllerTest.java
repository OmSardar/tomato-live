package tech.omslabs.tomatolive.common.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tech.omslabs.tomatolive.common.dto.HealthResponse;

class HealthControllerTest {

    @Test
    void healthReturnsUpWithCurrentTimestamp() {
        HealthController controller = new HealthController();
        Instant before = Instant.now();

        ResponseEntity<HealthResponse> response = controller.health();
        Instant after = Instant.now();

        assertEquals(HttpStatus.OK, response.getStatusCode());
        HealthResponse body = response.getBody();
        assertNotNull(body);
        assertEquals("Tomato Live", body.application());
        assertEquals("UP", body.status());
        assertNotNull(body.timestamp());
        assertFalse(body.timestamp().isBefore(before));
        assertFalse(body.timestamp().isAfter(after));
    }
}
