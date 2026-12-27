package com.nextturn.service.calendar;

import com.nextturn.dto.calendar.CalendarSettingsResponse;
import com.nextturn.enums.TimeSlotStatus;
import com.nextturn.repository.calendar.TenantTimeSlotRepository;
import com.nextturn.service.calendar.impl.TenantTimeSlotQueryServiceImpl;
import com.nextturn.service.tenant.TenantCacheService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TenantTimeSlotQueryServiceTest {

    @Mock
    private TenantTimeSlotRepository timeSlotRepository;

    @Mock
    private TenantCacheService tenantCacheService;

    @Mock
    private TenantCalendarSettingsService calendarSettingsService;

    @InjectMocks
    private TenantTimeSlotQueryServiceImpl service;

    @Test
    @DisplayName("getAvailableDatesInRange: clamps date window to tenant maxAdvanceBookingDays and queries AVAILABLE slots")
    void clampsToTenantMaxAdvanceDays() {
        LocalDate today = LocalDate.now();
        when(calendarSettingsService.getSettings()).thenReturn(CalendarSettingsResponse.builder()
                .minLeadTimeHours(2)
                .maxAdvanceBookingDays(14)
                .build());
        List<LocalDate> expected = List.of(today.plusDays(1), today.plusDays(5));
        when(timeSlotRepository.findAvailableDatesInRange(
                eq("srv-1"),
                any(LocalDate.class),
                any(LocalDate.class),
                eq(TimeSlotStatus.AVAILABLE),
                any(LocalDate.class),
                any(LocalTime.class)
        )).thenReturn(expected);

        List<LocalDate> result = service.getAvailableDatesInRange(
                "srv-1", today.minusDays(3), today.plusDays(40));

        assertThat(result).isEqualTo(expected);

        ArgumentCaptor<LocalDate> fromCaptor = ArgumentCaptor.forClass(LocalDate.class);
        ArgumentCaptor<LocalDate> toCaptor = ArgumentCaptor.forClass(LocalDate.class);
        verify(timeSlotRepository).findAvailableDatesInRange(
                eq("srv-1"),
                fromCaptor.capture(),
                toCaptor.capture(),
                eq(TimeSlotStatus.AVAILABLE),
                any(LocalDate.class),
                any(LocalTime.class)
        );
        assertThat(fromCaptor.getValue()).isAfterOrEqualTo(today);
        assertThat(toCaptor.getValue()).isEqualTo(today.plusDays(14));
    }

    @Test
    @DisplayName("getAvailableDatesInRange: caps untrusted oversized ranges to 60 inclusive days even when tenant setting exceeds 60")
    void capsOversizedRangeTo60InclusiveDays() {
        LocalDate today = LocalDate.now();
        when(calendarSettingsService.getSettings()).thenReturn(CalendarSettingsResponse.builder()
                .minLeadTimeHours(0)
                .maxAdvanceBookingDays(180)
                .build());
        when(timeSlotRepository.findAvailableDatesInRange(
                eq("srv-1"),
                any(LocalDate.class),
                any(LocalDate.class),
                eq(TimeSlotStatus.AVAILABLE),
                any(LocalDate.class),
                any(LocalTime.class)
        )).thenReturn(List.of(today.plusDays(1)));

        service.getAvailableDatesInRange("srv-1", today, today.plusDays(365));

        ArgumentCaptor<LocalDate> toCaptor = ArgumentCaptor.forClass(LocalDate.class);
        verify(timeSlotRepository).findAvailableDatesInRange(
                eq("srv-1"),
                eq(today),
                toCaptor.capture(),
                eq(TimeSlotStatus.AVAILABLE),
                any(LocalDate.class),
                any(LocalTime.class)
        );
        assertThat(toCaptor.getValue()).isEqualTo(today.plusDays(59));
    }

    @Test
    @DisplayName("getAvailableDatesInRange: returns empty list without querying DB when range is outside booking window or invalid")
    void outOfWindowOrInvalidArgs_ReturnsEmptyWithoutDbQuery() {
        LocalDate today = LocalDate.now();
        when(calendarSettingsService.getSettings()).thenReturn(CalendarSettingsResponse.builder()
                .minLeadTimeHours(2)
                .maxAdvanceBookingDays(10)
                .build());

        assertThat(service.getAvailableDatesInRange("srv-1", today.plusDays(15), today.plusDays(25))).isEmpty();
        assertThat(service.getAvailableDatesInRange("srv-1", today.minusDays(5), today.minusDays(1))).isEmpty();
        assertThat(service.getAvailableDatesInRange(" ", today, today.plusDays(5))).isEmpty();
        assertThat(service.getAvailableDatesInRange("srv-1", today.plusDays(5), today.plusDays(2))).isEmpty();

        verify(timeSlotRepository, never()).findAvailableDatesInRange(any(), any(), any(), any(), any(), any());
    }
}
