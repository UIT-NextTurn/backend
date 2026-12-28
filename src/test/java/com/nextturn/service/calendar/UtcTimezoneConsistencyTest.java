package com.nextturn.service.calendar;

import com.nextturn.dto.calendar.CalendarSettingsResponse;
import com.nextturn.dto.calendar.TimeSlotResponse;
import com.nextturn.entity.TenantAppointment;
import com.nextturn.entity.TenantQueueTicket;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.AppointmentStatus;
import com.nextturn.enums.TicketStatus;
import com.nextturn.enums.TimeSlotStatus;
import com.nextturn.exception.appointment.AppointmentErrorCode;
import com.nextturn.exception.appointment.AppointmentException;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.repository.appointment.TenantAppointmentRepository;
import com.nextturn.repository.calendar.TenantTimeSlotRepository;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.service.appointment.impl.TenantAppointmentValidatorImpl;
import com.nextturn.service.calendar.impl.TenantTimeSlotQueryServiceImpl;
import com.nextturn.service.queue.impl.TenantLobbySseBroadcasterImpl;
import com.nextturn.service.tenant.TenantCacheService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies UTC clock & tenant timezone consistency across Lobby SSE, TimeSlot queries,
 * and Appointment booking/cancellation validation.
 */
@ExtendWith(MockitoExtension.class)
class UtcTimezoneConsistencyTest {

    @Mock
    private TenantTimeSlotRepository timeSlotRepository;

    @Mock
    private TenantAppointmentRepository appointmentRepository;

    @Mock
    private TenantQueueTicketRepository ticketRepository;

    @Mock
    private TenantCacheService tenantCacheService;

    @Mock
    private TenantCalendarSettingsService calendarSettingsService;

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    @DisplayName("Lobby broadcaster queries tenant-local date (Dec 29) at 01:00 ICT when UTC is still Dec 28 18:00Z")
    void lobbyBroadcaster_UsesTenantLocalDateAtCrossMidnight() {
        // 2026-12-28T18:00:00Z == 2026-12-29T01:00:00+07:00 (Asia/Ho_Chi_Minh)
        Clock utcClock = Clock.fixed(Instant.parse("2026-12-28T18:00:00Z"), ZoneOffset.UTC);
        when(calendarSettingsService.getSettings()).thenReturn(
                CalendarSettingsResponse.builder().id("s-1").timeZone("Asia/Ho_Chi_Minh").build()
        );
        when(ticketRepository.findActiveLobbyTicketsByWorkDate(LocalDate.of(2026, 12, 29)))
                .thenReturn(List.of());

        TenantLobbySseBroadcasterImpl broadcaster = new TenantLobbySseBroadcasterImpl(ticketRepository, null);
        broadcaster.setClock(utcClock);
        broadcaster.setCalendarSettingsService(calendarSettingsService);

        broadcaster.subscribe("clinic-vn");

        verify(ticketRepository).findActiveLobbyTicketsByWorkDate(LocalDate.of(2026, 12, 29));
    }

    @Test
    @DisplayName("TimeSlotQueryService filters minLeadTimeHours in UTC Instant space regardless of JVM timezone")
    void timeSlotQueryService_FiltersLeadTimeInUtcSpace() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            // 03:00Z == 10:00 ICT (+07:00); minLeadTimeHours = 2 -> earliest allowed is 05:00Z (12:00 ICT)
            Clock utcClock = Clock.fixed(Instant.parse("2026-12-28T03:00:00Z"), ZoneOffset.UTC);
            LocalDate workDate = LocalDate.of(2026, 12, 28);

            when(calendarSettingsService.getSettings()).thenReturn(
                    CalendarSettingsResponse.builder()
                            .id("s-1")
                            .minLeadTimeHours(2)
                            .maxAdvanceBookingDays(30)
                            .cancellationDeadlineHours(12)
                            .timeZone("Asia/Ho_Chi_Minh")
                            .build()
            );

            TimeSlotResponse tooSoonSlot = TimeSlotResponse.builder()
                    .id("slot-1030")
                    .workDate(workDate)
                    .slotStart(LocalTime.of(10, 30))
                    .slotEnd(LocalTime.of(11, 0))
                    .slotStartAt(Instant.parse("2026-12-28T03:30:00Z")) // 30m away -> must be filtered out
                    .status(TimeSlotStatus.AVAILABLE)
                    .build();

            TimeSlotResponse validSlot = TimeSlotResponse.builder()
                    .id("slot-1230")
                    .workDate(workDate)
                    .slotStart(LocalTime.of(12, 30))
                    .slotEnd(LocalTime.of(13, 0))
                    .slotStartAt(Instant.parse("2026-12-28T05:30:00Z")) // 2h30m away -> must be kept
                    .status(TimeSlotStatus.AVAILABLE)
                    .build();

            when(tenantCacheService.getCachedTenantSlots("clinic-vn", "svc-1", workDate))
                    .thenReturn(List.of(tooSoonSlot, validSlot));

            TenantTimeSlotQueryServiceImpl queryService = new TenantTimeSlotQueryServiceImpl(
                    timeSlotRepository, tenantCacheService, calendarSettingsService, null
            );
            queryService.setClock(utcClock);

            TenantContextHolder.setTenantCode("clinic-vn");
            List<TimeSlotResponse> available = queryService.getAvailableSlots("svc-1", workDate);

            assertThat(available).extracting(TimeSlotResponse::getId).containsExactly("slot-1230");
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @DisplayName("AppointmentValidator enforces lead time, advance booking window, and cancellation deadline in UTC/tenant timezone")
    void appointmentValidator_EnforcesLeadTimeAndCancellationInUtc() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            // 03:00Z == 10:00 ICT (+07:00)
            Clock utcClock = Clock.fixed(Instant.parse("2026-12-28T03:00:00Z"), ZoneOffset.UTC);
            when(calendarSettingsService.getSettings()).thenReturn(
                    CalendarSettingsResponse.builder().id("s-1").timeZone("Asia/Ho_Chi_Minh").build()
            );

            TenantAppointmentValidatorImpl validator = new TenantAppointmentValidatorImpl(
                    appointmentRepository, timeSlotRepository, calendarSettingsService, utcClock
            );

            TenantService service = TenantService.builder().id("svc-1").build();
            // 10:30 ICT == 03:30Z (only 30 min away)
            TenantTimeSlot soonSlot = TenantTimeSlot.builder()
                    .id("slot-1030")
                    .service(service)
                    .workDate(LocalDate.of(2026, 12, 28))
                    .slotStart(LocalTime.of(10, 30))
                    .slotEnd(LocalTime.of(11, 0))
                    .slotStartAt(Instant.parse("2026-12-28T03:30:00Z"))
                    .build();

            // Lead time = 2h -> 10:30 ICT must be rejected even on a UTC JVM where local clock is 03:00
            assertThatThrownBy(() -> validator.validateMinLeadTime(soonSlot, 2, LocalDateTime.of(2026, 12, 28, 3, 0)))
                    .isInstanceOf(AppointmentException.class)
                    .extracting(ex -> ((AppointmentException) ex).getCode())
                    .isEqualTo(AppointmentErrorCode.LEAD_TIME_VIOLATED.code());

            // Cancellation deadline = 2h -> 10:30 ICT is only 30 min away, so cannot cancel
            TenantAppointment appointment = TenantAppointment.builder()
                    .id("apt-1")
                    .slot(soonSlot)
                    .status(AppointmentStatus.CONFIRMED)
                    .build();
            assertThat(validator.canCustomerModifyAppointment(appointment, 2)).isFalse();

            // 13:00 ICT == 06:00Z (3h away) -> can cancel with 2h deadline
            TenantTimeSlot laterSlot = TenantTimeSlot.builder()
                    .id("slot-1300")
                    .service(service)
                    .workDate(LocalDate.of(2026, 12, 28))
                    .slotStart(LocalTime.of(13, 0))
                    .slotEnd(LocalTime.of(13, 30))
                    .slotStartAt(Instant.parse("2026-12-28T06:00:00Z"))
                    .build();
            TenantAppointment laterAppointment = TenantAppointment.builder()
                    .id("apt-2")
                    .slot(laterSlot)
                    .status(AppointmentStatus.CONFIRMED)
                    .build();
            assertThat(validator.canCustomerModifyAppointment(laterAppointment, 2)).isTrue();
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
