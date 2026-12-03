package com.nextturn.infrastructure.security.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nextturn.constant.DashboardEndpointConstant;
import com.nextturn.dto.BaseResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Shared constants and JSON error writing utilities for Dashboard SSE security filters.
 */
final class StreamFilterSupport {

    static final String TENANT_STREAM_URI =
            DashboardEndpointConstant.TENANT_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM;
    static final String PLATFORM_STREAM_URI =
            DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM;
    static final String TENANT_SESSION_URI =
            DashboardEndpointConstant.TENANT_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM_SESSION;
    static final String PLATFORM_SESSION_URI =
            DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM_SESSION;

    private StreamFilterSupport() {
    }

    static boolean hasBearerHeader(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        return authHeader != null && !authHeader.isBlank();
    }

    static ObjectMapper defaultObjectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    static void writeJsonError(
            HttpServletResponse response,
            ObjectMapper objectMapper,
            HttpStatus status,
            String message,
            String errorCode
    ) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        BaseResponse<Object> body = BaseResponse.error(status.value(), message, errorCode);
        objectMapper.writeValue(response.getWriter(), body);
    }
}
