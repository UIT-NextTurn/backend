-- ==============================================================================
-- NextTurn Relational Database Migration (Flyway V20261228010001)
-- Schema: Tenant Dedicated Schema (tenant_{code})
-- Description: Persist immutable audit trail entries for consensual Service Point
--              reassignments (specific provider or auto-route) across Appointments
--              (before check-in) and Queue Tickets (during or after check-in).
-- Target Engine: MySQL 8.4 LTS (Oracle HeatWave Compatible) / InnoDB
-- ==============================================================================

CREATE TABLE IF NOT EXISTS `tenant__provider_reassignment_audits` (
    `id` CHAR(36) NOT NULL,
    `appointment_id` CHAR(36) NULL,
    `ticket_id` CHAR(36) NULL,
    `actor_id` VARCHAR(100) NOT NULL,
    `previous_provider_id` CHAR(36) NULL,
    `new_provider_id` CHAR(36) NULL,
    `assignment_mode` VARCHAR(20) NOT NULL,
    `reason` VARCHAR(500) NULL,
    `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT `pk_tenant__provider_reassignment_audits` PRIMARY KEY (`id`),
    CONSTRAINT `fk_tenant__reassign_audit_appointment` FOREIGN KEY (`appointment_id`)
        REFERENCES `tenant__appointments` (`id`) ON DELETE SET NULL,
    CONSTRAINT `fk_tenant__reassign_audit_ticket` FOREIGN KEY (`ticket_id`)
        REFERENCES `tenant__queue_tickets` (`id`) ON DELETE SET NULL,
    CONSTRAINT `chk_tenant__reassign_audit_mode` CHECK (`assignment_mode` IN ('SPECIFIC', 'AUTO_ROUTE')),
    INDEX `idx_tenant__reassign_audit_apt_time` (`appointment_id`, `created_at`),
    INDEX `idx_tenant__reassign_audit_tkt_time` (`ticket_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
