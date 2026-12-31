package com.nextturn.controller.tenant;

import com.nextturn.constant.WidgetEndpointConstant;
import com.nextturn.dto.BaseResponse;
import com.nextturn.dto.tenant.AddWidgetAllowedDomainRequest;
import com.nextturn.dto.tenant.RotateWidgetSecretResponse;
import com.nextturn.dto.tenant.TenantWidgetConfigResponse;
import com.nextturn.infrastructure.security.annotation.RequireSuperAdmin;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Superadmin REST controller for managing any tenant's embedded Widget integration configuration,
 * allowed origins ({@code central__allowed_domains}), and secret key rotation.
 */
@RestController
@RequestMapping(WidgetEndpointConstant.CENTRAL_TENANT_WIDGET_BASE)
@RequireSuperAdmin
@Tag(name = "Tenant Management", description = "Superadmin endpoints for managing tenant widget allowed origins and secret keys")
@SecurityRequirement(name = "BearerAuth")
public class CentralTenantWidgetController {

    private final TenantWidgetConfigService widgetConfigService;

    public CentralTenantWidgetController(TenantWidgetConfigService widgetConfigService) {
        this.widgetConfigService = widgetConfigService;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Get a tenant's widget configuration and allowed origins (Superadmin)",
            description = "Retrieves widget integration metadata and registered allowed origins for any tenant by ID or code."
    )
    public ResponseEntity<BaseResponse<TenantWidgetConfigResponse>> getTenantWidgetConfig(
            @PathVariable String tenantId
    ) {
        TenantWidgetConfigResponse response = widgetConfigService.getTenantWidgetConfig(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.ok("Lấy cấu hình tích hợp Widget thành công", response));
    }

    @PostMapping(value = WidgetEndpointConstant.DOMAINS, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Add a whitelisted website origin for a tenant (Superadmin)",
            description = "Validates and stores a normalized origin (https://domain[:port] or http://localhost[:port]) in central__allowed_domains."
    )
    public ResponseEntity<BaseResponse<TenantWidgetConfigResponse>> addAllowedDomain(
            @PathVariable String tenantId,
            @Valid @RequestBody AddWidgetAllowedDomainRequest request
    ) {
        TenantWidgetConfigResponse response = widgetConfigService.addAllowedDomain(tenantId, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.created("Thêm tên miền nhúng Widget thành công", response));
    }

    @DeleteMapping(value = WidgetEndpointConstant.DOMAIN_BY_ID, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Remove a whitelisted website origin for a tenant (Superadmin)",
            description = "Deletes an allowed domain record owned by the specified tenant."
    )
    public ResponseEntity<BaseResponse<TenantWidgetConfigResponse>> removeAllowedDomain(
            @PathVariable String tenantId,
            @PathVariable String domainId
    ) {
        TenantWidgetConfigResponse response = widgetConfigService.removeAllowedDomain(tenantId, domainId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.ok("Xóa tên miền nhúng Widget thành công", response));
    }

    @PostMapping(value = WidgetEndpointConstant.ROTATE_SECRET, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Rotate a tenant's widget HMAC secret key (Superadmin)",
            description = "Generates a fresh widgetSecretKey (and initializes widgetApiKey if missing) and returns the new secret once."
    )
    public ResponseEntity<BaseResponse<RotateWidgetSecretResponse>> rotateWidgetSecret(
            @PathVariable String tenantId
    ) {
        RotateWidgetSecretResponse response = widgetConfigService.rotateWidgetSecret(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(BaseResponse.ok("Xoay khóa bí mật Widget thành công", response));
    }
}
