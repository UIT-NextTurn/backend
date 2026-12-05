package com.nextturn.infrastructure.multitenancy;

import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.TenantStatus;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.service.tenant.TenantDatabaseProvisioningService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Startup runner applying pending Flyway tenant schema migrations across all provisioned
 * non-deleted tenants (*tự động đồng bộ migration Flyway cho các schema tenant hiện có khi khởi động*).
 * <p>
 * Central Flyway only migrates {@code nextturn_master}, while {@link TenantDatabaseProvisioningService}
 * previously ran tenant migrations only when provisioning a brand-new tenant. Without this runner,
 * existing tenants miss newly added columns (such as {@code counter_label} or {@code feedback_token})
 * and fail queries on {@code tenant__queue_tickets} with {@code 500 SYS_005}.
 */
@Component
@ConditionalOnProperty(name = "spring.flyway.enabled", havingValue = "true", matchIfMissing = true)
public class TenantSchemaMigrationRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TenantSchemaMigrationRunner.class);

    private final CentralTenantRepository centralTenantRepository;
    private final TenantDatabaseProvisioningService provisioningService;
    private final boolean enabled;

    @Autowired
    public TenantSchemaMigrationRunner(
            @Autowired(required = false) CentralTenantRepository centralTenantRepository,
            @Autowired(required = false) TenantDatabaseProvisioningService provisioningService,
            @Value("${nextturn.multitenancy.migrate-tenants-on-startup:true}") boolean enabled
    ) {
        this.centralTenantRepository = centralTenantRepository;
        this.provisioningService = provisioningService;
        this.enabled = enabled;
        // Gate background schedulers until every tenant has been migrated on this boot.
        TenantSchemaMigrationStatus.markNotReady();
    }

    @Override
    public void run(ApplicationArguments args) {
        migrateAllExistingTenants();
    }

    /**
     * Migrates every non-deleted provisioned tenant schema sequentially with per-tenant fault isolation.
     */
    public int migrateAllExistingTenants() {
        if (!enabled || centralTenantRepository == null || provisioningService == null) {
            LogContract.debug(log, LogDomain.TENANT, "startup_tenant_migrations")
                    .outcome(LogOutcome.SKIPPED)
                    .reason(!enabled ? "Disabled by configuration" : "Required repositories/services unavailable")
                    .emit();
            TenantSchemaMigrationStatus.markReady();
            return 0;
        }

        LogContract.bindNewTraceId();
        try {
            List<CentralTenant> tenants = centralTenantRepository.findAll();
            int migrated = 0;
            int failed = 0;

            for (CentralTenant tenant : tenants) {
                if (tenant == null || Boolean.TRUE.equals(tenant.getIsDeleted())) {
                    continue;
                }
                if (tenant.getStatus() != TenantStatus.ACTIVE && tenant.getStatus() != TenantStatus.SUSPENDED) {
                    continue;
                }
                String tenantCode = tenant.getTenantCode();
                if (tenantCode == null || tenantCode.isBlank()) {
                    continue;
                }
                String cleanCode = tenantCode.trim().toLowerCase();
                try {
                    provisioningService.migrateTenantSchema(cleanCode);
                    migrated++;
                } catch (Exception ex) {
                    failed++;
                    LogContract.error(log, LogDomain.TENANT, "startup_tenant_migration")
                            .outcome(LogOutcome.FAILED)
                            .tenant(cleanCode)
                            .causeWithStack(ex)
                            .emit();
                }
            }

            LogContract.info(log, LogDomain.TENANT, "startup_tenant_migrations")
                    .outcome(failed == 0 ? LogOutcome.SUCCESS : LogOutcome.DEGRADED)
                    .field("migratedCount", migrated)
                    .field("failedCount", failed)
                    .emit();
            return migrated;
        } finally {
            LogContract.clearTraceId();
            TenantSchemaMigrationStatus.markReady();
        }
    }
}
