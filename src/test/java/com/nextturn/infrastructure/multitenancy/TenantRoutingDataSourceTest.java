package com.nextturn.infrastructure.multitenancy;

import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantRoutingDataSourceTest {

    private final TenantRoutingDataSource routingDataSource = new TenantRoutingDataSource();

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    @DisplayName("Should default to 'nextturn_master' when no tenant context is present")
    void shouldDefaultToMasterSchemaWhenNoTenantContext() {
        TenantContextHolder.clear();
        Object lookupKey = routingDataSource.determineCurrentLookupKey();
        assertThat(lookupKey).isEqualTo(TenantRoutingDataSource.CENTRAL_SCHEMA);
        assertThat(lookupKey).isEqualTo("nextturn_master");
    }

    @Test
    @DisplayName("Should return 'tenant_{tenant_code}' when tenant context is active")
    void shouldReturnTenantSchemaWhenTenantContextIsActive() {
        TenantContextHolder.setTenantCode("hospital_hcm");
        Object lookupKey = routingDataSource.determineCurrentLookupKey();
        assertThat(lookupKey).isEqualTo("tenant_hospital_hcm");
    }

    @Test
    @DisplayName("Should trim and lowercase tenant code in schema name")
    void shouldNormalizeTenantCode() {
        TenantContextHolder.setTenantCode("  CLINIC_DA_NANG  ");
        Object lookupKey = routingDataSource.determineCurrentLookupKey();
        assertThat(lookupKey).isEqualTo("tenant_clinic_da_nang");
    }

    @Test
    @DisplayName("Should revert to 'nextturn_master' when tenant context is cleared")
    void shouldRevertToMasterAfterClear() {
        TenantContextHolder.setTenantCode("branch_hn");
        assertThat(routingDataSource.determineCurrentLookupKey()).isEqualTo("tenant_branch_hn");

        TenantContextHolder.clear();
        assertThat(routingDataSource.determineCurrentLookupKey()).isEqualTo("nextturn_master");
    }

    @Test
    @DisplayName("Should throw TenantException(TENANT_NOT_FOUND) and close connection when tenant schema does not exist")
    void shouldThrowTenantNotFoundAndCloseConnectionOnUnknownTenantSchema() throws SQLException {
        DataSource delegate = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(delegate.getConnection()).thenReturn(connection);
        doThrow(new SQLException("Unknown database 'tenant_missing-tenant'", "42000", 1049))
                .when(connection).setCatalog("tenant_missing-tenant");

        TenantRoutingDataSource ds = new TenantRoutingDataSource(delegate);
        TenantContextHolder.setTenantCode("missing-tenant");

        assertThatThrownBy(ds::getConnection)
                .isInstanceOf(TenantException.class)
                .satisfies(ex -> {
                    TenantException te = (TenantException) ex;
                    assertThat(te.getCode()).isEqualTo(TenantErrorCode.TENANT_NOT_FOUND.code());
                    assertThat(te.getMessage()).contains("missing-tenant");
                });
        verify(connection).close();
    }

    @Test
    @DisplayName("Should keep IllegalStateException and close connection when central schema switch fails")
    void shouldThrowIllegalStateAndCloseConnectionWhenCentralSchemaFails() throws SQLException {
        DataSource delegate = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(delegate.getConnection()).thenReturn(connection);
        doThrow(new SQLException("Unknown database 'nextturn_master'", "42000", 1049))
                .when(connection).setCatalog("nextturn_master");

        TenantRoutingDataSource ds = new TenantRoutingDataSource(delegate);
        TenantContextHolder.clear();

        assertThatThrownBy(ds::getConnection)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nextturn_master");
        verify(connection).close();
    }

    @Test
    @DisplayName("Should keep IllegalStateException and close connection on non-1049 SQL error")
    void shouldThrowIllegalStateAndCloseConnectionOnOtherSqlErrors() throws SQLException {
        DataSource delegate = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(delegate.getConnection()).thenReturn(connection);
        doThrow(new SQLException("Access denied", "28000", 1045))
                .when(connection).setCatalog("tenant_shop-b");

        TenantRoutingDataSource ds = new TenantRoutingDataSource(delegate);
        TenantContextHolder.setTenantCode("shop-b");

        assertThatThrownBy(ds::getConnection)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tenant_shop-b");
        verify(connection).close();
    }
}
