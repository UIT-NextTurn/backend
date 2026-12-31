package com.nextturn.dto.tenant;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Non-secret public Widget integration configuration returned by
 * {@code GET /api/v1/public/tenants/{tenantCode}/widget-config}.
 * Never includes {@code widgetSecretKey}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Public non-secret Widget integration metadata for CSP frame-ancestors and iframe setup")
public class PublicWidgetConfigResponse {

    @Schema(description = "Tenant slug code", example = "bv-tam-duc")
    private String tenantCode;

    @Schema(description = "Tenant display name", example = "Bệnh viện Đa khoa Tâm Đức")
    private String tenantName;

    @Schema(description = "True when the tenant is ACTIVE, has widget keys provisioned, and has at least one valid allowed origin")
    private boolean configured;

    @Schema(description = "Public widget integration key", example = "nt_pub_0ea42...")
    private String widgetApiKey;

    @Schema(description = "Indicates whether a server-side widgetSecretKey is provisioned (never exposes the secret itself)")
    private boolean hasSecret;

    @Schema(description = "Normalized CSP-safe origins permitted to embed this tenant's widget")
    private List<String> allowedOrigins;
}
