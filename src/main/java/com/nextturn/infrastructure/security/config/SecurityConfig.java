package com.nextturn.infrastructure.security.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nextturn.constant.DashboardEndpointConstant;
import com.nextturn.dto.BaseResponse;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.multitenancy.TenantContextFilter;
import com.nextturn.infrastructure.security.filter.DashboardStreamOriginValidator;
import com.nextturn.infrastructure.security.filter.DashboardStreamSessionFilter;
import com.nextturn.infrastructure.security.filter.DashboardStreamTokenFilter;
import com.nextturn.infrastructure.security.filter.OptionalPublicJwtAuthenticationFilter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakProperties;
import com.nextturn.infrastructure.security.principal.CurrentUserArgumentResolver;
import com.nextturn.infrastructure.sse.SseResponseHeadersInterceptor;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Spring Security configuration for NextTurn OAuth2 Resource Server.
 * Configures SecurityFilterChain, CORS, stateless session management,
 * URL authorization rules, Keycloak JWT authentication converter,
 * TenantContextFilter for schema-per-tenant multi-tenancy,
 * and registers {@link CurrentUserArgumentResolver}.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true)
@EnableConfigurationProperties(KeycloakProperties.class)
public class SecurityConfig implements WebMvcConfigurer {

    private final KeycloakJwtAuthenticationConverter keycloakJwtAuthenticationConverter;
    private final CurrentUserArgumentResolver currentUserArgumentResolver;
    private final TenantContextFilter tenantContextFilter;
    private DashboardStreamTokenFilter dashboardStreamTokenFilter;
    private DashboardStreamSessionFilter dashboardStreamSessionFilter;
    private ObjectMapper objectMapper;
    private boolean apiDocsEnabled;

    public SecurityConfig(KeycloakJwtAuthenticationConverter keycloakJwtAuthenticationConverter,
                          CurrentUserArgumentResolver currentUserArgumentResolver,
                          TenantContextFilter tenantContextFilter) {
        this.keycloakJwtAuthenticationConverter = keycloakJwtAuthenticationConverter;
        this.currentUserArgumentResolver = currentUserArgumentResolver;
        this.tenantContextFilter = tenantContextFilter;
        this.objectMapper = defaultObjectMapper();
    }

    @Autowired(required = false)
    public void setDashboardStreamTokenFilter(DashboardStreamTokenFilter dashboardStreamTokenFilter) {
        this.dashboardStreamTokenFilter = dashboardStreamTokenFilter;
    }

    @Autowired(required = false)
    public void setDashboardStreamSessionFilter(DashboardStreamSessionFilter dashboardStreamSessionFilter) {
        this.dashboardStreamSessionFilter = dashboardStreamSessionFilter;
    }

    @Autowired(required = false)
    public void setObjectMapper(ObjectMapper objectMapper) {
        if (objectMapper != null) {
            this.objectMapper = objectMapper;
        }
    }

    @Value("${springdoc.api-docs.enabled:false}")
    public void setApiDocsEnabled(boolean apiDocsEnabled) {
        this.apiDocsEnabled = apiDocsEnabled;
    }

    /**
     * Prevents duplicate execution by disabling registration in the standard servlet container filter chain.
     * The filter is wired specifically inside Spring Security's filter chain after BearerTokenAuthenticationFilter.
     */
    @Bean
    public FilterRegistrationBean<TenantContextFilter> tenantContextFilterRegistration(TenantContextFilter filter) {
        FilterRegistrationBean<TenantContextFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @ConditionalOnBean(DashboardStreamTokenFilter.class)
    public FilterRegistrationBean<DashboardStreamTokenFilter> dashboardStreamTokenFilterRegistration(
            DashboardStreamTokenFilter filter
    ) {
        FilterRegistrationBean<DashboardStreamTokenFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @ConditionalOnBean(DashboardStreamSessionFilter.class)
    public FilterRegistrationBean<DashboardStreamSessionFilter> dashboardStreamSessionFilterRegistration(
            DashboardStreamSessionFilter filter
    ) {
        FilterRegistrationBean<DashboardStreamSessionFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * Prevents Spring Boot from auto-registering the filter in the servlet container filter chain.
     * It must only run inside the Spring Security chain, right after {@code BearerTokenAuthenticationFilter};
     * otherwise {@code SecurityContextHolderFilter} would reset the authentication it established.
     */
    @Bean
    public FilterRegistrationBean<OptionalPublicJwtAuthenticationFilter> optionalPublicJwtAuthenticationFilterRegistration(
            OptionalPublicJwtAuthenticationFilter filter
    ) {
        FilterRegistrationBean<OptionalPublicJwtAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public OptionalPublicJwtAuthenticationFilter optionalPublicJwtAuthenticationFilter(
            ObjectProvider<JwtDecoder> jwtDecoderProvider
    ) {
        return new OptionalPublicJwtAuthenticationFilter(
                jwtDecoderProvider.getIfAvailable(),
                keycloakJwtAuthenticationConverter
        );
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            OptionalPublicJwtAuthenticationFilter optionalPublicJwtAuthenticationFilter
    ) throws Exception {
        AuthenticationEntryPoint jsonEntryPoint = jsonAuthenticationEntryPoint();
        AccessDeniedHandler jsonAccessDeniedHandler = jsonAccessDeniedHandler();

        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(jsonEntryPoint)
                        .accessDeniedHandler(jsonAccessDeniedHandler)
                )
                .authorizeHttpRequests(authorize -> {
                        // Allow internal Tomcat ASYNC (SSE) and ERROR dispatches without spurious 401 challenges
                        authorize
                                .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                                // 1. Authenticated Auth endpoints for Tenant Admin
                                .requestMatchers("/api/v1/staff", "/api/v1/staff/**").hasRole("TENANT_ADMIN")
                                .requestMatchers("/api/v1/auth/staff", "/api/v1/auth/staff/**").hasRole("TENANT_ADMIN")
                                .requestMatchers("/api/v1/auth/idp", "/api/v1/auth/idp/**").hasRole("TENANT_ADMIN")
                                .requestMatchers("/api/v1/services", "/api/v1/services/**").hasRole("TENANT_ADMIN")
                                .requestMatchers("/api/v1/calendar", "/api/v1/calendar/**").hasRole("TENANT_ADMIN")
                                // Facility-wide appointment listings are staff-only; END_USER uses /my and ownership-checked detail endpoints
                                .requestMatchers(HttpMethod.GET, "/api/v1/appointments", "/api/v1/customer/appointments")
                                .hasAnyRole("TENANT_ADMIN", "COUNTER_STAFF")
                                // Detail/history reads are shared by customers and staff; ownership is enforced in the service.
                                .requestMatchers(HttpMethod.GET, "/api/v1/appointments/**", "/api/v1/customer/appointments/**")
                                .hasAnyRole("TENANT_ADMIN", "COUNTER_STAFF", "END_USER")
                                .requestMatchers("/api/v1/appointments", "/api/v1/appointments/**").hasAnyRole("TENANT_ADMIN", "COUNTER_STAFF", "END_USER")
                                .requestMatchers("/api/v1/tickets", "/api/v1/tickets/**").hasAnyRole("TENANT_ADMIN", "COUNTER_STAFF", "END_USER")
                                .requestMatchers("/api/v1/check-in", "/api/v1/check-in/**").hasAnyRole("TENANT_ADMIN", "COUNTER_STAFF")
                                .requestMatchers("/api/v1/queue", "/api/v1/queue/**").hasAnyRole("TENANT_ADMIN", "COUNTER_STAFF")
                                .requestMatchers("/api/v1/notifications", "/api/v1/notifications/**").hasRole("TENANT_ADMIN")
                                .requestMatchers("/api/v1/feedbacks", "/api/v1/feedbacks/**").hasRole("TENANT_ADMIN")
                                .requestMatchers("/api/v1/dashboard", "/api/v1/dashboard/**").hasRole("TENANT_ADMIN")
                                // 2. Public endpoints
                                .requestMatchers(
                                        "/api/v1/public",
                                        "/api/v1/public/**",
                                        "/api/v1/auth",
                                        "/api/v1/auth/**",
                                        "/api/v1/health",
                                        "/api/v1/health/**"
                                ).permitAll();
                        // Opt-in API documentation endpoints for local development only (disabled by default)
                        if (apiDocsEnabled) {
                            authorize.requestMatchers(
                                    "/v3/api-docs",
                                    "/v3/api-docs/**",
                                    "/swagger-ui",
                                    "/swagger-ui/**",
                                    "/swagger-ui.html",
                                    "/scalar",
                                    "/scalar/**",
                                    "/scalar.html",
                                    "/docs",
                                    "/docs/**"
                            ).permitAll();
                        }
                        authorize
                                // 3. Actuator, Central Superadmin & Platform endpoints (only SUPERADMIN accepted)
                                .requestMatchers("/actuator", "/actuator/**").hasRole("SUPERADMIN")
                                .requestMatchers("/api/v1/central/**").hasRole("SUPERADMIN")
                                // 4. Tenant Admin endpoints
                                .requestMatchers("/api/v1/tenant/admin/**").hasRole("TENANT_ADMIN")
                                // 5. Counter Staff endpoints
                                .requestMatchers("/api/v1/tenant/counter/**").hasRole("COUNTER_STAFF")
                                // 6. End-User customer endpoints
                                .requestMatchers("/api/v1/customer/**").hasRole("END_USER")
                                // 7. Any other request must be authenticated
                                .anyRequest().authenticated();
                })
                .oauth2ResourceServer(oauth2 -> {
                    DefaultBearerTokenResolver defaultResolver = new DefaultBearerTokenResolver();
                    oauth2.bearerTokenResolver(request -> {
                        String uri = request.getRequestURI();
                        if (isPublicUri(uri)) {
                            // Skip bearer token decoding on public endpoints so invalid/placeholder tokens from docs don't trigger 401
                            return null;
                        }
                        return defaultResolver.resolve(request);
                    });
                    oauth2.authenticationEntryPoint(jsonEntryPoint);
                    oauth2.accessDeniedHandler(jsonAccessDeniedHandler);
                    oauth2.jwt(jwt -> jwt.jwtAuthenticationConverter(keycloakJwtAuthenticationConverter));
                })
                .addFilterAfter(optionalPublicJwtAuthenticationFilter, BearerTokenAuthenticationFilter.class)
                .addFilterAfter(tenantContextFilter, OptionalPublicJwtAuthenticationFilter.class);

        if (dashboardStreamTokenFilter != null) {
            http.addFilterBefore(dashboardStreamTokenFilter, BearerTokenAuthenticationFilter.class);
        }
        if (dashboardStreamSessionFilter != null) {
            if (dashboardStreamTokenFilter != null) {
                http.addFilterAfter(dashboardStreamSessionFilter, DashboardStreamTokenFilter.class);
            } else {
                http.addFilterBefore(dashboardStreamSessionFilter, BearerTokenAuthenticationFilter.class);
            }
        }

        return http.build();
    }

    private AuthenticationEntryPoint jsonAuthenticationEntryPoint() {
        BearerTokenAuthenticationEntryPoint delegate = new BearerTokenAuthenticationEntryPoint();
        return (request, response, authException) -> {
            delegate.commence(request, response, authException);
            writeJsonSecurityError(
                    response,
                    HttpStatus.UNAUTHORIZED,
                    "Unauthorized: Authentication required",
                    SystemErrorCode.UNAUTHORIZED.code()
            );
        };
    }

    private AccessDeniedHandler jsonAccessDeniedHandler() {
        BearerTokenAccessDeniedHandler delegate = new BearerTokenAccessDeniedHandler();
        return (request, response, accessDeniedException) -> {
            delegate.handle(request, response, accessDeniedException);
            writeJsonSecurityError(
                    response,
                    HttpStatus.FORBIDDEN,
                    "Access denied: Insufficient permissions to access this resource",
                    SystemErrorCode.FORBIDDEN.code()
            );
        };
    }

    private void writeJsonSecurityError(
            HttpServletResponse response,
            HttpStatus status,
            String message,
            String errorCode
    ) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        BaseResponse<Object> body = BaseResponse.error(status.value(), message, errorCode);
        (objectMapper != null ? objectMapper : defaultObjectMapper()).writeValue(response.getWriter(), body);
    }

    private static ObjectMapper defaultObjectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    private boolean isPublicUri(String uri) {
        if (uri == null) {
            return false;
        }
        if (uri.startsWith("/api/v1/staff") || uri.startsWith("/api/v1/auth/staff") || uri.startsWith("/api/v1/auth/idp")) {
            return false;
        }
        if (uri.startsWith("/api/v1/public")
                || uri.startsWith("/api/v1/auth")
                || uri.startsWith("/api/v1/health")) {
            return true;
        }
        if (apiDocsEnabled) {
            return uri.startsWith("/v3/api-docs")
                    || uri.startsWith("/swagger-ui")
                    || uri.startsWith("/scalar")
                    || uri.startsWith("/docs")
                    || uri.equals("/scalar.html");
        }
        return false;
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(currentUserArgumentResolver);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SseResponseHeadersInterceptor())
                .addPathPatterns(SseResponseHeadersInterceptor.SSE_STREAM_PATH_PATTERNS);
    }

    /**
     * Registers the browser-origin guard with the highest precedence. Spring Security's
     * {@code addFilterBefore(..., CorsFilter.class)} insert point is unreliable when CORS is contributed by
     * MVC/Spring Security internals, and the origin guard must answer <em>before</em> CORS so a disallowed
     * Origin gets the standard JSON envelope rather than CORS's plain-text {@code "Invalid CORS request"}.
     */
    @Bean
    @ConditionalOnBean(DashboardStreamOriginValidator.class)
    public FilterRegistrationBean<DashboardStreamOriginValidator> dashboardStreamOriginGuardRegistration(
            DashboardStreamOriginValidator filter
    ) {
        FilterRegistrationBean<DashboardStreamOriginValidator> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns(
                DashboardEndpointConstant.TENANT_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM,
                DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM,
                DashboardEndpointConstant.TENANT_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM_SESSION,
                DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM_SESSION
        );
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }
}
