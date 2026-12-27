package com.nextturn.service.staff;

import com.nextturn.dto.calendar.CalendarSettingsResponse;
import com.nextturn.dto.staff.PublicSpecialistAvailabilityResponse;
import com.nextturn.dto.staff.PublicSpecialistDateRow;
import com.nextturn.dto.staff.PublicSpecialistResponse;
import com.nextturn.entity.TenantStaff;
import com.nextturn.enums.SpecialistSelectionMode;
import com.nextturn.enums.StaffRole;
import com.nextturn.enums.StaffStatus;
import com.nextturn.repository.calendar.TenantShiftRepository;
import com.nextturn.service.calendar.TenantCalendarSettingsService;
import com.nextturn.service.staff.impl.PublicSpecialistQueryServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PublicSpecialistQueryServiceTest {

    @Mock
    private TenantShiftRepository shiftRepository;

    @Mock
    private TenantCalendarSettingsService calendarSettingsService;

    @InjectMocks
    private PublicSpecialistQueryServiceImpl service;

    private CalendarSettingsResponse settings(SpecialistSelectionMode mode) {
        return CalendarSettingsResponse.builder()
                .minLeadTimeHours(2)
                .maxAdvanceBookingDays(30)
                .cancellationDeadlineHours(12)
                .specialistSelectionMode(mode)
                .build();
    }

    private TenantStaff specialist() {
        return TenantStaff.builder()
                .id("stf-spec-1")
                .staffCode("STAFF-0007")
                .fullName("BS. Nguyễn Thị Lan")
                .email("lan@clinic.vn")
                .phoneNumber("0909999999")
                .role(StaffRole.SPECIALIST)
                .status(StaffStatus.ACTIVE)
                .isDeleted(false)
                .build();
    }

    @Test
    @DisplayName("listEligibleSpecialists: returns empty without querying staff when mode is NONE")
    void modeNone_ReturnsEmpty() {
        LocalDate date = LocalDate.now().plusDays(2);
        when(calendarSettingsService.getSettings()).thenReturn(settings(SpecialistSelectionMode.NONE));

        List<PublicSpecialistResponse> result = service.listEligibleSpecialists("srv-1", date);

        assertThat(result).isEmpty();
        verify(shiftRepository, never()).findEligibleSpecialistsForServiceOnDate(any(), any());
    }

    @Test
    @DisplayName("listEligibleSpecialists: maps eligible specialists to display-safe fields in OPTIONAL mode")
    void modeOptional_MapsEligibleSpecialists() {
        LocalDate date = LocalDate.now().plusDays(2);
        when(calendarSettingsService.getSettings()).thenReturn(settings(SpecialistSelectionMode.OPTIONAL));
        when(shiftRepository.findEligibleSpecialistsForServiceOnDate(eq("srv-1"), eq(date)))
                .thenReturn(List.of(specialist()));

        List<PublicSpecialistResponse> result = service.listEligibleSpecialists("srv-1", date);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getId()).isEqualTo("stf-spec-1");
        assertThat(result.get(0).getStaffCode()).isEqualTo("STAFF-0007");
        assertThat(result.get(0).getFullName()).isEqualTo("BS. Nguyễn Thị Lan");
    }

    @Test
    @DisplayName("listEligibleSpecialists: blank service or missing date yields empty list")
    void invalidArgs_ReturnsEmpty() {
        assertThat(service.listEligibleSpecialists(" ", LocalDate.now())).isEmpty();
        assertThat(service.listEligibleSpecialists("srv-1", null)).isEmpty();
    }

    @Test
    @DisplayName("listEligibleSpecialistsInRange: returns empty without querying shifts when mode is NONE")
    void rangeModeNone_ReturnsEmpty() {
        LocalDate from = LocalDate.of(2026, 12, 11);
        LocalDate to = LocalDate.of(2026, 12, 20);
        when(calendarSettingsService.getSettings()).thenReturn(settings(SpecialistSelectionMode.NONE));

        List<PublicSpecialistAvailabilityResponse> result = service.listEligibleSpecialistsInRange("srv-1", from, to);

        assertThat(result).isEmpty();
        verify(shiftRepository, never()).findEligibleSpecialistDatesInRange(any(), any(), any());
    }

    @Test
    @DisplayName("listEligibleSpecialistsInRange: groups deduplicated sorted availableDates per specialist matching single-date calls")
    void rangeModeOptional_GroupsAndSortsAvailableDates() {
        LocalDate from = LocalDate.of(2026, 12, 11);
        LocalDate to = LocalDate.of(2026, 12, 16);
        when(calendarSettingsService.getSettings()).thenReturn(settings(SpecialistSelectionMode.OPTIONAL));
        when(shiftRepository.findEligibleSpecialistDatesInRange("srv-1", from, to))
                .thenReturn(List.of(
                        new PublicSpecialistDateRow("stf-spec-1", "STAFF-0007", "BS. Nguyễn Thị Lan", LocalDate.of(2026, 12, 13)),
                        new PublicSpecialistDateRow("stf-spec-1", "STAFF-0007", "BS. Nguyễn Thị Lan", LocalDate.of(2026, 12, 11)),
                        new PublicSpecialistDateRow("stf-spec-1", "STAFF-0007", "BS. Nguyễn Thị Lan", LocalDate.of(2026, 12, 13)),
                        new PublicSpecialistDateRow("stf-spec-2", "STAFF-0008", "BS. Trần Minh", LocalDate.of(2026, 12, 13))
                ));

        List<PublicSpecialistAvailabilityResponse> result = service.listEligibleSpecialistsInRange("srv-1", from, to);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).getId()).isEqualTo("stf-spec-1");
        assertThat(result.get(0).getStaffCode()).isEqualTo("STAFF-0007");
        assertThat(result.get(0).getFullName()).isEqualTo("BS. Nguyễn Thị Lan");
        assertThat(result.get(0).getAvailableDates())
                .containsExactly(LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 13));
        assertThat(result.get(1).getId()).isEqualTo("stf-spec-2");
        assertThat(result.get(1).getAvailableDates()).containsExactly(LocalDate.of(2026, 12, 13));
    }

    @Test
    @DisplayName("listEligibleSpecialistsInRange: caps oversized ranges to tenant window and 60-day global cap")
    void rangeCapsOversizedWindow() {
        LocalDate from = LocalDate.of(2026, 12, 11);
        CalendarSettingsResponse wideSettings = CalendarSettingsResponse.builder()
                .minLeadTimeHours(2)
                .maxAdvanceBookingDays(120)
                .cancellationDeadlineHours(12)
                .specialistSelectionMode(SpecialistSelectionMode.OPTIONAL)
                .build();
        when(calendarSettingsService.getSettings()).thenReturn(wideSettings);
        when(shiftRepository.findEligibleSpecialistDatesInRange("srv-1", from, from.plusDays(59)))
                .thenReturn(List.of());

        service.listEligibleSpecialistsInRange("srv-1", from, from.plusDays(300));

        verify(shiftRepository).findEligibleSpecialistDatesInRange("srv-1", from, from.plusDays(59));
    }

    @Test
    @DisplayName("listEligibleSpecialistsInRange: invalid arguments yield empty list without querying DB")
    void rangeInvalidArgs_ReturnsEmpty() {
        LocalDate from = LocalDate.of(2026, 12, 15);
        assertThat(service.listEligibleSpecialistsInRange(" ", from, from.plusDays(5))).isEmpty();
        assertThat(service.listEligibleSpecialistsInRange("srv-1", null, from)).isEmpty();
        assertThat(service.listEligibleSpecialistsInRange("srv-1", from, null)).isEmpty();
        assertThat(service.listEligibleSpecialistsInRange("srv-1", from, from.minusDays(1))).isEmpty();
        verify(shiftRepository, never()).findEligibleSpecialistDatesInRange(any(), any(), any());
    }
}
