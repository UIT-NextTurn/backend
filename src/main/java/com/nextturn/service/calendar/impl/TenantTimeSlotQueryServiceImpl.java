package com.nextturn.service.calendar.impl;

import com.nextturn.dto.calendar.CalendarSettingsResponse;
import com.nextturn.dto.calendar.TimeSlotResponse;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.TimeSlotStatus;
import com.nextturn.repository.calendar.TenantTimeSlotRepository;
import com.nextturn.service.BaseService;
import com.nextturn.service.calendar.TenantCalendarSettingsService;
import com.nextturn.service.calendar.TenantTimeSlotQueryService;
import com.nextturn.service.tenant.TenantCacheService;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Default implementation of {@link TenantTimeSlotQueryService} providing cached queries for booking slots
 * and enforcing facility advance booking and lead-time policies (REQ-APT-01).
 */
@Service
public class TenantTimeSlotQueryServiceImpl extends BaseService implements TenantTimeSlotQueryService {

    public static final int MAX_BOOKING_WINDOW_CAP_DAYS = 60;
    private static final int DEFAULT_MIN_LEAD_TIME_HOURS = 2;
    private static final int DEFAULT_MAX_ADVANCE_BOOKING_DAYS = 30;
    private static final Logger log = LoggerFactory.getLogger(TenantTimeSlotQueryServiceImpl.class);

    private final TenantTimeSlotRepository timeSlotRepository;
    private final TenantCacheService tenantCacheService;
    private final TenantCalendarSettingsService calendarSettingsService;

    @Autowired
    public TenantTimeSlotQueryServiceImpl(
            TenantTimeSlotRepository timeSlotRepository,
            TenantCacheService tenantCacheService,
            @Autowired(required = false) TenantCalendarSettingsService calendarSettingsService,
            @Autowired(required = false) TransactionTemplate transactionTemplate
    ) {
        super(transactionTemplate);
        this.timeSlotRepository = timeSlotRepository;
        this.tenantCacheService = tenantCacheService;
        this.calendarSettingsService = calendarSettingsService;
    }

    public TenantTimeSlotQueryServiceImpl(
            TenantTimeSlotRepository timeSlotRepository,
            TenantCacheService tenantCacheService,
            TransactionTemplate transactionTemplate
    ) {
        this(timeSlotRepository, tenantCacheService, null, transactionTemplate);
    }

    @Override
    @Transactional(readOnly = true)
    public List<TimeSlotResponse> getAvailableSlots(String serviceId, LocalDate workDate) {
        String tenantCode = resolveCurrentTenantCode();

        // Check Valkey cache first
        List<TimeSlotResponse> responses = tenantCacheService.getCachedTenantSlots(tenantCode, serviceId, workDate);
        if (responses != null) {
            LogContract.debug(log, LogDomain.CALENDAR, "slots_cache_hit")
                    .outcome(LogOutcome.SUCCESS)
                    .tenant(tenantCode)
                    .field("count", responses.size())
                    .field("serviceId", serviceId)
                    .field("workDate", workDate)
                    .emit();
        } else {
            // Cache miss: query database
            LogContract.debug(log, LogDomain.CALENDAR, "slots_cache_miss")
                    .outcome(LogOutcome.SUCCESS)
                    .tenant(tenantCode)
                    .field("serviceId", serviceId)
                    .field("workDate", workDate)
                    .emit();
            List<TenantTimeSlot> slots = timeSlotRepository
                    .findByServiceIdAndWorkDateAndStatusOrderBySlotStartAsc(serviceId, workDate, TimeSlotStatus.AVAILABLE);

            responses = slots.stream()
                    .map(TimeSlotResponse::fromEntity)
                    .collect(Collectors.toList());

            // Populate cache
            tenantCacheService.cacheTenantSlots(tenantCode, serviceId, workDate, responses);
        }

        return applyTenantBookingPolicyFilter(responses, workDate);
    }

    private List<TimeSlotResponse> applyTenantBookingPolicyFilter(List<TimeSlotResponse> slots, LocalDate workDate) {
        if (slots == null || slots.isEmpty() || calendarSettingsService == null || workDate == null) {
            return slots;
        }
        CalendarSettingsResponse settings = calendarSettingsService.getSettings();
        if (settings == null) {
            return slots;
        }

        int minLeadHours = settings.getMinLeadTimeHours() != null ? settings.getMinLeadTimeHours() : 2;
        int maxAdvanceDays = settings.getMaxAdvanceBookingDays() != null ? settings.getMaxAdvanceBookingDays() : 30;

        LocalDate today = LocalDate.now();
        if (workDate.isBefore(today) || workDate.isAfter(today.plusDays(maxAdvanceDays))) {
            return List.of();
        }

        LocalDateTime earliestAllowedStart = LocalDateTime.now().plusHours(minLeadHours);
        return slots.stream()
                .filter(slot -> slot.getSlotStart() == null
                        || !LocalDateTime.of(workDate, slot.getSlotStart()).isBefore(earliestAllowedStart))
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<TimeSlotResponse> getAllSlotsForDate(String serviceId, LocalDate workDate) {
        List<TenantTimeSlot> slots = timeSlotRepository
                .findByServiceIdAndWorkDateOrderBySlotStartAsc(serviceId, workDate);

        return slots.stream()
                .map(TimeSlotResponse::fromEntity)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<LocalDate> getAvailableDatesInRange(String serviceId, LocalDate fromDate, LocalDate toDate) {
        if (serviceId == null || serviceId.isBlank() || fromDate == null || toDate == null || toDate.isBefore(fromDate)) {
            return List.of();
        }

        CalendarSettingsResponse settings = calendarSettingsService != null
                ? calendarSettingsService.getSettings()
                : null;
        int minLeadHours = settings != null && settings.getMinLeadTimeHours() != null
                ? Math.max(0, settings.getMinLeadTimeHours())
                : DEFAULT_MIN_LEAD_TIME_HOURS;
        int maxAdvanceDays = settings != null && settings.getMaxAdvanceBookingDays() != null
                ? Math.max(0, settings.getMaxAdvanceBookingDays())
                : DEFAULT_MAX_ADVANCE_BOOKING_DAYS;

        int cappedAdvanceDays = Math.min(maxAdvanceDays, MAX_BOOKING_WINDOW_CAP_DAYS - 1);
        LocalDate today = LocalDate.now();
        LocalDate maxAllowedDate = today.plusDays(cappedAdvanceDays);

        LocalDateTime earliestAllowedStart = LocalDateTime.now().plusHours(minLeadHours);
        if (earliestAllowedStart.getNano() > 0) {
            earliestAllowedStart = earliestAllowedStart.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
        }
        LocalDate earliestDate = earliestAllowedStart.toLocalDate();
        LocalTime earliestTime = earliestAllowedStart.toLocalTime();

        LocalDate effectiveFromDate = fromDate.isBefore(today) ? today : fromDate;
        if (effectiveFromDate.isBefore(earliestDate)) {
            effectiveFromDate = earliestDate;
        }
        LocalDate effectiveToDate = toDate.isAfter(maxAllowedDate) ? maxAllowedDate : toDate;
        if (effectiveToDate.isBefore(effectiveFromDate)) {
            return List.of();
        }

        List<LocalDate> dates = timeSlotRepository.findAvailableDatesInRange(
                serviceId.trim(),
                effectiveFromDate,
                effectiveToDate,
                TimeSlotStatus.AVAILABLE,
                earliestDate,
                earliestTime
        );
        return dates != null ? dates : List.of();
    }
}

