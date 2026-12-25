package com.nextturn.infrastructure.security.keycloak;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeycloakPropertiesStartupValidationTest {

    @Test
    @DisplayName("Main application.yml must fail fast without fallback literals when required secrets are unset")
    void mainApplicationYml_FailsFastWhenRequiredSecretsAreUnset() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load(
                "main-application",
                new FileSystemResource("src/main/resources/application.yml")
        );

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        for (PropertySource<?> source : sources) {
            env.getPropertySources().addLast(source);
        }

        assertThatThrownBy(() -> env.getProperty("spring.datasource.password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SPRING_DATASOURCE_PASSWORD");

        assertThatThrownBy(() -> env.getProperty("keycloak.client-secret"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("KEYCLOAK_CLIENT_SECRET");

        KeycloakProperties boundProps = Binder.get(env).bind("keycloak", KeycloakProperties.class).orElse(null);
        assertThat(boundProps).isNotNull();
        assertThat(boundProps.clientSecret()).isNull();
        assertThatThrownBy(() -> boundProps.validateClientSecret(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KEYCLOAK_CLIENT_SECRET");
    }

    @Test
    @DisplayName("KeycloakProperties rejects null or blank client secret outside explicit test profiles")
    void validateClientSecret_RejectsBlankOutsideTestProfiles() {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        KeycloakProperties nullSecret = new KeycloakProperties(
                "nextturn-backend", null, "nextturn", "http://localhost:8180", null, null
        );
        KeycloakProperties blankSecret = new KeycloakProperties(
                "nextturn-backend", "   ", "nextturn", "http://localhost:8180", null, null
        );

        assertThatThrownBy(() -> nullSecret.validateClientSecret(prodEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KEYCLOAK_CLIENT_SECRET");

        assertThatThrownBy(() -> blankSecret.validateClientSecret(prodEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KEYCLOAK_CLIENT_SECRET");
    }

    @Test
    @DisplayName("KeycloakProperties allows blank client secret in explicit test and integration profiles")
    void validateClientSecret_AllowsBlankInExplicitTestProfiles() {
        KeycloakProperties blankSecret = new KeycloakProperties(
                "nextturn-backend", "", "nextturn", "http://localhost:8180", null, null
        );

        MockEnvironment testEnv = new MockEnvironment();
        testEnv.setActiveProfiles("test");
        assertThatCode(() -> blankSecret.validateClientSecret(testEnv)).doesNotThrowAnyException();

        MockEnvironment integrationEnv = new MockEnvironment();
        integrationEnv.setActiveProfiles("integration");
        assertThatCode(() -> blankSecret.validateClientSecret(integrationEnv)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("KeycloakProperties accepts non-blank client secret outside test profiles")
    void validateClientSecret_AcceptsNonBlankSecretInProduction() {
        KeycloakProperties configured = new KeycloakProperties(
                "nextturn-backend", "runtime-injected-secret", "nextturn", "http://localhost:8180", null, null
        );
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");

        assertThatCode(() -> configured.validateClientSecret(prodEnv)).doesNotThrowAnyException();
    }
}
