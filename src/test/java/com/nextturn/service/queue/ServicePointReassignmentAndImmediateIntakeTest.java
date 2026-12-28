package com.nextturn.service.queue;

import com.nextturn.dto.appointment.AppointmentResponse;
import com.nextturn.dto.appointment.ReassignAppointmentProviderRequest;
import com.nextturn.dto.queue.ImmediateIntakeRequest;
import com.nextturn.dto.queue.ReassignTicketProviderRequest;
import com.nextturn.dto.queue.ServeTicketRequest;
import com.nextturn.dto.ticket.IssueTicketRequest;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.entity.TenantAppointment;
import com.nextturn.entity.TenantProviderReassignmentAudit;
import com.nextturn.entity.TenantQueueTicket;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantStaff;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.AppointmentStatus;
import com.nextturn.enums.ProviderAssignmentMode;
import com.nextturn.enums.ServiceStatus;
import com.nextturn.enums.StaffRole;
import com.nextturn.enums.StaffStatus;
import com.nextturn.enums.TicketCustomerType;
import com.nextturn.enums.TicketStatus;
import com.nextturn.enums.UserRole;
import com.nextturn.exception.queue.QueueErrorCode;
import com.nextturn.exception.queue.QueueException;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import com.nextturn.repository.appointment.TenantAppointmentRepository;
import com.nextturn.repository.calendar.TenantShiftRepository;
import com.nextturn.repository.calendar.TenantTimeSlotRepository;
import com.nextturn.repository.service.TenantServiceRepository;
import com.nextturn.repository.staff.TenantStaffRepository;
import com.nextturn.repository.ticket.TenantProviderReassignmentAuditRepository;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.repository.ticket.TenantTicketAuditLogRepository;
import com.nextturn.service.appointment.impl.TenantAppointmentServiceImpl;
import com.nextturn.service.queue.impl.TenantQueueCallingServiceImpl;
import com.nextturn.service.queue.impl.TenantSpecialistDispatchServiceImpl;
import com.nextturn.service.queue.impl.TenantTicketStateMachineImpl;
import com.nextturn.service.ticket.TenantTicketQueryService;
import com.nextturn.service.ticket.TenantTicketSequenceGenerator;
import com.nextturn.service.ticket.TenantTicketSseBroadcaster;
import com.nextturn.service.ticket.TenantTicketValidator;
import com.nextturn.service.ticket.impl.TenantTicketServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for Issue #100:
 * - Consensual Service Point reassignment before check-in (Appointment), during check-in, and after check-in (Ticket)
 * - Immediate intake for WAITING/CALLING tickets and atomic check-in + immediate intake for CONFIRMED appointments
 * - Upcoming appointment reservation window hardening in TenantSpecialistDispatchServiceImpl
 */
@ExtendWith(MockitoExtension.class)
class ServicePointReassignmentAndImmediateIntakeTest {

    private static final String TENANT_CODE = "clinic-alpha";
    private static final LocalDate WORK_DATE = LocalDate.of(2026, 12, 28);
    private static final LocalTime CURRENT_TIME = LocalTime.of(10, 0);
    private static final Instant FIXED_INSTANT = LocalDateTime.of(WORK_DATE, CURRENT_TIME)
            .atZone(ZoneId.systemDefault()).toInstant();
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneId.systemDefault());

    @Mock
    private TenantQueueTicketRepository ticketRepository;
    @Mock
    private TenantServiceRepository serviceRepository;
    @Mock
    private TenantStaffRepository staffRepository;
    @Mock
    private TenantAppointmentRepository appointmentRepository;
    @Mock
    private TenantTimeSlotRepository timeSlotRepository;
    @Mock
    private TenantTicketAuditLogRepository auditLogRepository;
    @Mock
    private TenantProviderReassignmentAuditRepository reassignmentAuditRepository;
    @Mock
    private TenantShiftRepository shiftRepository;
    @Mock
    private TenantTicketQueryService ticketQueryService;
    @Mock
    private TenantTicketSseBroadcaster ticketSseBroadcaster;
    @Mock
    private TenantLobbySseBroadcaster lobbySseBroadcaster;
    @Mock
    private TenantTicketValidator ticketValidator;
    @Mock
    private TenantTicketSequenceGenerator sequenceGenerator;

    private TenantTicketStateMachineImpl stateMachine;
    private TenantSpecialistDispatchServiceImpl dispatchService;
    private TenantQueueCallingServiceImpl queueCallingService;
    private TenantAppointmentServiceImpl appointmentService;
    private TenantTicketServiceImpl ticketService;

    private TenantService service;
    private TenantStaff counterStaff;
    private TenantStaff specialistA;
    private TenantStaff specialistB;
    private TenantStaff specialistBusy;
    private AuthenticatedUser caller;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantCode(TENANT_CODE);

        stateMachine = new TenantTicketStateMachineImpl(auditLogRepository);
        dispatchService = new TenantSpecialistDispatchServiceImpl(shiftRepository, ticketRepository, appointmentRepository);

        queueCallingService = new TenantQueueCallingServiceImpl(
                ticketRepository,
                serviceRepository,
                staffRepository,
                appointmentRepository,
                stateMachine,
                dispatchService,
                ticketQueryService,
                ticketSseBroadcaster,
                lobbySseBroadcaster,
                null,
                FIXED_CLOCK
        );
        queueCallingService.setReassignmentAuditRepository(reassignmentAuditRepository);
        queueCallingService.setTicketValidator(ticketValidator);
        queueCallingService.setTicketSequenceGenerator(sequenceGenerator);

        appointmentService = new TenantAppointmentServiceImpl(
                appointmentRepository,
                timeSlotRepository,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
        appointmentService.setSpecialistDispatchService(dispatchService);
        appointmentService.setReassignmentAuditRepository(reassignmentAuditRepository);

        ticketService = new TenantTicketServiceImpl(
                ticketRepository,
                auditLogRepository,
                appointmentRepository,
                sequenceGenerator,
                ticketValidator,
                ticketQueryService,
                ticketSseBroadcaster,
                null,
                null
        );
        ticketService.setSpecialistDispatchService(dispatchService);
        ticketService.setReassignmentAuditRepository(reassignmentAuditRepository);

        service = TenantService.builder()
                .id("srv-1")
                .serviceCode("SVC-01")
                .serviceName("Khám Nội")
                .standardDuration(20)
                .status(ServiceStatus.ACTIVE)
                .isDeleted(false)
                .build();

        counterStaff = TenantStaff.builder()
                .id("stf-counter")
                .staffCode("CTR-01")
                .fullName("Lê Thu Ngân")
                .email("counter@clinic.vn")
                .role(StaffRole.COUNTER)
                .status(StaffStatus.ACTIVE)
                .isDeleted(false)
                .build();

        specialistA = TenantStaff.builder()
                .id("spec-a")
                .staffCode("SP-01")
                .fullName("BS. An")
                .role(StaffRole.SPECIALIST)
                .status(StaffStatus.ACTIVE)
                .isDeleted(false)
                .build();

        specialistB = TenantStaff.builder()
                .id("spec-b")
                .staffCode("SP-02")
                .fullName("BS. Bình")
                .role(StaffRole.SPECIALIST)
                .status(StaffStatus.ACTIVE)
                .isDeleted(false)
                .build();

        specialistBusy = TenantStaff.builder()
                .id("spec-busy")
                .staffCode("SP-03")
                .fullName("BS. Cường")
                .role(StaffRole.SPECIALIST)
                .status(StaffStatus.ACTIVE)
                .isDeleted(false)
                .build();

        caller = new AuthenticatedUser(
                "kc-counter",
                "counter@clinic.vn",
                TENANT_CODE,
                Set.of(UserRole.COUNTER_STAFF)
        );

        lenient().when(staffRepository.findByKeycloakUserIdAndIsDeletedFalse("kc-counter"))
                .thenReturn(Optional.of(counterStaff));
        lenient().when(ticketRepository.save(any(TenantQueueTicket.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(appointmentRepository.save(any(TenantAppointment.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(ticketQueryService.enrichWithQueueMetrics(any(TenantQueueTicket.class)))
                .thenAnswer(inv -> TicketResponse.fromEntity(inv.getArgument(0), null, 0L, 0L, 0L));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    @DisplayName("Pre-check-in appointment reassignment: specific eligible specialist persists provider and audit")
    void reassignAppointmentProvider_SpecificEligibleSpecialist_SucceedsAndAudits() {
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1")
                .service(service)
                .workDate(LocalDate.now())
                .slotStart(LocalTime.of(10, 0))
                .slotEnd(LocalTime.of(10, 20))
                .build();
        TenantAppointment apt = TenantAppointment.builder()
                .id("apt-1")
                .appointmentCode("APT-20261228-0001")
                .service(service)
                .slot(slot)
                .requestedProvider(specialistBusy)
                .customerName("Nguyễn Văn A")
                .customerPhone("0901234567")
                .status(AppointmentStatus.CONFIRMED)
                .build();

        when(appointmentRepository.findByIdWithDetails("apt-1")).thenReturn(Optional.of(apt));
        when(shiftRepository.findActiveSpecialistsInShiftForService(eq("srv-1"), any(LocalDate.class), any(LocalTime.class)))
                .thenReturn(List.of(specialistBusy, specialistB));
        when(ticketRepository.countServingTicketsGroupedByProvider(any(LocalDate.class)))
                .thenReturn(List.<Object[]>of(new Object[]{"spec-busy", 1L}));
        when(appointmentRepository.findReservedProviderIdsForWindow(any(), any(), any(), eq("apt-1")))
                .thenReturn(List.of());

        AppointmentResponse resp = appointmentService.reassignAppointmentProvider(
                "apt-1",
                ReassignAppointmentProviderRequest.builder()
                        .providerId("spec-b")
                        .reason("Busy with Walk-in Customer")
                        .build(),
                "counter@clinic.vn"
        );

        assertThat(resp.getRequestedProviderId()).isEqualTo("spec-b");
        ArgumentCaptor<TenantProviderReassignmentAudit> captor = ArgumentCaptor.forClass(TenantProviderReassignmentAudit.class);
        verify(reassignmentAuditRepository).save(captor.capture());
        assertThat(captor.getValue().getAssignmentMode()).isEqualTo(ProviderAssignmentMode.SPECIFIC);
        assertThat(captor.getValue().getPreviousProviderId()).isEqualTo("spec-busy");
        assertThat(captor.getValue().getNewProviderId()).isEqualTo("spec-b");
        assertThat(captor.getValue().getActorId()).isEqualTo("counter@clinic.vn");
        assertThat(captor.getValue().getReason()).isEqualTo("Busy with Walk-in Customer");
    }

    @Test
    @DisplayName("Pre-check-in appointment reassignment to busy/off-shift specialist fails with 409 and leaves appointment unchanged")
    void reassignAppointmentProvider_BusyOrOffShift_FailsWithConflict() {
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1")
                .service(service)
                .workDate(LocalDate.now())
                .slotStart(LocalTime.of(10, 0))
                .slotEnd(LocalTime.of(10, 20))
                .build();
        TenantAppointment apt = TenantAppointment.builder()
                .id("apt-1")
                .appointmentCode("APT-20261228-0001")
                .service(service)
                .slot(slot)
                .requestedProvider(specialistA)
                .customerName("Nguyễn Văn A")
                .customerPhone("0901234567")
                .status(AppointmentStatus.CONFIRMED)
                .build();

        when(appointmentRepository.findByIdWithDetails("apt-1")).thenReturn(Optional.of(apt));
        when(shiftRepository.findActiveSpecialistsInShiftForService(eq("srv-1"), any(LocalDate.class), any(LocalTime.class)))
                .thenReturn(List.of(specialistBusy));
        when(ticketRepository.countServingTicketsGroupedByProvider(any(LocalDate.class)))
                .thenReturn(List.<Object[]>of(new Object[]{"spec-busy", 1L}));
        when(appointmentRepository.findReservedProviderIdsForWindow(any(), any(), any(), eq("apt-1")))
                .thenReturn(List.of());

        assertThatThrownBy(() -> appointmentService.reassignAppointmentProvider(
                "apt-1",
                ReassignAppointmentProviderRequest.builder().providerId("spec-busy").build(),
                "counter@clinic.vn"
        ))
                .isInstanceOf(QueueException.class)
                .extracting("code")
                .isEqualTo(QueueErrorCode.SPECIALIST_NOT_AVAILABLE.code());

        assertThat(apt.getRequestedProvider()).isEqualTo(specialistA);
        verify(appointmentRepository, never()).save(any());
        verify(reassignmentAuditRepository, never()).save(any());
    }

    @Test
    @DisplayName("Post-check-in ticket reassignment: switches WAITING ticket to auto-route, audits, and broadcasts SSE")
    void reassignTicketProvider_AutoRoute_ClearsProviderAuditsAndBroadcasts() {
        TenantQueueTicket ticket = TenantQueueTicket.builder()
                .id("tkt-1")
                .ticketCode("A-001")
                .sequenceNumber(1)
                .workDate(WORK_DATE)
                .service(service)
                .provider(specialistBusy)
                .customerType(TicketCustomerType.APPOINTMENT)
                .status(TicketStatus.WAITING)
                .version(2)
                .issuedAt(LocalDateTime.of(WORK_DATE, LocalTime.of(9, 55)))
                .build();

        when(ticketRepository.findByIdWithDetails("tkt-1")).thenReturn(Optional.of(ticket));

        TicketResponse resp = queueCallingService.reassignTicketProvider(
                "tkt-1",
                ReassignTicketProviderRequest.builder()
                        .autoRoute(true)
                        .reason("Emergency absence")
                        .expectedVersion(2)
                        .build(),
                caller
        );

        assertThat(resp.getProviderId()).isNull();
        assertThat(ticket.getProvider()).isNull();
        verify(reassignmentAuditRepository).save(any(TenantProviderReassignmentAudit.class));
        verify(ticketSseBroadcaster).broadcastQueueUpdate(TENANT_CODE, "srv-1", WORK_DATE, "TICKET_PROVIDER_REASSIGNED");
        verify(lobbySseBroadcaster).broadcastLobbyEvent(eq(TENANT_CODE), eq("TICKET_PROVIDER_REASSIGNED"), any());
    }

    @Test
    @DisplayName("Immediate intake on WAITING ticket admits directly to SERVING on chosen free specialist")
    void immediateIntakeTicket_WaitingToServing_SucceedsAndAudits() {
        TenantQueueTicket ticket = TenantQueueTicket.builder()
                .id("tkt-2")
                .ticketCode("A-002")
                .sequenceNumber(2)
                .workDate(WORK_DATE)
                .service(service)
                .provider(specialistBusy)
                .customerType(TicketCustomerType.APPOINTMENT)
                .status(TicketStatus.WAITING)
                .version(1)
                .issuedAt(LocalDateTime.of(WORK_DATE, LocalTime.of(9, 55)))
                .build();

        when(ticketRepository.findByIdWithDetails("tkt-2")).thenReturn(Optional.of(ticket));
        when(shiftRepository.findActiveSpecialistsInShiftForService("srv-1", WORK_DATE, CURRENT_TIME))
                .thenReturn(List.of(specialistBusy, specialistB));
        when(ticketRepository.countServingTicketsGroupedByProvider(WORK_DATE))
                .thenReturn(List.<Object[]>of(new Object[]{"spec-busy", 1L}));
        when(appointmentRepository.findReservedProviderIdsForWindow(eq(WORK_DATE), any(), any(), eq(null)))
                .thenReturn(List.of());

        TicketResponse resp = queueCallingService.immediateIntakeTicket(
                "tkt-2",
                ImmediateIntakeRequest.builder()
                        .providerId("spec-b")
                        .reason("Customer accepted alternative Service Point")
                        .counterLabel("Quầy 2")
                        .expectedVersion(1)
                        .build(),
                caller
        );

        assertThat(resp.getStatus()).isEqualTo(TicketStatus.SERVING);
        assertThat(resp.getProviderId()).isEqualTo("spec-b");
        assertThat(ticket.getServedAt()).isEqualTo(LocalDateTime.of(WORK_DATE, CURRENT_TIME));
        verify(auditLogRepository).save(any());
        verify(reassignmentAuditRepository).save(any(TenantProviderReassignmentAudit.class));
        verify(lobbySseBroadcaster).broadcastLobbyEvent(eq(TENANT_CODE), eq("TICKET_SERVING"), any());
    }

    @Test
    @DisplayName("Atomic check-in + immediate intake admits CONFIRMED appointment directly into SERVING preserving linkage")
    void immediateIntakeAppointment_AutoRoute_ChecksInAndAdmitsDirectlyToServing() {
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1")
                .service(service)
                .workDate(WORK_DATE)
                .slotStart(LocalTime.of(10, 0))
                .slotEnd(LocalTime.of(10, 20))
                .build();
        TenantAppointment apt = TenantAppointment.builder()
                .id("apt-99")
                .appointmentCode("APT-20261228-0099")
                .service(service)
                .slot(slot)
                .requestedProvider(specialistBusy)
                .customerName("Trần Thị B")
                .customerPhone("0909998888")
                .status(AppointmentStatus.CONFIRMED)
                .build();

        when(ticketValidator.validateAppointmentForCheckIn(any(IssueTicketRequest.class), eq(WORK_DATE))).thenReturn(apt);
        when(ticketValidator.validateActiveService("srv-1")).thenReturn(service);
        when(sequenceGenerator.acquireTicketLock(TENANT_CODE, "srv-1", WORK_DATE)).thenReturn("lock-1");
        when(ticketRepository.findByAppointmentIdWithDetails("apt-99")).thenReturn(Optional.empty());
        when(shiftRepository.findActiveSpecialistsInShiftForService("srv-1", WORK_DATE, CURRENT_TIME))
                .thenReturn(List.of(specialistBusy, specialistB));
        when(ticketRepository.countServingTicketsGroupedByProvider(WORK_DATE))
                .thenReturn(List.<Object[]>of(new Object[]{"spec-busy", 1L}));
        when(ticketRepository.countHandledTicketsGroupedByProvider(WORK_DATE))
                .thenReturn(List.<Object[]>of(new Object[]{"spec-b", 2L}));
        when(appointmentRepository.findReservedProviderIdsForWindow(eq(WORK_DATE), any(), any(), eq("apt-99")))
                .thenReturn(List.of());
        when(sequenceGenerator.nextTicketNumber(TENANT_CODE, service, WORK_DATE))
                .thenReturn(new TenantTicketSequenceGenerator.GeneratedTicketNumber(10, "A-010"));
        when(ticketRepository.findByIdWithDetails(any())).thenReturn(Optional.empty());

        TicketResponse resp = queueCallingService.immediateIntakeAppointment(
                ImmediateIntakeRequest.builder()
                        .appointmentId("apt-99")
                        .autoRoute(true)
                        .reason("Appointed specialist busy with overrun")
                        .counterLabel("Quầy 1")
                        .build(),
                caller
        );

        assertThat(resp.getStatus()).isEqualTo(TicketStatus.SERVING);
        assertThat(resp.getAppointmentId()).isEqualTo("apt-99");
        assertThat(resp.getProviderId()).isEqualTo("spec-b");
        assertThat(apt.getStatus()).isEqualTo(AppointmentStatus.CHECKED_IN);
        verify(reassignmentAuditRepository).save(any(TenantProviderReassignmentAudit.class));
        verify(sequenceGenerator).releaseTicketLock(TENANT_CODE, "srv-1", WORK_DATE, "lock-1");
    }

    @Test
    @DisplayName("Atomic check-in + immediate intake to busy specialist fails with 409 without mutating appointment or issuing ticket")
    void immediateIntakeAppointment_BusySpecialist_FailsCleanlyLeavingAppointmentUnchanged() {
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1")
                .service(service)
                .workDate(WORK_DATE)
                .slotStart(LocalTime.of(10, 0))
                .slotEnd(LocalTime.of(10, 20))
                .build();
        TenantAppointment apt = TenantAppointment.builder()
                .id("apt-100")
                .appointmentCode("APT-20261228-0100")
                .service(service)
                .slot(slot)
                .requestedProvider(specialistA)
                .customerName("Lê Văn C")
                .customerPhone("0901112222")
                .status(AppointmentStatus.CONFIRMED)
                .build();

        when(ticketValidator.validateAppointmentForCheckIn(any(IssueTicketRequest.class), eq(WORK_DATE))).thenReturn(apt);
        when(ticketValidator.validateActiveService("srv-1")).thenReturn(service);
        when(sequenceGenerator.acquireTicketLock(TENANT_CODE, "srv-1", WORK_DATE)).thenReturn("lock-2");
        when(ticketRepository.findByAppointmentIdWithDetails("apt-100")).thenReturn(Optional.empty());
        when(shiftRepository.findActiveSpecialistsInShiftForService("srv-1", WORK_DATE, CURRENT_TIME))
                .thenReturn(List.of(specialistBusy));
        when(ticketRepository.countServingTicketsGroupedByProvider(WORK_DATE))
                .thenReturn(List.<Object[]>of(new Object[]{"spec-busy", 1L}));
        when(appointmentRepository.findReservedProviderIdsForWindow(eq(WORK_DATE), any(), any(), eq("apt-100")))
                .thenReturn(List.of());

        assertThatThrownBy(() -> queueCallingService.immediateIntakeAppointment(
                ImmediateIntakeRequest.builder()
                        .appointmentId("apt-100")
                        .providerId("spec-busy")
                        .build(),
                caller
        ))
                .isInstanceOf(QueueException.class)
                .extracting("code")
                .isEqualTo(QueueErrorCode.SPECIALIST_NOT_AVAILABLE.code());

        assertThat(apt.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(apt.getRequestedProvider()).isEqualTo(specialistA);
        verify(sequenceGenerator, never()).nextTicketNumber(any(), any(), any());
        verify(ticketRepository, never()).save(any());
        verify(sequenceGenerator).releaseTicketLock(TENANT_CODE, "srv-1", WORK_DATE, "lock-2");
    }

    @Test
    @DisplayName("Walk-in serve auto-balance skips specialist reserved by imminent CONFIRMED appointment")
    void serveWalkInTicket_SkipsReservedSpecialistAndSelectsUnreservedSpecialist() {
        TenantQueueTicket walkIn = TenantQueueTicket.builder()
                .id("tkt-walkin")
                .ticketCode("A-020")
                .sequenceNumber(20)
                .workDate(WORK_DATE)
                .service(service)
                .customerType(TicketCustomerType.WALK_IN)
                .status(TicketStatus.CALLING)
                .version(1)
                .issuedAt(LocalDateTime.of(WORK_DATE, LocalTime.of(9, 50)))
                .build();

        when(ticketRepository.findByIdWithDetails("tkt-walkin")).thenReturn(Optional.of(walkIn));
        when(shiftRepository.findActiveSpecialistsInShiftForService("srv-1", WORK_DATE, CURRENT_TIME))
                .thenReturn(List.of(specialistA, specialistB));
        when(ticketRepository.countServingTicketsGroupedByProvider(WORK_DATE)).thenReturn(List.of());
        // specialistA has fewer handled tickets (0 vs 5), so without reservation check it would be picked
        when(ticketRepository.countHandledTicketsGroupedByProvider(WORK_DATE))
                .thenReturn(List.<Object[]>of(new Object[]{"spec-b", 5L}));
        // specialistA is inside an active reservation window for another CONFIRMED appointment
        when(appointmentRepository.findReservedProviderIdsForWindow(
                eq(WORK_DATE), eq(LocalTime.of(9, 50)), eq(LocalTime.of(10, 20)), eq(null)))
                .thenReturn(List.of("spec-a"));

        TicketResponse resp = queueCallingService.serveTicket(
                "tkt-walkin",
                ServeTicketRequest.builder().expectedVersion(1).build(),
                caller
        );

        assertThat(resp.getStatus()).isEqualTo(TicketStatus.SERVING);
        assertThat(resp.getProviderId()).isEqualTo("spec-b");
    }

    @Test
    @DisplayName("Walk-in explicit selection of specialist reserved for imminent appointment fails with 409 Conflict")
    void serveWalkInTicket_ExplicitReservedSpecialist_ThrowsConflict() {
        TenantQueueTicket walkIn = TenantQueueTicket.builder()
                .id("tkt-walkin-2")
                .ticketCode("A-021")
                .sequenceNumber(21)
                .workDate(WORK_DATE)
                .service(service)
                .customerType(TicketCustomerType.WALK_IN)
                .status(TicketStatus.CALLING)
                .version(1)
                .issuedAt(LocalDateTime.of(WORK_DATE, LocalTime.of(9, 50)))
                .build();

        when(ticketRepository.findByIdWithDetails("tkt-walkin-2")).thenReturn(Optional.of(walkIn));
        when(shiftRepository.findActiveSpecialistsInShiftForService("srv-1", WORK_DATE, CURRENT_TIME))
                .thenReturn(List.of(specialistA));
        when(ticketRepository.countServingTicketsGroupedByProvider(WORK_DATE)).thenReturn(List.of());
        when(appointmentRepository.findReservedProviderIdsForWindow(
                eq(WORK_DATE), eq(LocalTime.of(9, 50)), eq(LocalTime.of(10, 20)), eq(null)))
                .thenReturn(List.of("spec-a"));

        assertThatThrownBy(() -> queueCallingService.serveTicket(
                "tkt-walkin-2",
                ServeTicketRequest.builder().providerId("spec-a").expectedVersion(1).build(),
                caller
        ))
                .isInstanceOf(QueueException.class)
                .extracting("code")
                .isEqualTo(QueueErrorCode.SPECIALIST_NOT_AVAILABLE.code());
    }

    @Test
    @DisplayName("Check-in with overrideProviderId validates specialist, assigns ticket, and records audit")
    void issueTicket_WithOverrideProviderId_AssignsProviderAndAudits() {
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1")
                .service(service)
                .workDate(LocalDate.now())
                .slotStart(LocalTime.of(10, 0))
                .slotEnd(LocalTime.of(10, 20))
                .build();
        TenantAppointment apt = TenantAppointment.builder()
                .id("apt-55")
                .appointmentCode("APT-20261228-0055")
                .service(service)
                .slot(slot)
                .requestedProvider(specialistBusy)
                .customerName("Phạm Văn D")
                .customerPhone("0905556666")
                .status(AppointmentStatus.CONFIRMED)
                .build();

        when(ticketValidator.validateAppointmentForCheckIn(any(), any())).thenReturn(apt);
        when(ticketValidator.validateActiveService("srv-1")).thenReturn(service);
        when(sequenceGenerator.acquireTicketLock(eq(TENANT_CODE), eq("srv-1"), any())).thenReturn("lock-55");
        when(ticketRepository.findByAppointmentIdWithDetails("apt-55")).thenReturn(Optional.empty());
        when(shiftRepository.findActiveSpecialistsInShiftForService(eq("srv-1"), any(), any()))
                .thenReturn(List.of(specialistBusy, specialistB));
        when(ticketRepository.countServingTicketsGroupedByProvider(any()))
                .thenReturn(List.<Object[]>of(new Object[]{"spec-busy", 1L}));
        when(appointmentRepository.findReservedProviderIdsForWindow(any(), any(), any(), eq("apt-55")))
                .thenReturn(List.of());
        when(sequenceGenerator.nextTicketNumber(eq(TENANT_CODE), eq(service), any()))
                .thenReturn(new TenantTicketSequenceGenerator.GeneratedTicketNumber(55, "A-055"));
        when(ticketRepository.findByIdWithDetails(any())).thenReturn(Optional.empty());

        TicketResponse resp = ticketService.issueTicket(
                IssueTicketRequest.builder()
                        .appointmentId("apt-55")
                        .overrideProviderId("spec-b")
                        .reassignmentReason("Consensual switch at reception")
                        .actorId("counter@clinic.vn")
                        .build()
        );

        assertThat(resp.getProviderId()).isEqualTo("spec-b");
        assertThat(apt.getRequestedProvider()).isEqualTo(specialistB);
        assertThat(apt.getStatus()).isEqualTo(AppointmentStatus.CHECKED_IN);
        verify(reassignmentAuditRepository).save(any(TenantProviderReassignmentAudit.class));
    }
}
