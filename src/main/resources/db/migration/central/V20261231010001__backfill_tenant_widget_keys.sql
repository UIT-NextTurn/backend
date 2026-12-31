-- ==============================================================================
-- NextTurn Relational Database Migration (Flyway V20261231010001)
-- Schema: Central Master Schema (nextturn_master)
-- Description: Backfill missing widget_api_key and widget_secret_key for active
--              or existing non-deleted tenants (such as seeded tenants like spa-a)
--              so every facility has valid widget integration credentials.
-- Target Engine: MySQL 8.4 LTS / InnoDB
-- ==============================================================================

UPDATE `central__tenants`
SET `widget_api_key` = CONCAT('nt_pub_', REPLACE(UUID(), '-', ''))
WHERE `is_deleted` = FALSE
  AND (`widget_api_key` IS NULL OR TRIM(`widget_api_key`) = '');

UPDATE `central__tenants`
SET `widget_secret_key` = CONCAT('nt_sec_', REPLACE(UUID(), '-', ''))
WHERE `is_deleted` = FALSE
  AND (`widget_secret_key` IS NULL OR TRIM(`widget_secret_key`) = '');
