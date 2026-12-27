package com.nextturn.service.staff.impl;

import com.nextturn.dto.calendar.CalendarSettingsResponse;
import com.nextturn.dto.staff.PublicSpecialistAvailabilityResponse;
import com.nextturn.dto.staff.PublicSpecialistDateRow;
import com.nextturn.dto.staff.PublicSpecialistResponse;
import com.nextturn.entity.TenantStaff;
import com.nextturn.enums.SpecialistSelectionMode;
import com.nextturn.repository.calendar.TenantShiftRepository;
import com.nextturn.service.calendar.TenantCalendarSettingsService;
import com.nextturn.service.staff.PublicSpecialistQueryService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Default implementation of {@link PublicSpecialistQueryService}. Never exposes contact details
 * and returns nothing when the tenant has specialist selection disabled.
 */
@Service
public class PublicSpecialistQueryServiceImpl implements PublicSpecialistQueryService {

    public static final int MAX_BOOKING_WINDOW_CAP_DAYS = 60;
    private static final int DEFAULT_MAX_ADVANCE_BOOKING_DAYS = 30;

    private final TenantShiftRepository shiftRepository;
    private final TenantCalendarSettingsService calendarSettingsService;

    public PublicSpecialistQueryServiceImpl(
            TenantShiftRepository shiftRepository,
            TenantCalendarSettingsService calendarSettingsService
    ) {
        this.shiftRepository = shiftRepository;
        this.calendarSettingsService = calendarSettingsService;
    }

    @Override
    @Transactional(readOnly = true)
    public List<PublicSpecialistResponse> listEligibleSpecialists(String serviceId, LocalDate date) {
        if (serviceId == null || serviceId.isBlank() || date == null) {
            return List.of();
        }
        if (resolveMode(resolveSettings()) == SpecialistSelectionMode.NONE) {
            return List.of();
        }
        List<TenantStaff> specialists = shiftRepository.findEligibleSpecialistsForServiceOnDate(
                serviceId.trim(), date
        );
        if (specialists == null || specialists.isEmpty()) {
            return List.of();
        }
        return specialists.stream()
                .map(PublicSpecialistResponse::fromEntity)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<PublicSpecialistAvailabilityResponse> listEligibleSpecialistsInRange(
            String serviceId,
            LocalDate fromDate,
            LocalDate toDate
    ) {
        if (serviceId == null || serviceId.isBlank() || fromDate == null || toDate == null || toDate.isBefore(fromDate)) {
            return List.of();
        }
        CalendarSettingsResponse settings = resolveSettings();
        if (resolveMode(settings) == SpecialistSelectionMode.NONE) {
            return List.of();
        }

        int maxAdvanceDays = settings != null && settings.getMaxAdvanceBookingDays() != null
                ? settings.getMaxAdvanceBookingDays()
                : DEFAULT_MAX_ADVANCE_BOOKING_DAYS;
        int maxSpanDays = Math.min(Math.max(0, maxAdvanceDays), MAX_BOOKING_WINDOW_CAP_DAYS - 1);
        LocalDate maxAllowedToDate = fromDate.plusDays(maxSpanDays);
        LocalDate effectiveToDate = toDate.isAfter(maxAllowedToDate) ? maxAllowedToDate : toDate;

        List<PublicSpecialistDateRow> rows = shiftRepository.findEligibleSpecialistDatesInRange(
                serviceId.trim(), fromDate, effectiveToDate
        );
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }

        Map<String, SpecialistAccumulator> byId = new LinkedHashMap<>();
        for (PublicSpecialistDateRow row : rows) {
            if (row == null || row.id() == null || row.workDate() == null) {
                continue;
            }
            SpecialistAccumulator acc = byId.computeIfAbsent(
                    row.id(),
                    ignored -> new SpecialistAccumulator(row.id(), row.staffCode(), row.fullName())
            );
            acc.dates.add(row.workDate());
        }

        List<PublicSpecialistAvailabilityResponse> results = new ArrayList<>(byId.size());
        for (SpecialistAccumulator acc : byId.values()) {
            results.add(PublicSpecialistAvailabilityResponse.builder()
                    .id(acc.id)
                    .staffCode(acc.staffCode)
                    .fullName(acc.fullName)
                    .availableDates(List.copyOf(acc.dates))
                    .build());
        }
        return results;
    }

    private CalendarSettingsResponse resolveSettings() {
        return calendarSettingsService != null ? calendarSettingsService.getSettings() : null;
    }

    private SpecialistSelectionMode resolveMode(CalendarSettingsResponse settings) {
        return settings != null && settings.getSpecialistSelectionMode() != null
                ? settings.getSpecialistSelectionMode()
                : SpecialistSelectionMode.NONE;
    }

    private static final class SpecialistAccumulator {
        private final String id;
        private final String staffCode;
        private final String fullName;
        private final TreeSet<LocalDate> dates = new TreeSet<>();

        private SpecialistAccumulator(String id, String staffCode, String fullName) {
            this.id = id;
            this.staffCode = staffCode;
            this.fullName = fullName;
        }
    }
}
