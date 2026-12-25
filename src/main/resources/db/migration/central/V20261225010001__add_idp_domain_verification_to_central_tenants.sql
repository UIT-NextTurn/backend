-- ==============================================================================
-- Migration: V20261225010001__add_idp_domain_verification_to_central_tenants.sql
-- Description: Add verified IdP email domain and DNS TXT challenge columns to central__tenants
--              to enforce domain ownership verification and global domain uniqueness.
-- ==============================================================================

ALTER TABLE `central__tenants`
    ADD COLUMN `idp_email_domain` VARCHAR(255) NULL DEFAULT NULL AFTER `organisation_id`,
    ADD COLUMN `idp_domain_verification_token` VARCHAR(128) NULL DEFAULT NULL AFTER `idp_email_domain`,
    ADD COLUMN `idp_domain_verified_at` DATETIME NULL DEFAULT NULL AFTER `idp_domain_verification_token`,
    ADD CONSTRAINT `uk_central__tenants_idp_email_domain` UNIQUE (`idp_email_domain`);
