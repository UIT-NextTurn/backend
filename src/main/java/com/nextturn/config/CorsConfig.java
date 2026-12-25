package com.nextturn.config;

import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

@Configuration
public class CorsConfig {

    private static final Logger log = LoggerFactory.getLogger(CorsConfig.class);

    @Value("${cors.allowed-origin-patterns:http://localhost:3000,http://localhost:5173,http://127.0.0.1:3000,http://127.0.0.1:5173}")
    private List<String> allowedOriginPatterns;

    @Value("${cors.allowed-headers:Origin,Content-Type,Accept,Authorization,X-Requested-With,X-Tenant-Code,X-Tenant-Id,X-Widget-Key,Last-Event-ID}")
    private List<String> allowedHeaders;

    @Value("${cors.allowed-methods:GET,POST,PUT,PATCH,DELETE,OPTIONS}")
    private List<String> allowedMethods;

    @Value("${cors.max-age:3600}")
    private Long maxAge;

    @Value("${cors.allow-credentials:true}")
    private Boolean allowCredentials;

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        boolean credentialsEnabled = Boolean.TRUE.equals(allowCredentials);
        config.setAllowCredentials(credentialsEnabled);

        List<String> trimmedOrigins = allowedOriginPatterns == null ? List.of() :
                allowedOriginPatterns.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        List<String> trimmedHeaders = allowedHeaders == null ? List.of() :
                allowedHeaders.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        List<String> trimmedMethods = allowedMethods == null ? List.of() :
                allowedMethods.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();

        config.setAllowedOriginPatterns(trimmedOrigins);
        config.setAllowedHeaders(trimmedHeaders);
        config.setAllowedMethods(trimmedMethods);
        config.setMaxAge(maxAge);

        // Widget endpoints embedded in external websites allow cross-origin JSON requests with X-Widget-Key
        // without browser cookies/credentials; domain whitelist validation is enforced at application layer (REQ-AUTH-06).
        CorsConfiguration widgetConfig = new CorsConfiguration();
        widgetConfig.setAllowCredentials(false);
        widgetConfig.setAllowedOriginPatterns(List.of("*"));
        widgetConfig.setAllowedHeaders(trimmedHeaders);
        widgetConfig.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
        widgetConfig.setMaxAge(maxAge);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        registerCorsConfiguration(source, "/api/v1/auth/customer/**", widgetConfig);
        registerCorsConfiguration(source, "/**", config);
        return source;
    }

    void registerCorsConfiguration(UrlBasedCorsConfigurationSource source, String pattern, CorsConfiguration config) {
        sanitizeWildcardWithCredentials(config);
        source.registerCorsConfiguration(pattern, config);
    }

    private void sanitizeWildcardWithCredentials(CorsConfiguration config) {
        if (!Boolean.TRUE.equals(config.getAllowCredentials())) {
            return;
        }
        List<String> originPatterns = config.getAllowedOriginPatterns();
        if (originPatterns != null && originPatterns.stream().anyMatch(origin -> "*".equals(origin.trim()))) {
            LogContract.warn(log, LogDomain.SECURITY, "cors_wildcard_with_credentials_rejected")
                    .outcome(LogOutcome.REJECTED)
                    .reason("Wildcard '*' origin is prohibited when credentials are enabled")
                    .emit();
            config.setAllowedOriginPatterns(
                    originPatterns.stream()
                            .filter(origin -> !"*".equals(origin.trim()))
                            .toList()
            );
        }
        List<String> origins = config.getAllowedOrigins();
        if (origins != null && origins.stream().anyMatch(origin -> "*".equals(origin.trim()))) {
            LogContract.warn(log, LogDomain.SECURITY, "cors_wildcard_with_credentials_rejected")
                    .outcome(LogOutcome.REJECTED)
                    .reason("Wildcard '*' origin is prohibited when credentials are enabled")
                    .emit();
            config.setAllowedOrigins(
                    origins.stream()
                            .filter(origin -> !"*".equals(origin.trim()))
                            .toList()
            );
        }
    }

    @Bean
    public CorsFilter corsFilter(CorsConfigurationSource corsConfigurationSource) {
        return new CorsFilter(corsConfigurationSource);
    }
}
