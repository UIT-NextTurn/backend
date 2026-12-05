-- ==============================================================================
-- NextTurn Relational Database Migration (Flyway V20261205010001)
-- Schema: Tenant Dedicated Schema (tenant_{code})
-- Description: Add an optional configurable "requested specialist" preference to
--              appointment booking (owner-configurable, default OFF/NONE). The
--              preference never reserves per-staff capacity; slots remain
--              service-level per REQ-APT-01, REQ-STAFF-02, and REQ-CAL-02.
-- Target Engine: MySQL 8.4 LTS (Oracle HeatWave Compatible) / InnoDB
-- ==============================================================================

ALTER TABLE `tenant__tenant_settings`
    ADD COLUMN `specialist_selection_mode` VARCHAR(20) NOT NULL DEFAULT 'NONE' AFTER `cancellation_deadline_hours`;

ALTER TABLE `tenant__appointments`
    ADD COLUMN `requested_provider_id` CHAR(36) NULL AFTER `slot_id`,
    ADD CONSTRAINT `fk_tenant__apt_requested_provider` FOREIGN KEY (`requested_provider_id`)
        REFERENCES `tenant__staffs` (`id`) ON DELETE SET NULL,
    ADD INDEX `idx_tenant__apt_requested_provider` (`requested_provider_id`);
