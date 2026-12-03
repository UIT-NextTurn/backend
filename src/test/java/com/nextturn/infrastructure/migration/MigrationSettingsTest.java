package com.nextturn.infrastructure.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MigrationSettingsTest {

    private static final UnaryOperator<String> NO_PROPS = key -> null;
    private static final UnaryOperator<String> NO_ENV = key -> null;

    @Test
    @DisplayName("isMigrationOnly: detects --nextturn.migration-only bare flag and =true/false values")
    void isMigrationOnly_fromArgs() {
        assertThat(MigrationSettings.isMigrationOnly(new String[]{"--nextturn.migration-only"})).isTrue();
        assertThat(MigrationSettings.isMigrationOnly(new String[]{"--nextturn.migration-only=true"})).isTrue();
        assertThat(MigrationSettings.isMigrationOnly(new String[]{"--nextturn.migration-only=false"})).isFalse();
        assertThat(MigrationSettings.isMigrationOnly(new String[]{"--other"})).isFalse();
        assertThat(MigrationSettings.isMigrationOnly(new String[]{})).isFalse();
        assertThat(MigrationSettings.isMigrationOnly(null)).isFalse();
    }

    @Test
    @DisplayName("resolve: CLI args override system props, env, env-file, and defaults")
    void resolve_precedence() {
        Properties envFile = new Properties();
        envFile.setProperty("SPRING_DATASOURCE_URL", "jdbc:mysql://file:3306/m");
        envFile.setProperty("SPRING_DATASOURCE_USERNAME", "file-user");
        envFile.setProperty("SPRING_DATASOURCE_PASSWORD", "file-pass");
        UnaryOperator<String> sysProps = key -> "spring.datasource.username".equals(key) ? "sys-user" : null;
        UnaryOperator<String> env = key -> "SPRING_DATASOURCE_PASSWORD".equals(key) ? "env-pass" : null;

        MigrationSettings settings = MigrationSettings.resolve(
                new String[]{"--spring.datasource.url=jdbc:mysql://cli:3306/m"},
                envFile,
                sysProps,
                env
        );

        assertThat(settings.datasourceUrl()).isEqualTo("jdbc:mysql://cli:3306/m");
        assertThat(settings.username()).isEqualTo("sys-user");
        assertThat(settings.password()).isEqualTo("env-pass");
        assertThat(settings.includeCentral()).isTrue();
        assertThat(settings.includeTenants()).isTrue();
        assertThat(settings.centralLocations()).isEqualTo(MigrationSettings.DEFAULT_CENTRAL_LOCATIONS);
        assertThat(settings.tenantLocations()).isEqualTo(MigrationSettings.DEFAULT_TENANT_LOCATIONS);
        assertThat(settings.baselineOnMigrate()).isTrue();
        assertThat(settings.tenantFilter()).isEmpty();
    }

    @Test
    @DisplayName("resolve: parses include flags, tenant filter CSV, and boolean values")
    void resolve_flagsAndFilter() {
        MigrationSettings settings = MigrationSettings.resolve(
                new String[]{
                        "--spring.datasource.url=jdbc:mysql://db:3306/nextturn_master",
                        "--nextturn.migration.include-central=false",
                        "--nextturn.migration.include-tenants=true",
                        "--nextturn.migration.baseline-on-migrate=no",
                        "--nextturn.migration.tenants= Shop-B , spa-a ,, "
                },
                new Properties(),
                NO_PROPS,
                NO_ENV
        );

        assertThat(settings.includeCentral()).isFalse();
        assertThat(settings.includeTenants()).isTrue();
        assertThat(settings.baselineOnMigrate()).isFalse();
        assertThat(settings.tenantFilter()).containsExactly("shop-b", "spa-a");
        assertThat(settings.username()).isEqualTo(MigrationSettings.DEFAULT_USERNAME);
        assertThat(settings.password()).isEmpty();
    }

    @Test
    @DisplayName("resolve: falls back to env-file values when no CLI/system/env override is present")
    void resolve_envFileFallback() {
        Properties envFile = new Properties();
        envFile.setProperty("SPRING_DATASOURCE_URL", "jdbc:mysql://file:3306/m");
        envFile.setProperty("SPRING_DATASOURCE_USERNAME", "file-user");
        envFile.setProperty("SPRING_DATASOURCE_PASSWORD", "file-pass");

        MigrationSettings settings = MigrationSettings.resolve(new String[]{}, envFile, NO_PROPS, NO_ENV);

        assertThat(settings.datasourceUrl()).isEqualTo("jdbc:mysql://file:3306/m");
        assertThat(settings.username()).isEqualTo("file-user");
        assertThat(settings.password()).isEqualTo("file-pass");
    }

    @Test
    @DisplayName("resolve: rejects blank datasource URL")
    void resolve_missingUrlThrows() {
        assertThatThrownBy(() -> MigrationSettings.resolve(new String[]{"--foo=bar"}, new Properties(), NO_PROPS, NO_ENV))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Missing datasource URL");
    }

    @Test
    @DisplayName("parseArgs: parses --key=value and bare boolean flags, ignoring non-flag tokens")
    void parseArgs_variants() {
        var parsed = MigrationSettings.parseArgs(new String[]{"pos", "--a=1", "--b", "--c=x=y"});
        assertThat(parsed).containsEntry("a", "1").containsEntry("b", "true").containsEntry("c", "x=y");
        assertThat(parsed).doesNotContainKey("pos");
        assertThat(MigrationSettings.parseArgs(null)).isEmpty();
    }

    @Test
    @DisplayName("resolve: env var name is derived from dotted key")
    void resolve_environmentVariableLookup() {
        UnaryOperator<String> env = key ->
                "SPRING_DATASOURCE_URL".equals(key) ? "jdbc:mysql://env:3306/m" : null;

        MigrationSettings settings = MigrationSettings.resolve(new String[]{}, new Properties(), NO_PROPS, env);

        assertThat(settings.datasourceUrl()).isEqualTo("jdbc:mysql://env:3306/m");
    }

    @Test
    @DisplayName("resolve: explicit tenant filter is lowercased and trimmed")
    void resolve_tenantFilterNormalization() {
        MigrationSettings settings = MigrationSettings.resolve(
                new String[]{
                        "--spring.datasource.url=jdbc:mysql://db:3306/m",
                        "--nextturn.migration.tenants=" + String.join(",", List.of(" A ", "B"))
                },
                new Properties(),
                NO_PROPS,
                NO_ENV
        );
        assertThat(settings.tenantFilter()).containsExactly("a", "b");
    }
}