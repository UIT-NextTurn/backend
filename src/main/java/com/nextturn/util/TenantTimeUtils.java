package com.nextturn.util;

import com.nextturn.dto.calendar.CalendarSettingsResponse;
import com.nextturn.entity.TenantSettings;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.service.calendar.TenantCalendarSettingsService;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.DateTimeException;

/**
 * Stateless UTC+0 timezone and timestamp conversion utilities.
 * Never hardcodes a single regional timezone; defaults to UTC when a tenant timezone is unset.
 */
public final class TenantTimeUtils {

    public static final String DEFAULT_TIME_ZONE = "UTC";

    private TenantTimeUtils() {
    }

    /**
     * Resolves the current tenant's {@link ZoneId} from the cached {@link TenantCalendarSettingsService},
     * falling back to UTC when the service or {@code timeZone} are absent or invalid.
     */
    public static ZoneId resolveTenantZoneId(TenantCalendarSettingsService calendarSettingsService) {
        if (calendarSettingsService == null) {
            return ZoneOffset.UTC;
        }
        CalendarSettingsResponse settings = calendarSettingsService.getSettings();
        return resolveZoneId(settings != null ? settings.getTimeZone() : null);
    }

    /**
     * Resolves a {@link ZoneId} from the given {@link TenantSettings}, falling back to UTC
     * when settings or {@code timeZone} are absent or invalid.
     */
    public static ZoneId resolveTenantZoneId(TenantSettings settings) {
        return resolveZoneId(settings != null ? settings.getTimeZone() : null);
    }

    /**
     * Resolves an IANA timezone identifier or offset string to a {@link ZoneId}, defaulting to UTC.
     */
    public static ZoneId resolveZoneId(String rawTimeZone) {
        if (rawTimeZone == null || rawTimeZone.isBlank()) {
            return ZoneOffset.UTC;
        }
        try {
            return ZoneId.of(rawTimeZone.trim());
        } catch (DateTimeException ex) {
            return ZoneOffset.UTC;
        }
    }

    /**
     * Validates an IANA timezone identifier or offset string, throwing {@link IllegalArgumentException}
     * if invalid.
     */
    public static String validateAndNormalizeTimeZone(String rawTimeZone) {
        if (rawTimeZone == null || rawTimeZone.isBlank()) {
            return DEFAULT_TIME_ZONE;
        }
        String trimmed = rawTimeZone.trim();
        try {
            return ZoneId.of(trimmed).getId();
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException("Invalid IANA timeZone: " + trimmed, ex);
        }
    }

    /**
     * Resolves a {@link TenantTimeSlot}'s start bound as a UTC {@link Instant}.
     * Prefers the persisted UTC {@code slotStartAt} instant when present; otherwise converts
     * {@code (workDate, slotStart)} using the tenant's configured {@link ZoneId}.
     */
    public static Instant resolveSlotStartInstant(TenantTimeSlot slot, ZoneId tenantZone) {
        if (slot == null) {
            return null;
        }
        if (slot.getSlotStartAt() != null) {
            return slot.getSlotStartAt();
        }
        return toUtcInstant(slot.getWorkDate(), slot.getSlotStart(), tenantZone);
    }

    /**
     * Resolves a {@link TenantTimeSlot}'s end bound as a UTC {@link Instant}.
     * Prefers the persisted UTC {@code slotEndAt} instant when present; otherwise converts
     * {@code (workDate, slotEnd)} using the tenant's configured {@link ZoneId}.
     */
    public static Instant resolveSlotEndInstant(TenantTimeSlot slot, ZoneId tenantZone) {
        if (slot == null) {
            return null;
        }
        if (slot.getSlotEndAt() != null) {
            return slot.getSlotEndAt();
        }
        return toUtcInstant(slot.getWorkDate(), slot.getSlotEnd(), tenantZone);
    }

    /**
     * Converts an offset-naive local date and time in {@code zone} to a UTC {@link Instant}.
     * <p>
     * Uses deterministic {@link ZonedDateTime#of(LocalDate, LocalTime, ZoneId)} rules for DST transitions:
     * spring-forward gaps shift forward by the gap duration, and fall-back overlaps resolve to the earlier offset.
     */
    public static Instant toUtcInstant(LocalDate workDate, LocalTime localTime, ZoneId zone) {
        if (workDate == null || localTime == null) {
            return null;
        }
        ZoneId effectiveZone = zone != null ? zone : ZoneOffset.UTC;
        return ZonedDateTime.of(workDate, localTime, effectiveZone).toInstant();
    }
}
