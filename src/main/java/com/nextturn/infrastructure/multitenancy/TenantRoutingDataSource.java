package com.nextturn.infrastructure.multitenancy;

import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Locale;

/**
 * Dynamic DataSource router for NextTurn's schema-per-tenant architecture.
 * Determines the schema lookup key dynamically:
 * <ul>
 *     <li>When tenant context exists: {@code tenant_{tenant_code}}</li>
 *     <li>When no tenant context exists: defaults to {@code nextturn_master}</li>
 * </ul>
 */
public class TenantRoutingDataSource extends AbstractRoutingDataSource {

    private static final Logger log = LoggerFactory.getLogger(TenantRoutingDataSource.class);

    public static final String CENTRAL_SCHEMA = "nextturn_master";
    public static final String TENANT_SCHEMA_PREFIX = "tenant_";
    static final int MYSQL_UNKNOWN_DATABASE_ERROR_CODE = 1049;

    public TenantRoutingDataSource() {
        setLenientFallback(true);
    }

    public TenantRoutingDataSource(DataSource defaultDataSource) {
        this();
        setDefaultTargetDataSource(defaultDataSource);
        setTargetDataSources(Collections.singletonMap(CENTRAL_SCHEMA, defaultDataSource));
        afterPropertiesSet();
    }

    @Override
    public Object determineCurrentLookupKey() {
        String tenantCode = TenantContextHolder.getTenantCode();
        if (tenantCode == null || tenantCode.isBlank()) {
            return CENTRAL_SCHEMA;
        }
        return TENANT_SCHEMA_PREFIX + tenantCode.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return acquireAndSwitchSchema(determineTargetDataSource().getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return acquireAndSwitchSchema(determineTargetDataSource().getConnection(username, password));
    }

    private Connection acquireAndSwitchSchema(Connection connection) {
        try {
            applySchema(connection);
            return connection;
        } catch (RuntimeException e) {
            closeQuietly(connection, e);
            throw e;
        }
    }

    private void closeQuietly(Connection connection, RuntimeException primary) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException closeEx) {
            primary.addSuppressed(closeEx);
        }
    }

    private void applySchema(Connection connection) {
        String schema = (String) determineCurrentLookupKey();
        try {
            if (schema != null && !schema.isBlank()) {
                connection.setCatalog(schema);
                LogContract.trace(log, LogDomain.TENANT, "schema_switch")
                        .field("schema", schema)
                        .emit();
            }
        } catch (SQLException e) {
            if (schema != null && schema.startsWith(TENANT_SCHEMA_PREFIX) && isUnknownSchemaException(e)) {
                String tenantCode = schema.substring(TENANT_SCHEMA_PREFIX.length());
                LogContract.warn(log, LogDomain.TENANT, "schema_not_found")
                        .outcome(LogOutcome.REJECTED)
                        .tenant(tenantCode)
                        .field("schema", schema)
                        .emit();
                throw new TenantException(
                        TenantErrorCode.TENANT_NOT_FOUND,
                        "Tenant not found with code: " + tenantCode
                );
            }
            LogContract.error(log, LogDomain.TENANT, "schema_switch")
                    .outcome(LogOutcome.FAILED)
                    .field("schema", schema)
                    .causeWithStack(e)
                    .emit();
            throw new IllegalStateException("Failed to switch database catalog to [" + schema + "]", e);
        }
    }

    static boolean isUnknownSchemaException(SQLException e) {
        if (e == null) {
            return false;
        }
        if (e.getErrorCode() == MYSQL_UNKNOWN_DATABASE_ERROR_CODE) {
            return true;
        }
        String message = e.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains("unknown database");
    }
}
