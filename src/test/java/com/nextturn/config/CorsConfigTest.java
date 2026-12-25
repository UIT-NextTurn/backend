package com.nextturn.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CorsConfigTest {

    @Test
    void shouldConfigureCorsWithInjectedProperties() {
        CorsConfig corsConfig = new CorsConfig();

        ReflectionTestUtils.setField(corsConfig, "allowedOriginPatterns", List.of("https://nextturn.com", " https://admin.nextturn.com "));
        ReflectionTestUtils.setField(corsConfig, "allowedHeaders", List.of("Origin", " Content-Type ", "Authorization"));
        ReflectionTestUtils.setField(corsConfig, "allowedMethods", List.of("GET", " POST ", "DELETE"));
        ReflectionTestUtils.setField(corsConfig, "maxAge", 7200L);
        ReflectionTestUtils.setField(corsConfig, "allowCredentials", true);

        CorsConfigurationSource source = corsConfig.corsConfigurationSource();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/health");
        CorsConfiguration config = source.getCorsConfiguration(request);

        assertThat(config).isNotNull();
        assertThat(config.getAllowCredentials()).isTrue();
        assertThat(config.getAllowedOriginPatterns()).containsExactly("https://nextturn.com", "https://admin.nextturn.com");
        assertThat(config.getAllowedHeaders()).containsExactly("Origin", "Content-Type", "Authorization");
        assertThat(config.getAllowedMethods()).containsExactly("GET", "POST", "DELETE");
        assertThat(config.getMaxAge()).isEqualTo(7200L);
    }

    @Test
    void shouldHandleNullOrEmptyListsGracefully() {
        CorsConfig corsConfig = new CorsConfig();

        ReflectionTestUtils.setField(corsConfig, "allowedOriginPatterns", null);
        ReflectionTestUtils.setField(corsConfig, "allowedHeaders", null);
        ReflectionTestUtils.setField(corsConfig, "allowedMethods", null);
        ReflectionTestUtils.setField(corsConfig, "maxAge", 3600L);
        ReflectionTestUtils.setField(corsConfig, "allowCredentials", false);

        CorsConfigurationSource source = corsConfig.corsConfigurationSource();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/any");
        CorsConfiguration config = source.getCorsConfiguration(request);

        assertThat(config).isNotNull();
        assertThat(config.getAllowCredentials()).isFalse();
        assertThat(config.getAllowedOriginPatterns()).isEmpty();
        assertThat(config.getAllowedHeaders()).isEmpty();
        assertThat(config.getAllowedMethods()).isEmpty();
    }

    @Test
    void shouldIncludeTenantAndWidgetHeadersInDefaultCorsConfigAnnotation() throws Exception {
        var field = CorsConfig.class.getDeclaredField("allowedHeaders");
        var valueAnnotation = field.getAnnotation(org.springframework.beans.factory.annotation.Value.class);
        assertThat(valueAnnotation).isNotNull();
        assertThat(valueAnnotation.value())
                .contains("Authorization")
                .contains("Content-Type")
                .contains("Last-Event-ID")
                .contains("X-Tenant-Code")
                .contains("X-Tenant-Id")
                .contains("X-Widget-Key");
    }

    @Test
    void shouldStripWildcardOriginWhenCredentialsEnabled() {
        CorsConfig corsConfig = new CorsConfig();
        ReflectionTestUtils.setField(corsConfig, "allowedOriginPatterns", List.of("*", "https://app.nextturn.vn"));
        ReflectionTestUtils.setField(corsConfig, "allowedHeaders", List.of("Last-Event-ID", "X-Tenant-Code"));
        ReflectionTestUtils.setField(corsConfig, "allowedMethods", List.of("GET", "OPTIONS"));
        ReflectionTestUtils.setField(corsConfig, "maxAge", 3600L);
        ReflectionTestUtils.setField(corsConfig, "allowCredentials", true);

        CorsConfigurationSource source = corsConfig.corsConfigurationSource();
        CorsConfiguration config = source.getCorsConfiguration(new MockHttpServletRequest("GET", "/api/v1/public/queue/display/stream"));

        assertThat(config).isNotNull();
        assertThat(config.getAllowedOriginPatterns()).containsExactly("https://app.nextturn.vn");
    }

    @Test
    void shouldDisableCredentialsAndUseExplicitHeadersForCustomerAuthRoutes() {
        CorsConfig corsConfig = new CorsConfig();
        ReflectionTestUtils.setField(corsConfig, "allowedOriginPatterns", List.of("https://app.nextturn.vn"));
        ReflectionTestUtils.setField(corsConfig, "allowedHeaders", List.of("Origin", " Content-Type ", "X-Widget-Key"));
        ReflectionTestUtils.setField(corsConfig, "allowedMethods", List.of("GET", "POST", "OPTIONS"));
        ReflectionTestUtils.setField(corsConfig, "maxAge", 3600L);
        ReflectionTestUtils.setField(corsConfig, "allowCredentials", true);

        CorsConfigurationSource source = corsConfig.corsConfigurationSource();

        for (String path : List.of("/api/v1/auth/customer/otp/send", "/api/v1/auth/customer/widget/sso")) {
            CorsConfiguration config = source.getCorsConfiguration(new MockHttpServletRequest("OPTIONS", path));

            assertThat(config).isNotNull();
            assertThat(config.getAllowCredentials()).isFalse();
            assertThat(config.getAllowedOriginPatterns()).containsExactly("*");
            assertThat(config.getAllowedHeaders()).containsExactly("Origin", "Content-Type", "X-Widget-Key");
            assertThat(config.getAllowedHeaders()).doesNotContain("*");
            assertThat(config.getAllowedMethods()).containsExactly("GET", "POST", "OPTIONS");
        }
    }

    @Test
    void shouldStripWildcardOriginOnAnyRegisteredCorsRuleWhenCredentialsEnabled() {
        CorsConfig corsConfig = new CorsConfig();
        org.springframework.web.cors.UrlBasedCorsConfigurationSource source =
                new org.springframework.web.cors.UrlBasedCorsConfigurationSource();

        CorsConfiguration customConfig = new CorsConfiguration();
        customConfig.setAllowCredentials(true);
        customConfig.setAllowedOriginPatterns(List.of("*", "https://trusted.nextturn.vn"));
        customConfig.setAllowedOrigins(List.of("*", "https://trusted.nextturn.vn"));

        corsConfig.registerCorsConfiguration(source, "/api/v1/auth/customer/**", customConfig);
        CorsConfiguration registered = source.getCorsConfiguration(
                new MockHttpServletRequest("POST", "/api/v1/auth/customer/otp/send"));

        assertThat(registered).isNotNull();
        assertThat(registered.getAllowedOriginPatterns()).containsExactly("https://trusted.nextturn.vn");
        assertThat(registered.getAllowedOrigins()).containsExactly("https://trusted.nextturn.vn");
    }
}
