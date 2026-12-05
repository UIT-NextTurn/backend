package com.nextturn.service.staff.impl;

import com.nextturn.dto.calendar.CalendarSettingsResponse;
import com.nextturn.dto.staff.PublicSpecialistResponse;
import com.nextturn.entity.TenantStaff;
import com.nextturn.enums.SpecialistSelectionMode;
import com.nextturn.repository.calendar.TenantShiftRepository;
import com.nextturn.service.calendar.TenantCalendarSettingsService;
import com.nextturn.service.staff.PublicSpecialistQueryService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;

/**
 * Default implementation of {@link PublicSpecialistQueryService}. Never exposes contact details
 * and returns nothing when the tenant has specialist selection disabled.
 */
@Service
public class PublicSpecialistQueryServiceImpl implements PublicSpecialistQueryService {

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
        if (resolveMode() == SpecialistSelectionMode.NONE) {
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

    private SpecialistSelectionMode resolveMode() {
        CalendarSettingsResponse settings = calendarSettingsService != null
                ? calendarSettingsService.getSettings()
                : null;
        return settings != null && settings.getSpecialistSelectionMode() != null
                ? settings.getSpecialistSelectionMode()
                : SpecialistSelectionMode.NONE;
    }
}
