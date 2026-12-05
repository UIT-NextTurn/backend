package com.nextturn.scheduler;

import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.TenantStatus;
import com.nextturn.infrastructure.multitenancy.TenantSchemaMigrationStatus;
import com.nextturn.repository.auth.CentralTenantRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TenantSchedulerSweepSupportTest {

    private CentralTenantRepository repository;

    @BeforeEach
    void setUp() {
        repository = mock(CentralTenantRepository.class);
    }

    @AfterEach
    void resetReadiness() {
        TenantSchemaMigrationStatus.markReady();
    }

    @Test
    @DisplayName("Sweeps are skipped while tenant schema migrations are still running")
    void skipsWhileMigrationsAreRunning() {
        TenantSchemaMigrationStatus.markNotReady();
        AtomicInteger invocations = new AtomicInteger();

        int affected = TenantSchedulerSweepSupport.runAcrossActiveTenants(
                LoggerFactory.getLogger(TenantSchedulerSweepSupportTest.class),
                "test_sweep",
                repository,
                tenant -> {
                    invocations.incrementAndGet();
                    return 1;
                }
        );

        assertThat(affected).isZero();
        assertThat(invocations).hasValue(0);
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("Sweeps run across active tenants once migrations are ready")
    void runsAfterMigrationsAreReady() {
        TenantSchemaMigrationStatus.markReady();
        when(repository.findAll()).thenReturn(List.of(
                CentralTenant.builder().tenantCode("shop-b").status(TenantStatus.ACTIVE).isDeleted(false).build(),
                CentralTenant.builder().tenantCode("deleted").status(TenantStatus.ACTIVE).isDeleted(true).build()
        ));
        AtomicInteger invocations = new AtomicInteger();

        int affected = TenantSchedulerSweepSupport.runAcrossActiveTenants(
                LoggerFactory.getLogger(TenantSchedulerSweepSupportTest.class),
                "test_sweep",
                repository,
                tenant -> {
                    invocations.incrementAndGet();
                    return 2;
                }
        );

        assertThat(affected).isEqualTo(2);
        assertThat(invocations).hasValue(1);
    }
}
