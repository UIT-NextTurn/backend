package com.nextturn.controller.tenant;

import com.nextturn.constant.TenantHeaderConstant;
import com.nextturn.constant.WidgetEndpointConstant;
import com.nextturn.controller.BaseController;
import com.nextturn.dto.BaseResponse;
import com.nextturn.dto.tenant.AddWidgetAllowedDomainRequest;
import com.nextturn.dto.tenant.RotateWidgetSecretResponse;
import com.nextturn.dto.tenant.TenantWidgetConfigResponse;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.security.annotation.RequireTenantAdmin;
import com.nextturn.service.tenant.TenantWidgetConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated REST controller allowing Tenant Administrators to inspect their facility's
 * embedded Widget configuration, manage whitelisted business origins ({@code central__allowed_domains}),
 * and rotate their Widget HMAC secret key (REQ-AUTH-06, REQ-AUTH-08).
 */
@RestController
@RequestMapping(WidgetEndpointConstant.TENANT_ADMIN_WIDGET_BASE)
@RequireTenantAdmin
@Tag(name = "Tenant Widget Configuration", description = "Tenant Admin endpoints for managing embedded widget allowed origins and secret keys")
@SecurityRequirement(name = "bearerAuth")
public class TenantAdminWidgetController extends BaseController {

    private final TenantWidgetConfigService widgetConfigService;

    public TenantAdminWidgetController(TenantWidgetConfigService widgetConfigService) {
        this.widgetConfigService = widgetConfigService;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Get current tenant's widget configuration and allowed origins",
            description = "Returns public widgetApiKey, hasSecret status, and registered allowed origins for the authenticated Tenant Admin's facility."
    )
    public ResponseEntity<BaseResponse<TenantWidgetConfigResponse>> getWidgetConfig(
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode
    ) {
        ensureTenantContext(headerTenantCode);
        String tenantCode = TenantContextHolder.getTenantCode();
        TenantWidgetConfigResponse response = widgetConfigService.getTenantWidgetConfig(tenantCode);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.ok("Lấy cấu hình tích hợp Widget thành công", response));
    }

    @PostMapping(value = WidgetEndpointConstant.DOMAINS, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Add a whitelisted business website origin for widget embedding",
            description = "Validates and stores a normalized origin (https://domain[:port] or http://localhost[:port]) in central__allowed_domains."
    )
    public ResponseEntity<BaseResponse<TenantWidgetConfigResponse>> addAllowedDomain(
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode,
            @Valid @RequestBody AddWidgetAllowedDomainRequest request
    ) {
        ensureTenantContext(headerTenantCode);
        String tenantCode = TenantContextHolder.getTenantCode();
        TenantWidgetConfigResponse response = widgetConfigService.addAllowedDomain(tenantCode, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.created("Thêm tên miền nhúng Widget thành công", response));
    }

    @DeleteMapping(value = WidgetEndpointConstant.DOMAIN_BY_ID, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Remove a whitelisted business website origin",
            description = "Deletes an allowed domain record owned by the authenticated tenant."
    )
    public ResponseEntity<BaseResponse<TenantWidgetConfigResponse>> removeAllowedDomain(
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode,
            @PathVariable String domainId
    ) {
        ensureTenantContext(headerTenantCode);
        String tenantCode = TenantContextHolder.getTenantCode();
        TenantWidgetConfigResponse response = widgetConfigService.removeAllowedDomain(tenantCode, domainId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.ok("Xóa tên miền nhúng Widget thành công", response));
    }

    @PostMapping(value = WidgetEndpointConstant.ROTATE_SECRET, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Rotate widget HMAC secret key",
            description = "Generates a fresh widgetSecretKey (and initializes widgetApiKey if missing) and returns the new secret once."
    )
    public ResponseEntity<BaseResponse<RotateWidgetSecretResponse>> rotateWidgetSecret(
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode
    ) {
        ensureTenantContext(headerTenantCode);
        String tenantCode = TenantContextHolder.getTenantCode();
        RotateWidgetSecretResponse response = widgetConfigService.rotateWidgetSecret(tenantCode);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.ok("Xoay khóa bí mật Widget thành công", response));
    }
}
