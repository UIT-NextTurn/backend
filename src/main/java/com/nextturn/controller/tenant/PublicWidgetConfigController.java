package com.nextturn.controller.tenant;

import com.nextturn.constant.WidgetEndpointConstant;
import com.nextturn.dto.BaseResponse;
import com.nextturn.dto.tenant.PublicWidgetConfigResponse;
import com.nextturn.service.tenant.TenantWidgetConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public REST controller exposing non-secret Widget integration metadata
 * ({@code widgetApiKey}, {@code hasSecret}, normalized {@code allowedOrigins})
 * so the Next.js BFF and edge proxy can emit per-tenant CSP {@code frame-ancestors}
 * headers without relying on static {@code WIDGET_TENANTS_CONFIG} environment variables.
 */
@RestController
@Tag(name = "Public Widget Config", description = "Public non-secret widget integration metadata for iframe CSP and setup")
@SecurityRequirements
public class PublicWidgetConfigController {

    private final TenantWidgetConfigService widgetConfigService;

    public PublicWidgetConfigController(TenantWidgetConfigService widgetConfigService) {
        this.widgetConfigService = widgetConfigService;
    }

    @GetMapping(value = WidgetEndpointConstant.PUBLIC_TENANT_WIDGET_CONFIG, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Get public non-secret widget configuration for an active tenant",
            description = "Returns tenant widget integration readiness, public widgetApiKey, hasSecret flag, and normalized allowedOrigins for CSP frame-ancestors. Never exposes widgetSecretKey."
    )
    public ResponseEntity<BaseResponse<PublicWidgetConfigResponse>> getPublicWidgetConfig(
            @Parameter(description = "Tenant slug code", example = "bv-tam-duc")
            @PathVariable String tenantCode
    ) {
        PublicWidgetConfigResponse response = widgetConfigService.getPublicWidgetConfig(tenantCode);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.ok("Lấy cấu hình tiện ích đặt lịch thành công", response));
    }
}
