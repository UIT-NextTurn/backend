package com.nextturn.infrastructure.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One-shot migration entrypoint used by {@code --nextturn.migration-only=true}.
 * <p>
 * Runs the central {@code nextturn_master} Flyway migration followed by every active/suspended
 * tenant schema, then lets the process exit. This mode intentionally does not start Spring,
 * Tomcat, security, JPA, or value-added SSE components, so operators can apply pure-DB or
 * Expand/Contract migrations without restarting a live backend (and without dropping SSE clients).
 */
public class TenantMigrationCli {

    private static final Logger log = LoggerFactory.getLogger(TenantMigrationCli.class);
    private static final String TENANT_SCHEMA_PREFIX = "tenant_";

    private static final String SELECT_TENANTS_SQL = """
            SELECT tenant_code
            FROM central__tenants
            WHERE is_deleted = 0
              AND status IN ('ACTIVE', 'SUSPENDED')
            ORDER BY tenant_code
            """;

    private static final String SCHEMA_EXISTS_SQL =
            "SELECT SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMATA WHERE SCHEMA_NAME = ?";

    private final MigrationSettings settings;
    private final DataSource dataSource;

    public TenantMigrationCli(MigrationSettings settings) {
        this(settings, buildDataSource(settings));
    }

    TenantMigrationCli(MigrationSettings settings, DataSource dataSource) {
        this.settings = settings;
        this.dataSource = dataSource;
    }

    public record MigrationReport(
            boolean centralMigrated,
            int tenantsMigrated,
            int tenantsSkipped,
            List<String> failures
    ) {
        public boolean successful() {
            return failures.isEmpty();
        }
    }

    /**
     * Executes the full migration and returns a process exit code ({@code 0} success, {@code 1} failure).
     */
    public int execute() {
        log.info("[MIGRATION] One-shot migration starting url={} central={} tenants={}",
                settings.datasourceUrl(), settings.includeCentral(), settings.includeTenants());
        try {
            MigrationReport report = migrate();
            log.info("[MIGRATION] Finished centralMigrated={} tenantsMigrated={} tenantsSkipped={} failures={}",
                    report.centralMigrated(), report.tenantsMigrated(), report.tenantsSkipped(), report.failures());
            if (!report.successful()) {
                report.failures().forEach(failure -> log.error("[MIGRATION] {}", failure));
                return 1;
            }
            return 0;
        } catch (Exception ex) {
            log.error("[MIGRATION] Fatal migration error: {}", ex.getMessage(), ex);
            return 1;
        }
    }

    public MigrationReport migrate() {
        boolean centralMigrated = false;
        if (settings.includeCentral()) {
            migrateSchema(null, settings.centralLocations());
            centralMigrated = true;
        }

        int tenantsMigrated = 0;
        int tenantsSkipped = 0;
        List<String> failures = new ArrayList<>();

        if (settings.includeTenants()) {
            List<String> tenantCodes;
            try {
                tenantCodes = discoverTenantCodes();
            } catch (Exception ex) {
                throw new IllegalStateException(
                        "Unable to read tenant catalog from central__tenants: " + ex.getMessage(), ex);
            }
            for (String tenantCode : tenantCodes) {
                String schemaName = TENANT_SCHEMA_PREFIX + tenantCode;
                try {
                    if (!schemaExists(schemaName)) {
                        tenantsSkipped++;
                        log.warn("[MIGRATION] Skipping tenant={} reason=Schema does not exist", tenantCode);
                        continue;
                    }
                    migrateSchema(schemaName, settings.tenantLocations());
                    tenantsMigrated++;
                    log.info("[MIGRATION] Tenant schema migrated tenant={} schema={}", tenantCode, schemaName);
                } catch (Exception ex) {
                    failures.add("tenant=" + tenantCode + " schema=" + schemaName + " error=" + ex.getMessage());
                }
            }
        }

        return new MigrationReport(centralMigrated, tenantsMigrated, tenantsSkipped, failures);
    }

    protected void migrateSchema(String schemaName, String locations) {
        var configuration = Flyway.configure()
                .dataSource(dataSource)
                .locations(locations)
                .baselineOnMigrate(settings.baselineOnMigrate());
        if (schemaName != null) {
            configuration = configuration.schemas(schemaName).defaultSchema(schemaName);
        }
        MigrateResult result = configuration.load().migrate();
        log.info("[MIGRATION] Flyway migrate schema={} applied={} locations={}",
                schemaName != null ? schemaName : "nextturn_master",
                result != null ? result.migrationsExecuted : 0,
                locations);
    }

    protected List<String> discoverTenantCodes() throws SQLException {
        List<String> codes = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_TENANTS_SQL);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                String code = rs.getString(1);
                if (code == null || code.isBlank()) {
                    continue;
                }
                codes.add(code);
            }
        }
        return applyFilter(codes, settings.tenantFilter());
    }

    /**
     * Normalizes tenant codes to lowercase and keeps only those matching the optional allow-list.
     */
    static List<String> applyFilter(List<String> rawCodes, List<String> allowList) {
        List<String> filtered = new ArrayList<>();
        if (rawCodes == null) {
            return filtered;
        }
        for (String code : rawCodes) {
            if (code == null || code.isBlank()) {
                continue;
            }
            String normalized = code.trim().toLowerCase(Locale.ROOT);
            if (!allowList.isEmpty() && !allowList.contains(normalized)) {
                continue;
            }
            filtered.add(normalized);
        }
        return filtered;
    }

    protected boolean schemaExists(String schemaName) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SCHEMA_EXISTS_SQL)) {
            statement.setString(1, schemaName);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static DataSource buildDataSource(MigrationSettings settings) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(settings.datasourceUrl());
        dataSource.setUsername(settings.username());
        dataSource.setPassword(settings.password());
        return dataSource;
    }
}