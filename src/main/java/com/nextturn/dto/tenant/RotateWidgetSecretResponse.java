package com.nextturn.dto.tenant;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One-time response returned when rotating or provisioning a tenant's Widget HMAC secret key.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "One-time response containing newly rotated widget credentials")
public class RotateWidgetSecretResponse {

    @Schema(description = "Tenant UUID")
    private String tenantId;

    @Schema(description = "Tenant slug code", example = "bv-tam-duc")
    private String tenantCode;

    @Schema(description = "Public widget API key")
    private String widgetApiKey;

    @Schema(description = "Newly generated HMAC-SHA256 widget secret key (displayed once; store securely on the business backend)")
    private String widgetSecretKey;
}
