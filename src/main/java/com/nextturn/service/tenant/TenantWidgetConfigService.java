package com.nextturn.service.tenant;

import com.nextturn.dto.tenant.AddWidgetAllowedDomainRequest;
import com.nextturn.dto.tenant.PublicWidgetConfigResponse;
import com.nextturn.dto.tenant.RotateWidgetSecretResponse;
import com.nextturn.dto.tenant.TenantWidgetConfigResponse;

/**
 * Service contract managing embedded Widget integration configuration, whitelisted origin domains,
 * and HMAC secret rotation for tenant facilities (REQ-AUTH-06, REQ-AUTH-08).
 */
public interface TenantWidgetConfigService {

    /**
     * Returns public, non-secret widget integration metadata (never exposes {@code widgetSecretKey})
     * for an active tenant by its slug code.
     */
    PublicWidgetConfigResponse getPublicWidgetConfig(String tenantCode);

    /**
     * Returns administrative widget integration metadata and allowed domain entries for a tenant
     * identified by UUID or tenant code.
     */
    TenantWidgetConfigResponse getTenantWidgetConfig(String tenantIdOrCode);

    /**
     * Validates, normalizes, and adds a whitelisted website origin to {@code central__allowed_domains}.
     */
    TenantWidgetConfigResponse addAllowedDomain(String tenantIdOrCode, AddWidgetAllowedDomainRequest request);

    /**
     * Removes a whitelisted website origin belonging to the specified tenant.
     */
    TenantWidgetConfigResponse removeAllowedDomain(String tenantIdOrCode, String domainId);

    /**
     * Rotates (or initializes) a tenant's {@code widgetSecretKey} (and {@code widgetApiKey} if absent),
     * returning the new secret key once.
     */
    RotateWidgetSecretResponse rotateWidgetSecret(String tenantIdOrCode);
}
