package com.nextturn.dto.tenant;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Administrative Widget integration configuration for Tenant Admin and Superadmin portals.
 * Never exposes {@code widgetSecretKey} on read operations.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Tenant Widget integration configuration and whitelisted origin domains")
public class TenantWidgetConfigResponse {

    @Schema(description = "Tenant UUID")
    private String tenantId;

    @Schema(description = "Tenant slug code", example = "bv-tam-duc")
    private String tenantCode;

    @Schema(description = "Tenant display name")
    private String tenantName;

    @Schema(description = "True when the tenant is ACTIVE, has widget keys provisioned, and has at least one valid allowed origin")
    private boolean configured;

    @Schema(description = "Public widget integration key", example = "nt_pub_0ea42...")
    private String widgetApiKey;

    @Schema(description = "Indicates whether a server-side widgetSecretKey is provisioned")
    private boolean hasSecret;

    @Schema(description = "Normalized CSP-safe allowed origins")
    private List<String> allowedOrigins;

    @Schema(description = "Detailed list of whitelisted domain records with IDs for management")
    private List<WidgetAllowedDomainResponse> domains;
}
