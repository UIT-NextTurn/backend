-- ==============================================================================
-- NextTurn Relational Database Migration (Flyway V20261227010001)
-- Schema: Tenant Dedicated Schema (tenant_{code})
-- Description: Add composite index on tenant__time_slots (work_date, slot_start)
--              so date-filtered facility appointment queries avoid scanning all
--              historical slots and appointments.
-- Target Engine: MySQL 8.4 LTS (Oracle HeatWave Compatible) / InnoDB
-- ==============================================================================

CREATE INDEX `idx_tenant__slots_work_date_start`
    ON `tenant__time_slots` (`work_date`, `slot_start`);
