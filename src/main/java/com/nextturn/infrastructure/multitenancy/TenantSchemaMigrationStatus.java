package com.nextturn.infrastructure.multitenancy;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-wide readiness flag for tenant schema migrations.
 * <p>
 * Scheduled background sweeps must not query tenant tables while
 * {@link TenantSchemaMigrationRunner} is still applying Flyway migrations: a scheduler that fires
 * during startup can otherwise hit a column added by the migration that has not been applied to a
 * tenant schema yet (for example {@code tenant__appointments.requested_provider_id}).
 * <p>
 * The flag defaults to {@code true} so deployments that manage migrations outside the application
 * (runner bean absent or disabled) keep running their schedulers. When the runner bean is created it
 * marks the status not-ready, then marks it ready after every tenant has been migrated.
 */
public final class TenantSchemaMigrationStatus {

    private static final AtomicBoolean READY = new AtomicBoolean(true);

    private TenantSchemaMigrationStatus() {
    }

    public static boolean isReady() {
        return READY.get();
    }

    public static void markNotReady() {
        READY.set(false);
    }

    public static void markReady() {
        READY.set(true);
    }
}
