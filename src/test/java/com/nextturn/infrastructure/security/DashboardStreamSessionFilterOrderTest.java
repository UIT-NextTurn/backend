package com.nextturn.infrastructure.security;

import com.nextturn.config.CorsConfig;
import com.nextturn.config.RestClientConfig;
import com.nextturn.config.ScalarConfig;
import com.nextturn.controller.dashboard.PlatformDashboardController;
import com.nextturn.controller.dashboard.TenantDashboardController;
import com.nextturn.exception.GlobalExceptionHandler;
import com.nextturn.infrastructure.multitenancy.TenantContextFilter;
import com.nextturn.infrastructure.security.config.SecurityConfig;
import com.nextturn.infrastructure.security.filter.DashboardStreamOriginValidator;
import com.nextturn.infrastructure.security.filter.DashboardStreamSessionFilter;
import com.nextturn.infrastructure.security.filter.DashboardStreamTokenFilter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtGrantedAuthoritiesConverter;
import com.nextturn.infrastructure.security.principal.CurrentUserArgumentResolver;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.service.dashboard.DashboardExportService;
import com.nextturn.service.dashboard.DashboardSseBroadcaster;
import com.nextturn.service.dashboard.PlatformDashboardService;
import com.nextturn.service.dashboard.TenantDashboardService;
import com.nextturn.service.dashboard.impl.DashboardStreamSessionServiceImpl;
import com.nextturn.service.dashboard.impl.DashboardStreamTokenServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the Ticket 3B registration wiring: the origin guard is a top-level servlet filter ordered ahead of
 * CORS, while the session filter lives inside the security chain just before Bearer authentication.
 */
@WebMvcTest(controllers = {TenantDashboardController.class, PlatformDashboardController.class})
@EnableMethodSecurity(prePostEnabled = true)
@Import({
        ScalarConfig.class,
        RestClientConfig.class,
        SecurityConfig.class,
        TestSecurityConfig.class,
        CorsConfig.class,
        TenantContextFilter.class,
        DashboardStreamTokenFilter.class,
        DashboardStreamSessionFilter.class,
        DashboardStreamTokenServiceImpl.class,
        DashboardStreamSessionServiceImpl.class,
        KeycloakJwtAuthenticationConverter.class,
        KeycloakJwtGrantedAuthoritiesConverter.class,
        CurrentUserArgumentResolver.class,
        SecurityContextHelper.class,
        GlobalExceptionHandler.class
})
class DashboardStreamSessionFilterOrderTest {

    @Autowired
    private FilterChainProxy filterChainProxy;

    @MockitoBean
    private TenantDashboardService tenantDashboardService;

    @MockitoBean
    private DashboardExportService exportService;

    @MockitoBean
    private PlatformDashboardService platformDashboardService;

    @MockitoBean
    private DashboardSseBroadcaster sseBroadcaster;

    @Test
    @DisplayName("Ticket 3B: session filter runs before the single-use token filter and Bearer authentication")
    void sessionFilter_RunsBetweenTokenFilterAndBearerAuth() {
        List<Class<?>> chain = filterChainProxy.getFilterChains().get(0).getFilters().stream()
                .map(Object::getClass)
                .toList();

        int sessionIndex = chain.indexOf(DashboardStreamSessionFilter.class);
        int tokenIndex = chain.indexOf(DashboardStreamTokenFilter.class);
        int bearerIndex = chain.indexOf(BearerTokenAuthenticationFilter.class);

        assertThat(sessionIndex)
                .as("filter chain order: %s", chain.stream().map(Class::getSimpleName).toList())
                .isGreaterThanOrEqualTo(0);
        assertThat(tokenIndex).isGreaterThan(sessionIndex);
        assertThat(bearerIndex).isGreaterThan(tokenIndex);
    }

    /**
     * The servlet-container registration is declared by {@link SecurityConfig}; this slice only exposes
     * filter beans through the test context, so the registration is rebuilt here to assert its contract.
     */
    @Test
    @DisplayName("Ticket 3B: origin guard registration is a top-level servlet filter at highest precedence")
    void originGuardRegistration_RunsFirstInServletContainer() {
        FilterRegistrationBean<DashboardStreamOriginValidator> registration =
                new SecurityConfig(null, null, new TenantContextFilter()).dashboardStreamOriginGuardRegistration(
                        new DashboardStreamOriginValidator(List.of("http://localhost:3000")));

        assertThat(registration.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
        assertThat(registration.isEnabled()).isTrue();
        assertThat(registration.getUrlPatterns())
                .containsExactlyInAnyOrder(
                        "/api/v1/dashboard/overview/stream",
                        "/api/v1/central/dashboard/overview/stream",
                        "/api/v1/dashboard/overview/stream-session",
                        "/api/v1/central/dashboard/overview/stream-session");
    }
}