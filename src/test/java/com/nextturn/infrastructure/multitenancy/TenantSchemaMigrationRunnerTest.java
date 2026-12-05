package com.nextturn.infrastructure.multitenancy;

import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.TenantStatus;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.service.tenant.TenantDatabaseProvisioningService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TenantSchemaMigrationRunnerTest {

    @Mock
    private CentralTenantRepository centralTenantRepository;

    @Mock
    private TenantDatabaseProvisioningService provisioningService;

    @AfterEach
    void resetReadiness() {
        TenantSchemaMigrationStatus.markReady();
    }

    @Test
    @DisplayName("Migrates ACTIVE and SUSPENDED non-deleted tenants and skips deleted/pending/rejected tenants")
    void migrateAllExistingTenants_filtersAndNormalizes() {
        CentralTenant shopB = CentralTenant.builder().tenantCode(" Shop-B ").status(TenantStatus.ACTIVE).isDeleted(false).build();
        CentralTenant spaA = CentralTenant.builder().tenantCode("spa-a").status(TenantStatus.SUSPENDED).isDeleted(false).build();
        CentralTenant deleted = CentralTenant.builder().tenantCode("old-shop").status(TenantStatus.ACTIVE).isDeleted(true).build();
        CentralTenant pending = CentralTenant.builder().tenantCode("new-shop").status(TenantStatus.PENDING_APPROVAL).isDeleted(false).build();
        CentralTenant rejected = CentralTenant.builder().tenantCode("bad-shop").status(TenantStatus.REJECTED).isDeleted(false).build();

        when(centralTenantRepository.findAll()).thenReturn(List.of(shopB, spaA, deleted, pending, rejected));

        TenantSchemaMigrationRunner runner = new TenantSchemaMigrationRunner(centralTenantRepository, provisioningService, true);
        int count = runner.migrateAllExistingTenants();

        assertThat(count).isEqualTo(2);
        verify(provisioningService).migrateTenantSchema("shop-b");
        verify(provisioningService).migrateTenantSchema("spa-a");
        verify(provisioningService, never()).migrateTenantSchema("old-shop");
        verify(provisioningService, never()).migrateTenantSchema("new-shop");
        verify(provisioningService, never()).migrateTenantSchema("bad-shop");
    }

    @Test
    @DisplayName("Per-tenant failure is isolated so remaining active tenants still migrate")
    void migrateAllExistingTenants_isolatesFailure() {
        CentralTenant shopB = CentralTenant.builder().tenantCode("shop-b").status(TenantStatus.ACTIVE).isDeleted(false).build();
        CentralTenant spaA = CentralTenant.builder().tenantCode("spa-a").status(TenantStatus.ACTIVE).isDeleted(false).build();

        when(centralTenantRepository.findAll()).thenReturn(List.of(shopB, spaA));
        doThrow(new RuntimeException("Simulated migration error")).when(provisioningService).migrateTenantSchema("shop-b");

        TenantSchemaMigrationRunner runner = new TenantSchemaMigrationRunner(centralTenantRepository, provisioningService, true);
        int count = runner.migrateAllExistingTenants();

        assertThat(count).isEqualTo(1);
        verify(provisioningService).migrateTenantSchema("shop-b");
        verify(provisioningService).migrateTenantSchema("spa-a");
    }

    @Test
    @DisplayName("Skips migration when disabled by configuration")
    void migrateAllExistingTenants_disabled() {
        TenantSchemaMigrationRunner runner = new TenantSchemaMigrationRunner(centralTenantRepository, provisioningService, false);
        int count = runner.migrateAllExistingTenants();

        assertThat(count).isZero();
        verifyNoInteractions(centralTenantRepository, provisioningService);
    }

    @Test
    @DisplayName("Runner gates schedulers during startup and releases them after the sweep")
    void marksNotReadyOnConstructionAndReadyAfterRun() {
        TenantSchemaMigrationStatus.markReady();

        TenantSchemaMigrationRunner runner = new TenantSchemaMigrationRunner(null, null, false);
        assertThat(TenantSchemaMigrationStatus.isReady()).isFalse();

        int migrated = runner.migrateAllExistingTenants();

        assertThat(migrated).isZero();
        assertThat(TenantSchemaMigrationStatus.isReady()).isTrue();
    }
}
