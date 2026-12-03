package com.nextturn.infrastructure.sse;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Ensures all four SSE endpoints emit proxy-safe streaming headers
 * ({@code Cache-Control: no-cache, no-transform} and {@code X-Accel-Buffering: no})
 * on {@code 200 OK} streams without relying on Spring Security's default {@code no-store} cache writer.
 */
public final class SseResponseHeadersInterceptor implements HandlerInterceptor {

    public static final String SSE_CACHE_CONTROL = "no-cache, no-transform";
    public static final String X_ACCEL_BUFFERING_HEADER = "X-Accel-Buffering";
    public static final String X_ACCEL_BUFFERING_NO = "no";

    public static final String[] SSE_STREAM_PATH_PATTERNS = {
            "/api/v1/public/queue/display/stream",
            "/api/v1/public/tickets/*/stream",
            "/api/v1/dashboard/overview/stream",
            "/api/v1/central/dashboard/overview/stream"
    };

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (request != null && HttpMethod.GET.matches(request.getMethod())) {
            applyTo(response);
        }
        return true;
    }

    public static void applyTo(HttpServletResponse response) {
        if (response == null) {
            return;
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, SSE_CACHE_CONTROL);
        response.setHeader(X_ACCEL_BUFFERING_HEADER, X_ACCEL_BUFFERING_NO);
    }

    public static void applyTo(ServerHttpResponse response) {
        if (response == null) {
            return;
        }
        response.getHeaders().set(HttpHeaders.CACHE_CONTROL, SSE_CACHE_CONTROL);
        response.getHeaders().set(X_ACCEL_BUFFERING_HEADER, X_ACCEL_BUFFERING_NO);
    }

    /**
     * Creates a long-lived {@link SseEmitter} that also enforces SSE headers right before commit.
     */
    public static SseEmitter newEmitter(long timeoutMs) {
        return new SseEmitter(timeoutMs) {
            @Override
            protected void extendResponse(ServerHttpResponse outputMessage) {
                super.extendResponse(outputMessage);
                applyTo(outputMessage);
            }
        };
    }
}
