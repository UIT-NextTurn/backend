package com.nextturn.service.auth;

import com.nextturn.dto.auth.AuthTokenResponse;
import com.nextturn.dto.auth.CustomerOtpResponse;
import com.nextturn.dto.auth.CustomerSendOtpRequest;
import com.nextturn.dto.auth.CustomerVerifyOtpRequest;
import com.nextturn.dto.auth.CustomerWidgetSsoRequest;
import com.nextturn.dto.auth.LogoutRequest;
import com.nextturn.entity.CentralUser;
import com.nextturn.util.WidgetOriginUtil;

import java.net.URI;
import java.util.List;

/**
 * Service contract managing passwordless authentication lifecycle for Public Customers (END_USER)
 * across standalone web applications and embedded booking/queue widgets (REQ-AUTH-06, REQ-AUTH-07 & REQ-AUTH-08).
 */
public interface CustomerAuthService {

    void validateWidgetIntegration(
            String widgetApiKey,
            String originHeader,
            String refererHeader,
            String originDomainParam
    );

    CustomerOtpResponse sendOtp(
            CustomerSendOtpRequest request,
            String widgetKeyHeader,
            String originHeader,
            String refererHeader
    );

    CustomerOtpResponse sendOtp(CustomerSendOtpRequest request);

    AuthTokenResponse verifyOtp(CustomerVerifyOtpRequest request);

    AuthTokenResponse authenticateWidgetSso(
            CustomerWidgetSsoRequest request,
            String widgetKeyHeader,
            String originHeader,
            String refererHeader
    );

    AuthTokenResponse authenticateWidgetSso(CustomerWidgetSsoRequest request);

    CentralUser resolveOrCreateUser(String contact);

    void logout(LogoutRequest request);

    static String extractDomain(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            URI uri = new URI(url.trim());
            String host = uri.getHost();
            if (host != null && !host.isBlank()) {
                return host.toLowerCase();
            }
        } catch (Exception ignored) {
        }

        String cleaned = url.trim().toLowerCase().replaceFirst("^[a-zA-Z]+://", "");
        int slashIdx = cleaned.indexOf('/');
        if (slashIdx >= 0) {
            cleaned = cleaned.substring(0, slashIdx);
        }
        int colonIdx = cleaned.indexOf(':');
        if (colonIdx >= 0) {
            cleaned = cleaned.substring(0, colonIdx);
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    static boolean isDomainWhitelisted(String candidateDomain, List<?> allowedDomains) {
        return WidgetOriginUtil.isDomainWhitelisted(candidateDomain, allowedDomains);
    }
}
