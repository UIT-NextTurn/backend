package com.nextturn.service.ticket.impl;

import com.nextturn.dto.ticket.IssueTicketRequest;
import com.nextturn.entity.CentralTenant;
import com.nextturn.entity.CentralTenantQuota;
import com.nextturn.entity.TenantAppointment;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantShift;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.AppointmentStatus;
import com.nextturn.enums.ServiceStatus;
import com.nextturn.enums.ShiftStatus;
import com.nextturn.enums.TicketStatus;
import com.nextturn.exception.appointment.AppointmentErrorCode;
import com.nextturn.exception.appointment.AppointmentException;
import com.nextturn.exception.ticket.TicketErrorCode;
import com.nextturn.exception.ticket.TicketException;
import com.nextturn.repository.appointment.TenantAppointmentRepository;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.repository.calendar.TenantShiftRepository;
import com.nextturn.repository.service.TenantServiceRepository;
import com.nextturn.repository.tenant.CentralTenantQuotaRepository;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.service.calendar.TenantCalendarSettingsService;
import com.nextturn.service.ticket.TenantTicketValidator;
import com.nextturn.util.TenantTimeUtils;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Default implementation of {@link TenantTicketValidator} enforcing service availability,
 * appointment QR check-in time windows ({@code [-15m, +10m]}), walk-in capacity, duplicate prevention,
 * and tenant daily ticket quotas (REQ-TICKET-01, REQ-CHECK-IN-01, REQ-CHECK-IN-02).
 */
@Component
public class TenantTicketValidatorImpl implements TenantTicketValidator {

    private static final Logger log = LoggerFactory.getLogger(TenantTicketValidatorImpl.class);
    private static final int CHECKIN_EARLY_MINUTES = 15;
    private static final int CHECKIN_LATE_MINUTES = 10;

    private final TenantServiceRepository serviceRepository;
    private final TenantAppointmentRepository appointmentRepository;
    private final TenantQueueTicketRepository ticketRepository;
    private final TenantShiftRepository shiftRepository;
    private final CentralTenantRepository centralTenantRepository;
    private final CentralTenantQuotaRepository quotaRepository;
    private final TenantCalendarSettingsService calendarSettingsService;
    private final Clock clock;

    @Autowired
    public TenantTicketValidatorImpl(
            TenantServiceRepository serviceRepository,
            TenantAppointmentRepository appointmentRepository,
            TenantQueueTicketRepository ticketRepository,
            @Autowired(required = false) TenantShiftRepository shiftRepository,
            @Autowired(required = false) CentralTenantRepository centralTenantRepository,
            @Autowired(required = false) CentralTenantQuotaRepository quotaRepository,
            @Autowired(required = false) TenantCalendarSettingsService calendarSettingsService,
            @Autowired(required = false) Clock clock
    ) {
        this.serviceRepository = serviceRepository;
        this.appointmentRepository = appointmentRepository;
        this.ticketRepository = ticketRepository;
        this.shiftRepository = shiftRepository;
        this.centralTenantRepository = centralTenantRepository;
        this.quotaRepository = quotaRepository;
        this.calendarSettingsService = calendarSettingsService;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public TenantTicketValidatorImpl(
            TenantServiceRepository serviceRepository,
            TenantAppointmentRepository appointmentRepository,
            TenantQueueTicketRepository ticketRepository,
            TenantShiftRepository shiftRepository,
            CentralTenantRepository centralTenantRepository,
            CentralTenantQuotaRepository quotaRepository
    ) {
        this(serviceRepository, appointmentRepository, ticketRepository, shiftRepository,
                centralTenantRepository, quotaRepository, null, Clock.systemUTC());
    }

    public TenantTicketValidatorImpl(
            TenantServiceRepository serviceRepository,
            TenantAppointmentRepository appointmentRepository,
            TenantQueueTicketRepository ticketRepository,
            TenantShiftRepository shiftRepository,
            CentralTenantRepository centralTenantRepository,
            CentralTenantQuotaRepository quotaRepository,
            Clock clock
    ) {
        this(serviceRepository, appointmentRepository, ticketRepository, shiftRepository,
                centralTenantRepository, quotaRepository, null, clock);
    }

    @Override
    public TenantService validateActiveService(String serviceId) {
        if (serviceId == null || serviceId.isBlank()) {
            throw new TicketException(TicketErrorCode.SERVICE_UNAVAILABLE_FOR_TICKET);
        }
        TenantService service = serviceRepository.findByIdAndIsDeletedFalse(serviceId.trim())
                .orElseThrow(() -> new TicketException(TicketErrorCode.SERVICE_UNAVAILABLE_FOR_TICKET));
        if (service.getStatus() != ServiceStatus.ACTIVE) {
            throw new TicketException(TicketErrorCode.SERVICE_UNAVAILABLE_FOR_TICKET);
        }
        return service;
    }

    @Override
    public TenantAppointment validateAppointmentForCheckIn(IssueTicketRequest request, LocalDate today) {
        TenantAppointment appointment = resolveAppointment(request);

        if (appointment.getStatus() == AppointmentStatus.CANCELLED || appointment.getStatus() == AppointmentStatus.NO_SHOW) {
            throw new AppointmentException(AppointmentErrorCode.APPOINTMENT_NOT_FOUND, "Cuộc hẹn đã bị hủy hoặc đánh dấu vắng mặt.");
        }

        if (appointment.getSlot() == null || appointment.getSlot().getWorkDate() == null) {
            throw new AppointmentException(AppointmentErrorCode.APPOINTMENT_NOT_FOUND);
        }

        ZoneId tenantZone = TenantTimeUtils.resolveTenantZoneId(calendarSettingsService);
        // Strictly server-authoritative UTC time
        Instant now = Instant.now(clock);

        TenantTimeSlot slot = appointment.getSlot();
        Instant slotStartAt = TenantTimeUtils.resolveSlotStartInstant(slot, tenantZone);
        Instant earliestAllowed = slotStartAt != null ? slotStartAt.minus(CHECKIN_EARLY_MINUTES, ChronoUnit.MINUTES) : null;
        Instant latestAllowed = slotStartAt != null ? slotStartAt.plus(CHECKIN_LATE_MINUTES, ChronoUnit.MINUTES) : null;

        LocalDate effectiveToday = today != null ? today : now.atZone(tenantZone).toLocalDate();
        LocalDate appointmentDate = slot.getWorkDate();
        boolean withinUtcWindow = slotStartAt != null
                && !now.isBefore(earliestAllowed)
                && !now.isAfter(latestAllowed);
        boolean windowOverlapsToday = slotStartAt != null && (
                earliestAllowed.atZone(tenantZone).toLocalDate().equals(effectiveToday)
                        || latestAllowed.atZone(tenantZone).toLocalDate().equals(effectiveToday)
        );
        if (!appointmentDate.equals(effectiveToday) && !withinUtcWindow && !windowOverlapsToday) {
            throw new TicketException(TicketErrorCode.APPOINTMENT_WRONG_DATE);
        }

        // If already checked in, allow caller to handle idempotency
        if (appointment.getStatus() == AppointmentStatus.CHECKED_IN) {
            return appointment;
        }

        if (appointment.getStatus() != AppointmentStatus.CONFIRMED) {
            throw new AppointmentException(AppointmentErrorCode.APPOINTMENT_NOT_CONFIRMED);
        }

        // Check-in time window: [appointmentStart - 15 minutes, appointmentStart + 10 minutes] in UTC+0 (REQ-CHECK-IN-01)
        if (slotStartAt != null) {
            if (now.isBefore(earliestAllowed)) {
                Map<String, Object> errorData = buildCheckInWindowErrorData(
                        now, earliestAllowed, latestAllowed, slotStartAt, appointment
                );
                LocalTime displaySlotStart = slot.getSlotStart() != null
                        ? slot.getSlotStart()
                        : slotStartAt.atZone(tenantZone).toLocalTime();
                LocalTime displayEarliest = earliestAllowed.atZone(tenantZone).toLocalTime();
                String msg = String.format(
                        "Bạn đến quá sớm so với giờ hẹn (%s). Vui lòng quét mã lại trong khoảng thời gian từ %s để được xếp hàng.",
                        displaySlotStart,
                        displayEarliest
                );
                throw new TicketException(TicketErrorCode.CHECKIN_TOO_EARLY, msg, errorData);
            }

            if (now.isAfter(latestAllowed)) {
                appointment.setStatus(AppointmentStatus.NO_SHOW);
                appointmentRepository.save(appointment);
                Map<String, Object> errorData = buildCheckInWindowErrorData(
                        now, earliestAllowed, latestAllowed, slotStartAt, appointment
                );
                throw new TicketException(
                        TicketErrorCode.CHECKIN_TOO_LATE,
                        TicketErrorCode.CHECKIN_TOO_LATE.message(),
                        errorData
                );
            }
        }

        return appointment;
    }

    @Override
    public void validateWalkInEligibility(TenantService service, String customerPhone, LocalDate today) {
        if (customerPhone == null || !customerPhone.trim().matches("^[0-9]{10}$")) {
            throw new TicketException(
                    TicketErrorCode.INVALID_TICKET_STATE,
                    "Số điện thoại khách hàng phải chuẩn định dạng 10 chữ số để lấy phiếu số thứ tự."
            );
        }

        String cleanPhone = customerPhone.trim();
        if (ticketRepository != null && ticketRepository.existsByServiceIdAndCustomerPhoneAndWorkDateAndStatusIn(
                service.getId(),
                cleanPhone,
                today,
                List.of(TicketStatus.WAITING, TicketStatus.CALLING, TicketStatus.SERVING)
        )) {
            throw new TicketException(TicketErrorCode.DUPLICATE_ACTIVE_TICKET);
        }

        // Verify an active shift covers now and service has remaining shift capacity today (REQ-CHECK-IN-02)
        if (shiftRepository != null && ticketRepository != null) {
            List<TenantShift> todayShifts = shiftRepository.searchShifts(
                    today, null, null, null, service.getId(), ShiftStatus.SCHEDULED
            );
            LocalTime nowTime = LocalTime.now(clock.withZone(TenantTimeUtils.resolveTenantZoneId(calendarSettingsService)));
            boolean hasActiveShiftNow = todayShifts.stream()
                    .anyMatch(s -> !s.getShiftStart().isAfter(nowTime) && s.getShiftEnd().isAfter(nowTime));
            if (todayShifts.isEmpty() || !hasActiveShiftNow) {
                LogContract.warn(log, LogDomain.TICKET, "walkin_intake_rejected")
                        .outcome(LogOutcome.REJECTED)
                        .field("serviceCode", service.getServiceCode())
                        .field("time", nowTime)
                        .reason("No active shift open")
                        .emit();
                throw new TicketException(TicketErrorCode.WALK_IN_CAPACITY_FULL);
            }

            int standardDuration = (service.getStandardDuration() != null && service.getStandardDuration() > 0)
                    ? service.getStandardDuration()
                    : 15;
            long totalShiftMinutes = todayShifts.stream()
                    .filter(s -> !s.getShiftStart().isAfter(nowTime))
                    .mapToLong(s -> Duration.between(s.getShiftStart(), s.getShiftEnd()).toMinutes())
                    .sum();
            long maxShiftCapacity = Math.max(1L, totalShiftMinutes / standardDuration);
            long todayIssuedForService = ticketRepository.countByServiceIdAndWorkDate(service.getId(), today);
            if (todayIssuedForService >= maxShiftCapacity) {
                LogContract.warn(log, LogDomain.TICKET, "walkin_capacity_full")
                        .outcome(LogOutcome.REJECTED)
                        .field("serviceCode", service.getServiceCode())
                        .field("workDate", today)
                        .field("issued", todayIssuedForService)
                        .field("maxCapacity", maxShiftCapacity)
                        .emit();
                throw new TicketException(TicketErrorCode.WALK_IN_CAPACITY_FULL);
            }
        }
    }

    @Override
    public void validateTenantDailyTicketQuota(String tenantCode, LocalDate today) {
        if (centralTenantRepository == null || quotaRepository == null || ticketRepository == null
                || tenantCode == null || tenantCode.isBlank()) {
            return;
        }
        centralTenantRepository.findByTenantCodeIgnoreCaseAndIsDeletedFalse(tenantCode)
                .flatMap(t -> quotaRepository.findByTenantId(t.getId()))
                .ifPresent(quota -> {
                    Integer dailyLimit = quota.getDailyTicketQuota();
                    if (dailyLimit != null && dailyLimit > 0) {
                        long todayTotal = ticketRepository.countByWorkDate(today);
                        if (todayTotal >= dailyLimit) {
                            LogContract.warn(log, LogDomain.TICKET, "daily_quota_exceeded")
                                    .outcome(LogOutcome.REJECTED)
                                    .tenant(tenantCode)
                                    .field("issued", todayTotal)
                                    .field("dailyLimit", dailyLimit)
                                    .emit();
                            throw new TicketException(TicketErrorCode.DAILY_TICKET_QUOTA_EXCEEDED);
                        }
                    }
                });
    }

    private Map<String, Object> buildCheckInWindowErrorData(
            Instant now,
            Instant earliestAllowed,
            Instant latestAllowed,
            Instant slotStartAt,
            TenantAppointment appointment
    ) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("currentDateTime", now.truncatedTo(ChronoUnit.SECONDS).toString());
        data.put("earliestCheckInAt", earliestAllowed.truncatedTo(ChronoUnit.SECONDS).toString());
        data.put("latestCheckInAt", latestAllowed.truncatedTo(ChronoUnit.SECONDS).toString());
        data.put("slotStartAt", slotStartAt.truncatedTo(ChronoUnit.SECONDS).toString());
        data.put("slotStart", slotStartAt.truncatedTo(ChronoUnit.SECONDS).toString());
        if (appointment != null && appointment.getService() != null && appointment.getService().getId() != null) {
            data.put("serviceId", appointment.getService().getId());
        }
        return data;
    }

    private TenantAppointment resolveAppointment(IssueTicketRequest request) {
        if (appointmentRepository == null) {
            throw new AppointmentException(AppointmentErrorCode.APPOINTMENT_NOT_FOUND);
        }
        if (request.getQrToken() != null && !request.getQrToken().isBlank()) {
            return appointmentRepository.findByQrToken(request.getQrToken().trim())
                    .orElseThrow(() -> new AppointmentException(AppointmentErrorCode.APPOINTMENT_NOT_FOUND));
        }
        String identifier = request.getAppointmentId().trim();
        return appointmentRepository.findByIdWithDetails(identifier)
                .or(() -> appointmentRepository.findByAppointmentCodeIgnoreCase(identifier))
                .orElseThrow(() -> new AppointmentException(AppointmentErrorCode.APPOINTMENT_NOT_FOUND));
    }
}
