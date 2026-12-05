package com.nextturn.service.staff;

import com.nextturn.dto.calendar.CalendarSettingsResponse;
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
}
