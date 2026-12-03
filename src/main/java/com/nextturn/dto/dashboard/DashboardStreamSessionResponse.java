package com.nextturn.dto.dashboard;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Response DTO confirming issuance of an opaque {@code nt_stream_session} cookie that authenticates
 * browser {@code EventSource} connections to Dashboard SSE streams.
 * <p>
 * The raw session identifier is only ever transported inside the {@code HttpOnly} cookie and is
 * intentionally omitted from this body so it cannot leak through JavaScript or access logs.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Dashboard SSE stream session issued as an HttpOnly nt_stream_session cookie")
public class DashboardStreamSessionResponse {

    @Schema(description = "Session lifetime in seconds", example = "28800")
    private long expiresInSeconds;

    @Schema(description = "Application timestamp when the stream session expires")
    private LocalDateTime expiresAt;

    @Schema(description = "Bound stream scope (TENANT_DASHBOARD or PLATFORM_DASHBOARD)", example = "TENANT_DASHBOARD")
    private String scope;

    @Schema(description = "Relative SSE stream URL opened while the nt_stream_session cookie is present")
    private String streamUrl;

    @Schema(description = "Cookie name carrying the opaque session identifier", example = "nt_stream_session")
    private String cookieName;
}