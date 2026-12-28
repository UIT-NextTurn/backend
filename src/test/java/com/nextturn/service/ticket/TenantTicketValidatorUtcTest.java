package com.nextturn.service.ticket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nextturn.dto.checkin.AppointmentCheckInRequest;
import com.nextturn.dto.ticket.IssueTicketRequest;
import com.nextturn.entity.TenantAppointment;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantSettings;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.AppointmentStatus;
import com.nextturn.enums.ServiceStatus;
import com.nextturn.exception.ticket.TicketErrorCode;
import com.nextturn.exception.ticket.TicketException;
import com.nextturn.repository.appointment.TenantAppointmentRepository;
import com.nextturn.repository.calendar.TenantSettingsRepository;
import com.nextturn.repository.service.TenantServiceRepository;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.service.ticket.impl.TenantTicketValidatorImpl;
import com.nextturn.util.TenantTimeUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TenantTicketValidatorUtcTest {

    @Mock
    private TenantServiceRepository serviceRepository;

    @Mock
    private TenantAppointmentRepository appointmentRepository;

    @Mock
    private TenantQueueTicketRepository ticketRepository;

    @Mock
    private TenantSettingsRepository settingsRepository;

    private TenantService sampleService() {
        return TenantService.builder()
                .id("svc-001")
                .serviceCode("SVC-001")
                .serviceName("Khám tổng quát")
                .standardDuration(15)
                .status(ServiceStatus.ACTIVE)
                .isDeleted(false)
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Ho_Chi_Minh", "America/New_York"})
    @DisplayName("Check-in at 16:48+07:00 for 17:00+07:00 slot succeeds regardless of JVM timezone using TenantSettings timeZone")
    void checkInAt1648Plus07For1700Plus07_SucceedsAcrossJvmTimezones(String jvmTimeZone) {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(jvmTimeZone));

            // 16:48+07:00 == 09:48:00Z; 17:00+07:00 == 10:00:00Z
            Instant nowUtc = Instant.parse("2026-12-28T09:48:00Z");
            Clock utcClock = Clock.fixed(nowUtc, ZoneOffset.UTC);

            when(settingsRepository.findFirstByOrderByIdAsc()).thenReturn(Optional.of(
                    TenantSettings.builder().id("s-1").timeZone("Asia/Ho_Chi_Minh").build()
            ));

            TenantService service = sampleService();
            TenantTimeSlot legacyNaiveSlot = TenantTimeSlot.builder()
                    .id("slot-1700")
                    .service(service)
                    .workDate(LocalDate.of(2026, 12, 28))
                    .slotStart(LocalTime.of(17, 0))
                    .slotEnd(LocalTime.of(17, 15))
                    .build();

            TenantAppointment appointment = TenantAppointment.builder()
                    .id("apt-1700")
                    .appointmentCode("APT-20261228-0001")
                    .qrToken("QR-1700")
                    .service(service)
                    .slot(legacyNaiveSlot)
                    .status(AppointmentStatus.CONFIRMED)
                    .build();

            when(appointmentRepository.findByQrToken("QR-1700")).thenReturn(Optional.of(appointment));

            TenantTicketValidatorImpl validator = new TenantTicketValidatorImpl(
                    serviceRepository,
                    appointmentRepository,
                    ticketRepository,
                    null,
                    null,
                    null,
                    settingsRepository,
                    utcClock
            );

            IssueTicketRequest request = IssueTicketRequest.builder()
                    .qrToken("QR-1700")
                    .clientTimestamp(OffsetDateTime.parse("2026-12-28T16:48:00+07:00"))
                    .build();

            TenantAppointment validated = validator.validateAppointmentForCheckIn(request, LocalDate.of(2026, 12, 28));
            assertThat(validated.getId()).isEqualTo("apt-1700");
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Ho_Chi_Minh", "America/New_York"})
    @DisplayName("Check-in using stored UTC slotStartAt instant succeeds across JVM timezones even without TenantSettings")
    void checkInWithPersistedUtcSlotStartAt_SucceedsAcrossJvmTimezones(String jvmTimeZone) {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(jvmTimeZone));

            // 16:48+07:00 == 09:48:00Z; 17:00+07:00 == 10:00:00Z
            Instant nowUtc = Instant.parse("2026-12-28T09:48:00Z");
            Clock utcClock = Clock.fixed(nowUtc, ZoneOffset.UTC);

            TenantService service = sampleService();
            TenantTimeSlot utcSlot = TenantTimeSlot.builder()
                    .id("slot-utc-1700")
                    .service(service)
                    .workDate(LocalDate.of(2026, 12, 28))
                    .slotStart(LocalTime.of(17, 0))
                    .slotEnd(LocalTime.of(17, 15))
                    .slotStartAt(Instant.parse("2026-12-28T10:00:00Z"))
                    .slotEndAt(Instant.parse("2026-12-28T10:15:00Z"))
                    .build();

            TenantAppointment appointment = TenantAppointment.builder()
                    .id("apt-utc-1700")
                    .qrToken("QR-UTC-1700")
                    .service(service)
                    .slot(utcSlot)
                    .status(AppointmentStatus.CONFIRMED)
                    .build();

            when(appointmentRepository.findByQrToken("QR-UTC-1700")).thenReturn(Optional.of(appointment));

            TenantTicketValidatorImpl validator = new TenantTicketValidatorImpl(
                    serviceRepository,
                    appointmentRepository,
                    ticketRepository,
                    null,
                    null,
                    null,
                    null,
                    utcClock
            );

            TenantAppointment validated = validator.validateAppointmentForCheckIn(
                    IssueTicketRequest.builder().qrToken("QR-UTC-1700").build(),
                    LocalDate.of(2026, 12, 28)
            );
            assertThat(validated.getId()).isEqualTo("apt-utc-1700");
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @DisplayName("TICKET_012 includes structured UTC ISO-8601 timestamps in exception data")
    void checkInTooEarly_IncludesStructuredUtcTimestamps() {
        // 16:30+07:00 == 09:30:00Z; 17:00+07:00 == 10:00:00Z -> earliest 09:45:00Z, latest 10:10:00Z
        Instant nowUtc = Instant.parse("2026-12-28T09:30:00Z");
        Clock utcClock = Clock.fixed(nowUtc, ZoneOffset.UTC);

        when(settingsRepository.findFirstByOrderByIdAsc()).thenReturn(Optional.of(
                TenantSettings.builder().id("s-1").timeZone("Asia/Ho_Chi_Minh").build()
        ));

        TenantService service = sampleService();
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1700")
                .service(service)
                .workDate(LocalDate.of(2026, 12, 28))
                .slotStart(LocalTime.of(17, 0))
                .slotEnd(LocalTime.of(17, 15))
                .build();

        TenantAppointment appointment = TenantAppointment.builder()
                .id("apt-early")
                .qrToken("QR-EARLY")
                .service(service)
                .slot(slot)
                .status(AppointmentStatus.CONFIRMED)
                .build();

        when(appointmentRepository.findByQrToken("QR-EARLY")).thenReturn(Optional.of(appointment));

        TenantTicketValidatorImpl validator = new TenantTicketValidatorImpl(
                serviceRepository, appointmentRepository, ticketRepository,
                null, null, null, settingsRepository, utcClock
        );

        assertThatThrownBy(() -> validator.validateAppointmentForCheckIn(
                IssueTicketRequest.builder().qrToken("QR-EARLY").build(),
                LocalDate.of(2026, 12, 28)
        ))
                .isInstanceOf(TicketException.class)
                .satisfies(ex -> {
                    TicketException ticketEx = (TicketException) ex;
                    assertThat(ticketEx.getCode()).isEqualTo(TicketErrorCode.CHECKIN_TOO_EARLY.code());
                    assertThat(ticketEx.getData()).isInstanceOf(Map.class);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = (Map<String, Object>) ticketEx.getData();
                    assertThat(data)
                            .containsEntry("currentDateTime", "2026-12-28T09:30:00Z")
                            .containsEntry("earliestCheckInAt", "2026-12-28T09:45:00Z")
                            .containsEntry("latestCheckInAt", "2026-12-28T10:10:00Z")
                            .containsEntry("slotStartAt", "2026-12-28T10:00:00Z")
                            .containsEntry("serviceId", "svc-001");
                });
    }

    @Test
    @DisplayName("TICKET_013 marks NO_SHOW and includes structured UTC ISO-8601 timestamps in exception data")
    void checkInTooLate_IncludesStructuredUtcTimestamps() {
        // 17:15+07:00 == 10:15:00Z; 17:00+07:00 == 10:00:00Z -> earliest 09:45:00Z, latest 10:10:00Z
        Instant nowUtc = Instant.parse("2026-12-28T10:15:00Z");
        Clock utcClock = Clock.fixed(nowUtc, ZoneOffset.UTC);

        when(settingsRepository.findFirstByOrderByIdAsc()).thenReturn(Optional.of(
                TenantSettings.builder().id("s-1").timeZone("Asia/Ho_Chi_Minh").build()
        ));

        TenantService service = sampleService();
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1700")
                .service(service)
                .workDate(LocalDate.of(2026, 12, 28))
                .slotStart(LocalTime.of(17, 0))
                .slotEnd(LocalTime.of(17, 15))
                .build();

        TenantAppointment appointment = TenantAppointment.builder()
                .id("apt-late")
                .qrToken("QR-LATE")
                .service(service)
                .slot(slot)
                .status(AppointmentStatus.CONFIRMED)
                .build();

        when(appointmentRepository.findByQrToken("QR-LATE")).thenReturn(Optional.of(appointment));

        TenantTicketValidatorImpl validator = new TenantTicketValidatorImpl(
                serviceRepository, appointmentRepository, ticketRepository,
                null, null, null, settingsRepository, utcClock
        );

        assertThatThrownBy(() -> validator.validateAppointmentForCheckIn(
                IssueTicketRequest.builder().qrToken("QR-LATE").build(),
                LocalDate.of(2026, 12, 28)
        ))
                .isInstanceOf(TicketException.class)
                .satisfies(ex -> {
                    TicketException ticketEx = (TicketException) ex;
                    assertThat(ticketEx.getCode()).isEqualTo(TicketErrorCode.CHECKIN_TOO_LATE.code());
                    assertThat(ticketEx.getData()).isInstanceOf(Map.class);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = (Map<String, Object>) ticketEx.getData();
                    assertThat(data)
                            .containsEntry("currentDateTime", "2026-12-28T10:15:00Z")
                            .containsEntry("earliestCheckInAt", "2026-12-28T09:45:00Z")
                            .containsEntry("latestCheckInAt", "2026-12-28T10:10:00Z")
                            .containsEntry("slotStartAt", "2026-12-28T10:00:00Z")
                            .containsEntry("serviceId", "svc-001");
                });

        assertThat(appointment.getStatus()).isEqualTo(AppointmentStatus.NO_SHOW);
        verify(appointmentRepository).save(appointment);
    }

    @Test
    @DisplayName("Offset-aware clientTimestamp normalizes +07:00, -02:00, and Z to UTC+0 and rejects offset-naive input")
    void clientTimestamp_ParsesOffsetAwareAndRejectsNaive() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());

        AppointmentCheckInRequest plus7 = mapper.readValue(
                "{\"appointmentId\":\"APT-1\",\"clientTimestamp\":\"2026-12-28T16:48:00+07:00\"}",
                AppointmentCheckInRequest.class
        );
        AppointmentCheckInRequest minus2 = mapper.readValue(
                "{\"appointmentId\":\"APT-1\",\"clientTimestamp\":\"2026-12-28T07:48:00-02:00\"}",
                AppointmentCheckInRequest.class
        );
        AppointmentCheckInRequest zulu = mapper.readValue(
                "{\"appointmentId\":\"APT-1\",\"clientTimestamp\":\"2026-12-28T09:48:00Z\"}",
                AppointmentCheckInRequest.class
        );

        Instant expectedUtc = Instant.parse("2026-12-28T09:48:00Z");
        assertThat(TenantTimeUtils.normalizeClientTimestamp(plus7.getClientTimestamp())).isEqualTo(expectedUtc);
        assertThat(TenantTimeUtils.normalizeClientTimestamp(minus2.getClientTimestamp())).isEqualTo(expectedUtc);
        assertThat(TenantTimeUtils.normalizeClientTimestamp(zulu.getClientTimestamp())).isEqualTo(expectedUtc);

        assertThatThrownBy(() -> mapper.readValue(
                "{\"appointmentId\":\"APT-1\",\"clientTimestamp\":\"2026-12-28T16:48:00\"}",
                AppointmentCheckInRequest.class
        )).isInstanceOf(Exception.class);
    }
}
