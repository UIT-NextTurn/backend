package com.nextturn.service.calendar.impl;

import com.nextturn.dto.calendar.CalendarSettingsRequest;
import com.nextturn.dto.calendar.CalendarSettingsResponse;
import com.nextturn.entity.TenantSettings;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.SpecialistSelectionMode;
import com.nextturn.exception.AppException;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.repository.calendar.TenantSettingsRepository;
import com.nextturn.repository.calendar.TenantTimeSlotRepository;
import com.nextturn.service.BaseService;
import com.nextturn.service.calendar.TenantCalendarSettingsService;
import com.nextturn.service.tenant.TenantCacheService;
import com.nextturn.util.TenantTimeUtils;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Default implementation of {@link TenantCalendarSettingsService} managing facility-level
 * advance booking rules, lead times, cancellation deadlines, and Valkey caching.
 */
@Service
public class TenantCalendarSettingsServiceImpl extends BaseService implements TenantCalendarSettingsService {

    private static final Logger log = LoggerFactory.getLogger(TenantCalendarSettingsServiceImpl.class);

    private static final String DEFAULT_SETTINGS_ID = "tenant-settings-default";

    private final TenantSettingsRepository settingsRepository;
    private final TenantCacheService tenantCacheService;
    private TenantTimeSlotRepository timeSlotRepository;
    private Clock clock = Clock.systemUTC();

    @Autowired(required = false)
    public void setTimeSlotRepository(TenantTimeSlotRepository timeSlotRepository) {
        this.timeSlotRepository = timeSlotRepository;
    }

    @Autowired(required = false)
    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public TenantCalendarSettingsServiceImpl(
            TenantSettingsRepository settingsRepository,
            TenantCacheService tenantCacheService,
            TransactionTemplate transactionTemplate
    ) {
        super(transactionTemplate);
        this.settingsRepository = settingsRepository;
        this.tenantCacheService = tenantCacheService;
    }

    @Override
    public CalendarSettingsResponse getSettings() {
        String tenantCode = resolveCurrentTenantCode();

        // 1. Try cache first
        CalendarSettingsResponse cached = tenantCacheService.getCachedTenantCalendarSettings(tenantCode);
        if (cached != null) {
            // Normalize values cached before specialist selection or timezone existed.
            if (cached.getSpecialistSelectionMode() == null) {
                cached.setSpecialistSelectionMode(SpecialistSelectionMode.NONE);
            }
            if (cached.getTimeZone() == null || cached.getTimeZone().isBlank()) {
                cached.setTimeZone(TenantTimeUtils.DEFAULT_TIME_ZONE);
            }
            return cached;
        }

        // 2. Fetch from DB or initialize default
        TenantSettings settings = settingsRepository.findFirstByOrderByIdAsc()
                .orElseGet(() -> executeInTransaction(status -> {
                    TenantSettings defaultSettings = TenantSettings.builder()
                            .id(DEFAULT_SETTINGS_ID)
                            .minLeadTimeHours(2)
                            .maxAdvanceBookingDays(30)
                            .cancellationDeadlineHours(12)
                            .timeZone(TenantTimeUtils.DEFAULT_TIME_ZONE)
                            .updatedAt(LocalDateTime.now(Clock.systemUTC()))
                            .build();
                    return settingsRepository.save(defaultSettings);
                }));

        CalendarSettingsResponse response = CalendarSettingsResponse.fromEntity(settings);

        // 3. Cache response in Valkey
        tenantCacheService.cacheTenantCalendarSettings(tenantCode, response);

        return response;
    }

    @Override
    public CalendarSettingsResponse updateSettings(CalendarSettingsRequest request) {
        String tenantCode = resolveCurrentTenantCode();

        return executeInTransaction(status -> {
            TenantSettings settings = settingsRepository.findFirstByOrderByIdAsc()
                    .orElseGet(() -> TenantSettings.builder()
                            .id(DEFAULT_SETTINGS_ID)
                            .build());

            String previousTimeZone = TenantTimeUtils.resolveZoneId(settings.getTimeZone()).getId();

            settings.setMinLeadTimeHours(request.getMinLeadTimeHours());
            settings.setMaxAdvanceBookingDays(request.getMaxAdvanceBookingDays());
            settings.setCancellationDeadlineHours(request.getCancellationDeadlineHours());
            settings.setSpecialistSelectionMode(SpecialistSelectionMode.from(request.getSpecialistSelectionMode()));
            if (request.getTimeZone() != null && !request.getTimeZone().isBlank()) {
                try {
                    settings.setTimeZone(TenantTimeUtils.validateAndNormalizeTimeZone(request.getTimeZone()));
                } catch (IllegalArgumentException ex) {
                    throw new AppException(SystemErrorCode.INVALID_PARAMETER, ex.getMessage());
                }
            } else if (settings.getTimeZone() == null || settings.getTimeZone().isBlank()) {
                settings.setTimeZone(TenantTimeUtils.DEFAULT_TIME_ZONE);
            }
            settings.setUpdatedAt(LocalDateTime.now(clock));

            TenantSettings saved = settingsRepository.save(settings);
            settingsRepository.flush();

            String updatedTimeZone = TenantTimeUtils.resolveZoneId(saved.getTimeZone()).getId();
            if (!previousTimeZone.equals(updatedTimeZone)) {
                recomputeUpcomingSlotInstants(tenantCode, TenantTimeUtils.resolveZoneId(updatedTimeZone));
            }

            CalendarSettingsResponse response = CalendarSettingsResponse.fromEntity(saved);

            // Update cache in Valkey
            tenantCacheService.cacheTenantCalendarSettings(tenantCode, response);

            LogContract.info(log, LogDomain.CALENDAR, "calendar_settings_updated")
                    .outcome(LogOutcome.SUCCESS)
                    .tenant(tenantCode)
                    .field("minLeadTimeHours", saved.getMinLeadTimeHours())
                    .field("maxAdvanceDays", saved.getMaxAdvanceBookingDays())
                    .field("cancelDeadlineHours", saved.getCancellationDeadlineHours())
                    .field("specialistSelectionMode", saved.getSpecialistSelectionMode())
                    .emit();

            return response;
        });
    }

    private void recomputeUpcomingSlotInstants(String tenantCode, ZoneId newZone) {
        if (timeSlotRepository == null) {
            return;
        }
        LocalDate minDate = LocalDate.now(clock.withZone(newZone)).minusDays(1);
        List<TenantTimeSlot> upcomingSlots = timeSlotRepository.findByWorkDateGreaterThanEqual(minDate);
        if (upcomingSlots == null || upcomingSlots.isEmpty()) {
            return;
        }
        Set<ServiceDateKey> cacheKeys = new LinkedHashSet<>();
        for (TenantTimeSlot slot : upcomingSlots) {
            slot.setSlotStartAt(TenantTimeUtils.toUtcInstant(slot.getWorkDate(), slot.getSlotStart(), newZone));
            slot.setSlotEndAt(TenantTimeUtils.toUtcInstant(slot.getWorkDate(), slot.getSlotEnd(), newZone));
            if (slot.getService() != null && slot.getService().getId() != null && slot.getWorkDate() != null) {
                cacheKeys.add(new ServiceDateKey(slot.getService().getId(), slot.getWorkDate()));
            }
        }
        timeSlotRepository.saveAll(upcomingSlots);
        timeSlotRepository.flush();

        if (tenantCacheService != null) {
            for (ServiceDateKey key : cacheKeys) {
                tenantCacheService.evictTenantSlots(tenantCode, key.serviceId(), key.workDate());
            }
        }
    }

    private record ServiceDateKey(String serviceId, LocalDate workDate) {}
}

