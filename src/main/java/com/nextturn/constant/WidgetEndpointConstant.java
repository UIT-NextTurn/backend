package com.nextturn.constant;

/**
 * Centralized API endpoint path constants for embedded Widget configuration and
 * whitelisted origin domain management (REQ-AUTH-06, REQ-AUTH-08).
 */
public final class WidgetEndpointConstant {

    private WidgetEndpointConstant() {
        // Prevent instantiation
    }

    public static final String PUBLIC_TENANT_WIDGET_CONFIG = "/api/v1/public/tenants/{tenantCode}/widget-config";
    public static final String TENANT_ADMIN_WIDGET_BASE = "/api/v1/tenant/admin/widget";
    public static final String CENTRAL_TENANT_WIDGET_BASE = "/api/v1/central/tenants/{tenantId}/widget";

    public static final String DOMAINS = "/domains";
    public static final String DOMAIN_BY_ID = "/domains/{domainId}";
    public static final String ROTATE_SECRET = "/rotate-secret";
}
