package com.nextturn.infrastructure.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TenantMigrationCliTest {

    private static MigrationSettings settings(boolean central, boolean tenants, List<String> filter) {
        return new MigrationSettings(
                "jdbc:mysql://db:3306/nextturn_master",
                "user",
                "pass",
                central,
                tenants,
                "classpath:db/migration/central",
                "classpath:db/migration/tenant",
                true,
                filter
        );
    }

    private static TenantMigrationCli cli(
            MigrationSettings settings,
            List<String> tenants,
            List<String> existingSchemas,
            List<String> migrateCalls
    ) {
        return new TenantMigrationCli(settings, mock(DataSource.class)) {
            @Override
            protected List<String> discoverTenantCodes() {
                return tenants;
            }

            @Override
            protected boolean schemaExists(String schemaName) {
                return existingSchemas.contains(schemaName);
            }

            @Override
            protected void migrateSchema(String schemaName, String locations) {
                migrateCalls.add(schemaName == null ? "central" : schemaName);
            }
        };
    }

    @Test
    @DisplayName("migrates central schema then every existing tenant schema")
    void migrate_centralAndTenants() {
        List<String> calls = new ArrayList<>();
        TenantMigrationCli cli = cli(settings(true, true, List.of()),
                List.of("shop-b", "spa-a"),
                List.of("tenant_shop-b", "tenant_spa-a"),
                calls);

        TenantMigrationCli.MigrationReport report = cli.migrate();

        assertThat(calls).containsExactly("central", "tenant_shop-b", "tenant_spa-a");
        assertThat(report.centralMigrated()).isTrue();
        assertThat(report.tenantsMigrated()).isEqualTo(2);
        assertThat(report.tenantsSkipped()).isZero();
        assertThat(report.successful()).isTrue();
    }

    @Test
    @DisplayName("skips tenants whose schema does not exist")
    void migrate_skipsMissingSchema() {
        List<String> calls = new ArrayList<>();
        TenantMigrationCli cli = cli(settings(false, true, List.of()),
                List.of("shop-b", "ghost"),
                List.of("tenant_shop-b"),
                calls);

        TenantMigrationCli.MigrationReport report = cli.migrate();

        assertThat(calls).containsExactly("tenant_shop-b");
        assertThat(report.centralMigrated()).isFalse();
        assertThat(report.tenantsMigrated()).isEqualTo(1);
        assertThat(report.tenantsSkipped()).isEqualTo(1);
        assertThat(report.successful()).isTrue();
    }

    @Test
    @DisplayName("isolates per-tenant migration failures and reports them")
    void migrate_isolatesFailures() {
        List<String> calls = new ArrayList<>();
        TenantMigrationCli cli = new TenantMigrationCli(settings(true, true, List.of()), mock(DataSource.class)) {
            @Override
            protected List<String> discoverTenantCodes() {
                return List.of("shop-b", "spa-a");
            }

            @Override
            protected boolean schemaExists(String schemaName) {
                return true;
            }

            @Override
            protected void migrateSchema(String schemaName, String locations) {
                if ("tenant_shop-b".equals(schemaName)) {
                    throw new RuntimeException("boom");
                }
                calls.add(schemaName == null ? "central" : schemaName);
            }
        };

        TenantMigrationCli.MigrationReport report = cli.migrate();

        assertThat(calls).containsExactly("central", "tenant_spa-a");
        assertThat(report.tenantsMigrated()).isEqualTo(1);
        assertThat(report.failures()).hasSize(1);
        assertThat(report.failures().get(0)).contains("tenant=shop-b").contains("boom");
        assertThat(report.successful()).isFalse();
    }

    @Test
    @DisplayName("applyFilter normalizes to lowercase and keeps only allow-listed tenants")
    void applyFilter_normalizesAndFilters() {
        assertThat(TenantMigrationCli.applyFilter(java.util.Arrays.asList(" Shop-B ", "spa-a", "", null), List.of("shop-b")))
                .containsExactly("shop-b");
        assertThat(TenantMigrationCli.applyFilter(List.of("Shop-B", "SPA-A"), List.of()))
                .containsExactly("shop-b", "spa-a");
        assertThat(TenantMigrationCli.applyFilter(null, List.of("x"))).isEmpty();
        assertThat(TenantMigrationCli.applyFilter(List.of(), List.of())).isEmpty();
    }

    @Test
    @DisplayName("execute returns 1 on fatal tenant discovery failure, 0 on success")
    void execute_exitCodes() {
        List<String> calls = new ArrayList<>();
        TenantMigrationCli ok = cli(settings(true, true, List.of()), List.of("shop-b"), List.of("tenant_shop-b"), calls);
        assertThat(ok.execute()).isZero();

        TenantMigrationCli failing = new TenantMigrationCli(settings(true, true, List.of()), mock(DataSource.class)) {
            @Override
            protected List<String> discoverTenantCodes() throws SQLException {
                throw new SQLException("catalog down");
            }

            @Override
            protected void migrateSchema(String schemaName, String locations) {
                // no-op
            }
        };
        assertThat(failing.execute()).isEqualTo(1);
    }
}