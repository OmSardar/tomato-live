package tech.omslabs.tomatolive.common.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

public record ApiError(
        Instant timestamp,
        int status,
        String code,
        String message,
        String path,
        @JsonProperty("request_id") String requestId
) {
}
