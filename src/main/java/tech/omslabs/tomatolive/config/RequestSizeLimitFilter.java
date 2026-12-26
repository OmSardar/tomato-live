package tech.omslabs.tomatolive.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tech.omslabs.tomatolive.common.exception.GlobalExceptionHandler;
import tech.omslabs.tomatolive.payment.PaymentEvent;

/**
 * Enforces bounded request body sizes on API routes before Spring MVC buffers bodies into memory.
 * Protects against oversized Content-Length and chunked transfer-encoding payloads (CWE-400 / CWE-770).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    public static final int DEFAULT_API_MAX_BYTES = 262_144;
    public static final int WEBHOOK_MAX_BYTES = PaymentEvent.MAX_BODY_BYTES;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String method = request.getMethod();
        if (!"POST".equalsIgnoreCase(method) && !"PUT".equalsIgnoreCase(method) && !"PATCH".equalsIgnoreCase(method)) {
            return true;
        }
        String path = request.getRequestURI();
        return path == null || !path.startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        int limit = resolveLimitBytes(request.getRequestURI());

        long contentLength = request.getContentLengthLong();
        if (contentLength > limit) {
            writePayloadTooLarge(request, response, limit);
            return;
        }

        // For chunked or unknown-length bodies, read at most (limit + 1) bytes before invoking downstream handlers.
        if (contentLength < 0L) {
            byte[] buffered = readBounded(request.getInputStream(), limit);
            if (buffered == null) {
                writePayloadTooLarge(request, response, limit);
                return;
            }
            filterChain.doFilter(new BufferedBodyRequestWrapper(request, buffered), response);
            return;
        }

        filterChain.doFilter(request, response);
    }

    static int resolveLimitBytes(String path) {
        if (path == null) {
            return DEFAULT_API_MAX_BYTES;
        }
        String normalized = normalizePath(path);
        if ("/api/payments/webhook".equals(normalized) || normalized.startsWith("/api/payments/webhook/")) {
            return WEBHOOK_MAX_BYTES;
        }
        return DEFAULT_API_MAX_BYTES;
    }

    private static String normalizePath(String rawPath) {
        // Strip matrix parameters (;...) and collapse duplicate slashes to prevent limit-matching bypasses.
        String[] segments = rawPath.split("/");
        StringBuilder sb = new StringBuilder(rawPath.length());
        for (String seg : segments) {
            int semi = seg.indexOf(';');
            String clean = semi >= 0 ? seg.substring(0, semi) : seg;
            if (clean.isEmpty() || ".".equals(clean)) {
                continue;
            }
            sb.append('/').append(clean);
        }
        return sb.isEmpty() ? "/" : sb.toString();
    }

    private static byte[] readBounded(InputStream inputStream, int maxBytes) throws IOException {
        byte[] chunk = inputStream.readNBytes(maxBytes + 1);
        if (chunk.length > maxBytes) {
            return null;
        }
        return chunk;
    }

    private static void writePayloadTooLarge(
            HttpServletRequest request,
            HttpServletResponse response,
            int limit) throws IOException {
        String requestId = GlobalExceptionHandler.resolveRequestId(request);
        String json = "{\"timestamp\":\"" + Instant.now() + "\""
                + ",\"status\":" + HttpStatus.CONTENT_TOO_LARGE.value()
                + ",\"code\":\"PAYLOAD_TOO_LARGE\""
                + ",\"message\":\"Request body exceeds maximum allowed size of " + limit + " bytes.\""
                + ",\"path\":\"" + SecurityConfig.escapeJson(request.getRequestURI()) + "\""
                + ",\"request_id\":\"" + SecurityConfig.escapeJson(requestId) + "\"}";
        response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'");
        response.getWriter().write(json);
    }

    private static final class BufferedBodyRequestWrapper extends HttpServletRequestWrapper {
        private final byte[] body;

        BufferedBodyRequestWrapper(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream bais = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return bais.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // Synchronous in-memory stream.
                }

                @Override
                public int read() {
                    return bais.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return bais.read(b, off, len);
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            var charset = encoding != null ? java.nio.charset.Charset.forName(encoding) : StandardCharsets.UTF_8;
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }
}
