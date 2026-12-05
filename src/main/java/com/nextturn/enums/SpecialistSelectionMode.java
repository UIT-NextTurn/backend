package com.nextturn.enums;

/**
 * Tenant-level policy controlling whether customers may express a preferred
 * {@code SPECIALIST} during appointment booking.
 * <p>
 * {@link #NONE} (default) preserves the SRS behavior where no staff identity is
 * exposed on public booking; {@link #OPTIONAL} enables the public specialist
 * picker while assignment remains best-effort and never reserves capacity.
 */
public enum SpecialistSelectionMode {

    NONE,
    OPTIONAL;

    /**
     * Safely parses a persisted/request value, defaulting to {@link #NONE} for
     * {@code null}, blank, or unrecognized input.
     */
    public static SpecialistSelectionMode from(String value) {
        if (value == null || value.isBlank()) {
            return NONE;
        }
        try {
            return SpecialistSelectionMode.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return NONE;
        }
    }
}
