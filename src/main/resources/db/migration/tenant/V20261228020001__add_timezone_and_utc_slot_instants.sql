-- Add explicit IANA timezone to tenant settings and UTC instant bounds to time slots.
-- Existing offset-naive time_slots rows remain readable via tenant__tenant_settings.time_zone.

ALTER TABLE `tenant__tenant_settings`
    ADD COLUMN `time_zone` VARCHAR(64) NOT NULL DEFAULT 'UTC' AFTER `specialist_selection_mode`;

ALTER TABLE `tenant__time_slots`
    ADD COLUMN `slot_start_at` DATETIME(6) NULL AFTER `slot_end`,
    ADD COLUMN `slot_end_at` DATETIME(6) NULL AFTER `slot_start_at`;
