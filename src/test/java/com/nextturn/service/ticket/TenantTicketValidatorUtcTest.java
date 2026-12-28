package com.nextturn.service.ticket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nextturn.dto.checkin.AppointmentCheckInRequest;
import com.nextturn.dto.ticket.IssueTicketRequest;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.entity.TenantAppointment;
import com.nextturn.entity.TenantQueueTicket;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantSettings;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.AppointmentStatus;
import com.nextturn.enums.ServiceStatus;
import com.nextturn.exception.ticket.TicketErrorCode;
import com.nextturn.exception.ticket.TicketException;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.repository.appointment.TenantAppointmentRepository;
import com.nextturn.repository.calendar.TenantSettingsRepository;
import com.nextturn.repository.service.TenantServiceRepository;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.repository.ticket.TenantTicketAuditLogRepository;
import com.nextturn.service.ticket.impl.TenantTicketServiceImpl;
import com.nextturn.service.ticket.impl.TenantTicketValidatorImpl;
import com.nextturn.util.TenantTimeUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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

    @Test
    @DisplayName("Check-in now is strictly server-authoritative: spoofed clientTimestamp cannot bypass TICKET_012 or TICKET_013")
    void spoofedClientTimestamp_CannotBypassCheckInWindow() {
        when(settingsRepository.findFirstByOrderByIdAsc()).thenReturn(Optional.of(
                TenantSettings.builder().id("s-1").timeZone("Asia/Ho_Chi_Minh").build()
        ));

        TenantService service = sampleService();
        // Slot is 17:00+07:00 == 10:00:00Z -> valid window [09:45:00Z, 10:10:00Z]
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-spoof")
                .service(service)
                .workDate(LocalDate.of(2026, 12, 28))
                .slotStart(LocalTime.of(17, 0))
                .slotEnd(LocalTime.of(17, 15))
                .slotStartAt(Instant.parse("2026-12-28T10:00:00Z"))
                .slotEndAt(Instant.parse("2026-12-28T10:15:00Z"))
                .build();

        TenantAppointment earlyAppt = TenantAppointment.builder()
                .id("apt-spoof-early")
                .qrToken("QR-SPOOF-EARLY")
                .service(service)
                .slot(slot)
                .status(AppointmentStatus.CONFIRMED)
                .build();
        when(appointmentRepository.findByQrToken("QR-SPOOF-EARLY")).thenReturn(Optional.of(earlyAppt));

        // Server clock is 09:30:00Z (16:30+07:00, too early), client spoofs 16:55+07:00 (inside window)
        TenantTicketValidatorImpl earlyValidator = new TenantTicketValidatorImpl(
                serviceRepository, appointmentRepository, ticketRepository,
                null, null, null, settingsRepository,
                Clock.fixed(Instant.parse("2026-12-28T09:30:00Z"), ZoneOffset.UTC)
        );
        IssueTicketRequest spoofedEarlyReq = IssueTicketRequest.builder()
                .qrToken("QR-SPOOF-EARLY")
                .clientTimestamp(OffsetDateTime.parse("2026-12-28T16:55:00+07:00"))
                .build();

        assertThatThrownBy(() -> earlyValidator.validateAppointmentForCheckIn(spoofedEarlyReq, LocalDate.of(2026, 12, 28)))
                .isInstanceOf(TicketException.class)
                .extracting(ex -> ((TicketException) ex).getCode())
                .isEqualTo(TicketErrorCode.CHECKIN_TOO_EARLY.code());

        TenantAppointment lateAppt = TenantAppointment.builder()
                .id("apt-spoof-late")
                .qrToken("QR-SPOOF-LATE")
                .service(service)
                .slot(slot)
                .status(AppointmentStatus.CONFIRMED)
                .build();
        when(appointmentRepository.findByQrToken("QR-SPOOF-LATE")).thenReturn(Optional.of(lateAppt));

        // Server clock is 10:15:00Z (17:15+07:00, too late), client spoofs 16:55+07:00 (inside window)
        TenantTicketValidatorImpl lateValidator = new TenantTicketValidatorImpl(
                serviceRepository, appointmentRepository, ticketRepository,
                null, null, null, settingsRepository,
                Clock.fixed(Instant.parse("2026-12-28T10:15:00Z"), ZoneOffset.UTC)
        );
        IssueTicketRequest spoofedLateReq = IssueTicketRequest.builder()
                .qrToken("QR-SPOOF-LATE")
                .clientTimestamp(OffsetDateTime.parse("2026-12-28T16:55:00+07:00"))
                .build();

        assertThatThrownBy(() -> lateValidator.validateAppointmentForCheckIn(spoofedLateReq, LocalDate.of(2026, 12, 28)))
                .isInstanceOf(TicketException.class)
                .extracting(ex -> ((TicketException) ex).getCode())
                .isEqualTo(TicketErrorCode.CHECKIN_TOO_LATE.code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Ho_Chi_Minh", "America/New_York"})
    @DisplayName("Cross-midnight check-in at 00:30+07:00 (Day D) when UTC is 17:30Z (Day D-1) succeeds across JVM timezones")
    void crossMidnightCheckInAt0030Plus07_WhenUtcIsPreviousDay_SucceedsAcrossJvmTimezones(String jvmTimeZone) {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(jvmTimeZone));

            // 2026-12-28T00:30:00+07:00 == 2026-12-27T17:30:00Z (UTC is still 2026-12-27!)
            Instant nowUtc = Instant.parse("2026-12-27T17:30:00Z");
            Clock utcClock = Clock.fixed(nowUtc, ZoneOffset.UTC);

            when(settingsRepository.findFirstByOrderByIdAsc()).thenReturn(Optional.of(
                    TenantSettings.builder().id("s-1").timeZone("Asia/Ho_Chi_Minh").build()
            ));

            TenantService service = sampleService();
            TenantTimeSlot midnightSlot = TenantTimeSlot.builder()
                    .id("slot-0030")
                    .service(service)
                    .workDate(LocalDate.of(2026, 12, 28))
                    .slotStart(LocalTime.of(0, 30))
                    .slotEnd(LocalTime.of(0, 45))
                    .build();

            TenantAppointment appointment = TenantAppointment.builder()
                    .id("apt-0030")
                    .appointmentCode("APT-20261228-0030")
                    .qrToken("QR-0030")
                    .service(service)
                    .slot(midnightSlot)
                    .status(AppointmentStatus.CONFIRMED)
                    .build();

            when(appointmentRepository.findByQrToken("QR-0030")).thenReturn(Optional.of(appointment));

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

            // Pass today = null so validator derives effectiveToday from clock.withZone(tenantZone)
            TenantAppointment validated = validator.validateAppointmentForCheckIn(
                    IssueTicketRequest.builder().qrToken("QR-0030").build(),
                    null
            );
            assertThat(validated.getId()).isEqualTo("apt-0030");
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @DisplayName("TenantTicketServiceImpl derives tenant business day (Day D) at 00:30+07:00 when UTC is Day D-1")
    void crossMidnightIssueTicketAt0030Plus07_UsesTenantBusinessDayNotUtcDate() {
        // 2026-12-28T00:30:00+07:00 == 2026-12-27T17:30:00Z (UTC date is 2026-12-27, tenant date is 2026-12-28)
        Clock utcClock = Clock.fixed(Instant.parse("2026-12-27T17:30:00Z"), ZoneOffset.UTC);
        LocalDate expectedTenantDate = LocalDate.of(2026, 12, 28);

        TenantTicketAuditLogRepository auditLogRepository = mock(TenantTicketAuditLogRepository.class);
        TenantTicketSequenceGenerator sequenceGenerator = mock(TenantTicketSequenceGenerator.class);
        TenantTicketValidator mockValidator = mock(TenantTicketValidator.class);
        TenantTicketQueryService queryService = mock(TenantTicketQueryService.class);

        when(settingsRepository.findFirstByOrderByIdAsc()).thenReturn(Optional.of(
                TenantSettings.builder().id("s-1").timeZone("Asia/Ho_Chi_Minh").build()
        ));

        TenantService service = sampleService();
        TenantTimeSlot midnightSlot = TenantTimeSlot.builder()
                .id("slot-0030")
                .service(service)
                .workDate(expectedTenantDate)
                .slotStart(LocalTime.of(0, 30))
                .slotEnd(LocalTime.of(0, 45))
                .slotStartAt(Instant.parse("2026-12-27T17:30:00Z"))
                .slotEndAt(Instant.parse("2026-12-27T17:45:00Z"))
                .build();
        TenantAppointment appointment = TenantAppointment.builder()
                .id("apt-0030")
                .appointmentCode("APT-20261228-0030")
                .qrToken("QR-0030")
                .service(service)
                .slot(midnightSlot)
                .customerName("Nguyen Van A")
                .customerPhone("0901234567")
                .status(AppointmentStatus.CONFIRMED)
                .build();

        IssueTicketRequest request = IssueTicketRequest.builder().qrToken("QR-0030").build();
        when(mockValidator.validateAppointmentForCheckIn(request, expectedTenantDate)).thenReturn(appointment);
        when(mockValidator.validateActiveService("svc-001")).thenReturn(service);
        when(sequenceGenerator.acquireTicketLock("clinic-a", "svc-001", expectedTenantDate)).thenReturn("lock-1");
        when(sequenceGenerator.nextTicketNumber("clinic-a", service, expectedTenantDate))
                .thenReturn(new TenantTicketSequenceGenerator.GeneratedTicketNumber(1, "A-001"));
        when(ticketRepository.findByAppointmentIdWithDetails("apt-0030")).thenReturn(Optional.empty());
        when(ticketRepository.save(any(TenantQueueTicket.class))).thenAnswer(inv -> inv.getArgument(0));
        when(ticketRepository.findByIdWithDetails(any())).thenReturn(Optional.empty());
        when(queryService.enrichWithQueueMetrics(any(TenantQueueTicket.class)))
                .thenReturn(TicketResponse.builder().ticketCode("A-001").sequenceNumber(1).build());

        TenantTicketServiceImpl ticketService = new TenantTicketServiceImpl(
                ticketRepository,
                auditLogRepository,
                appointmentRepository,
                sequenceGenerator,
                mockValidator,
                queryService,
                null,
                null,
                null,
                null
        );
        ticketService.setClock(utcClock);
        ticketService.setSettingsRepository(settingsRepository);

        TenantContextHolder.setTenantCode("clinic-a");
        try {
            TicketResponse response = ticketService.issueTicket(request);
            assertThat(response.getTicketCode()).isEqualTo("A-001");

            verify(mockValidator).validateAppointmentForCheckIn(request, expectedTenantDate);
            verify(mockValidator).validateTenantDailyTicketQuota("clinic-a", expectedTenantDate);

            ArgumentCaptor<TenantQueueTicket> savedTicketCaptor = ArgumentCaptor.forClass(TenantQueueTicket.class);
            verify(ticketRepository).save(savedTicketCaptor.capture());
            assertThat(savedTicketCaptor.getValue().getWorkDate()).isEqualTo(expectedTenantDate);
        } finally {
            TenantContextHolder.clear();
        }
    }

    @Test
    @DisplayName("TenantTimeUtils.toUtcInstant handles DST spring-forward gap and fall-back overlap deterministically")
    void toUtcInstant_HandlesDstSpringForwardGapAndFallBackOverlapDeterministically() {
        ZoneId newYork = ZoneId.of("America/New_York");

        // Spring-forward gap: 2026-03-08 02:00 -> 03:00 EDT (-04:00). 02:30 shifts forward to 03:30-04:00 == 07:30:00Z.
        Instant gapInstant = TenantTimeUtils.toUtcInstant(
                LocalDate.of(2026, 3, 8),
                LocalTime.of(2, 30),
                newYork
        );
        assertThat(gapInstant).isEqualTo(Instant.parse("2026-03-08T07:30:00Z"));

        // Fall-back overlap: 2026-11-01 01:30 occurs twice (-04:00 and -05:00). Resolves to earlier offset (-04:00) == 05:30:00Z.
        Instant overlapInstant = TenantTimeUtils.toUtcInstant(
                LocalDate.of(2026, 11, 1),
                LocalTime.of(1, 30),
                newYork
        );
        assertThat(overlapInstant).isEqualTo(Instant.parse("2026-11-01T05:30:00Z"));
    }
}
