package tech.omslabs.tomatolive.common.exception;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tech.omslabs.tomatolive.common.dto.ApiError;
import tech.omslabs.tomatolive.dispatch.DispatchException;
import tech.omslabs.tomatolive.order.OrderException;
import tech.omslabs.tomatolive.payment.PaymentException;
import tech.omslabs.tomatolive.support.SupportRateLimit.RateLimitedException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    @ExceptionHandler(OrderException.class)
    public ResponseEntity<ApiError> handleOrderException(OrderException ex, HttpServletRequest request) {
        return build(ex.getStatus(), ex.getCode(), ex.getMessage(), request);
    }

    @ExceptionHandler(PaymentException.class)
    public ResponseEntity<ApiError> handlePaymentException(PaymentException ex, HttpServletRequest request) {
        return build(ex.getStatus(), ex.getCode(), ex.getMessage(), request);
    }

    @ExceptionHandler(DispatchException.class)
    public ResponseEntity<ApiError> handleDispatchException(DispatchException ex, HttpServletRequest request) {
        return build(ex.getStatus(), ex.getCode(), ex.getMessage(), request);
    }

    @ExceptionHandler(RateLimitedException.class)
    public ResponseEntity<ApiError> handleRateLimited(RateLimitedException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Retry-After", Long.toString(ex.getRetryAfterSeconds()))
                .body(new ApiError(
                        Instant.now(),
                        HttpStatus.TOO_MANY_REQUESTS.value(),
                        "RATE_LIMITED",
                        ex.getMessage(),
                        request.getRequestURI(),
                        resolveRequestId(request)));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiError> handleMissingHeader(MissingRequestHeaderException ex, HttpServletRequest request) {
        if ("Idempotency-Key".equalsIgnoreCase(ex.getHeaderName())) {
            return build(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required.", request);
        }
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Required request header is missing.", request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleTypeMismatch(MethodArgumentTypeMismatchException ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Invalid request parameter.", request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest request) {
        FieldError first = ex.getBindingResult().getFieldError();
        boolean coordinateError = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getField)
                .anyMatch(f -> "lat".equals(f) || "lng".equals(f) || "finite".equals(f)
                        || f.endsWith(".lat") || f.endsWith(".lng") || f.endsWith(".finite"));
        String code = coordinateError ? "INVALID_COORDINATES" : "VALIDATION_ERROR";
        String message = first != null && first.getDefaultMessage() != null
                ? first.getField() + ": " + first.getDefaultMessage()
                : "One or more request fields are invalid.";
        return build(HttpStatus.BAD_REQUEST, code, message, request);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleMalformedBody(HttpMessageNotReadableException ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Malformed JSON request body.", request);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> handleIllegalArgument(IllegalArgumentException ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Invalid request parameter.", request);
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiError> handleAuthentication(AuthenticationException ex, HttpServletRequest request) {
        return build(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "A valid bearer token is required.", request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiError> handleAccessDenied(AccessDeniedException ex, HttpServletRequest request) {
        return build(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Access to this resource is denied.", request);
    }

    @ExceptionHandler({NoSuchElementException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiError> handleNotFound(Exception ex, HttpServletRequest request) {
        return build(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "The requested resource was not found.", request);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiError> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex, HttpServletRequest request) {
        return build(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "HTTP method is not supported for this endpoint.", request);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiError> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex, HttpServletRequest request) {
        return build(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "Content-Type must be application/json.", request);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> handleResponseStatus(ResponseStatusException ex, HttpServletRequest request) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        String code = switch (status) {
            case SERVICE_UNAVAILABLE -> "SERVICE_UNAVAILABLE";
            case TOO_MANY_REQUESTS -> "RATE_LIMITED";
            case UNAUTHORIZED -> "INVALID_TOKEN";
            case FORBIDDEN -> "ACCESS_DENIED";
            default -> "INTERNAL_SERVER_ERROR";
        };
        String msg = ex.getReason() != null ? ex.getReason() : status.getReasonPhrase();
        return build(status, code, msg, request);
    }

    @ExceptionHandler({RedisConnectionFailureException.class, DataAccessResourceFailureException.class})
    public ResponseEntity<ApiError> handleDependencyFailure(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse response) {
        String requestId = resolveRequestId(request);
        String safePath = sanitizeForLog(request.getRequestURI());
        String contentType = response.getContentType();
        if (response.isCommitted()
                || (contentType != null && contentType.contains(MediaType.TEXT_EVENT_STREAM_VALUE))) {
            log.warn("Dependency unavailable on committed/SSE response request_id={} path={} type={}",
                    requestId, safePath, ex.getClass().getSimpleName());
            return null;
        }
        log.warn("Dependency unavailable request_id={} path={} type={}", requestId, safePath, ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError(Instant.now(), 503, "SERVICE_UNAVAILABLE",
                        "A required dependency is temporarily unavailable.", request.getRequestURI(), requestId));
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleAsyncDisconnect(AsyncRequestNotUsableException ex, HttpServletRequest request) {
        // Expected when an SSE client disconnects mid-stream; avoid writing JSON to text/event-stream.
        log.debug("Async response unusable (client disconnected) path={}", sanitizeForLog(request.getRequestURI()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleUnexpected(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse response) {
        String requestId = resolveRequestId(request);
        String safePath = sanitizeForLog(request.getRequestURI());
        String contentType = response.getContentType();
        if (response.isCommitted()
                || (contentType != null && contentType.contains(MediaType.TEXT_EVENT_STREAM_VALUE))) {
            log.debug("Skipping JSON error body on committed/SSE response request_id={} path={} type={}",
                    requestId, safePath, ex.getClass().getSimpleName());
            return null;
        }
        log.error("Unhandled exception request_id={} path={} type={}", requestId, safePath, ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError(Instant.now(), 500, "INTERNAL_SERVER_ERROR",
                        "An unexpected error occurred.", request.getRequestURI(), requestId));
    }

    private static String sanitizeForLog(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            sb.append((c < 0x20 || c == 0x7F) ? '_' : c);
        }
        return sb.toString();
    }

    public static ResponseEntity<ApiError> build(HttpStatus status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError(Instant.now(), status.value(), code, message, request.getRequestURI(), resolveRequestId(request)));
    }

    public static String resolveRequestId(HttpServletRequest request) {
        String incoming = request.getHeader("X-Request-Id");
        if (incoming != null && SAFE_REQUEST_ID.matcher(incoming).matches()) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }
}
