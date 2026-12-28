package com.nextturn.service.queue.impl;

import com.nextturn.constant.ValkeyKeyConstant;
import com.nextturn.dto.queue.CallNextTicketRequest;
import com.nextturn.dto.queue.ImmediateIntakeRequest;
import com.nextturn.dto.queue.LobbyDisplayResponse;
import com.nextturn.dto.queue.QueueBoardResponse;
import com.nextturn.dto.queue.QueueTicketSummaryResponse;
import com.nextturn.dto.queue.ReassignTicketProviderRequest;
import com.nextturn.dto.queue.ServeTicketRequest;
import com.nextturn.dto.queue.TicketTransitionRequest;
import com.nextturn.dto.ticket.IssueTicketRequest;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.entity.TenantAppointment;
import com.nextturn.entity.TenantProviderReassignmentAudit;
import com.nextturn.entity.TenantQueueTicket;
import com.nextturn.entity.TenantReceptionPoint;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantStaff;
import com.nextturn.enums.AppointmentStatus;
import com.nextturn.enums.ProviderAssignmentMode;
import com.nextturn.enums.ServiceStatus;
import com.nextturn.enums.TicketCustomerType;
import com.nextturn.enums.TicketStatus;
import com.nextturn.exception.checkin.CheckInErrorCode;
import com.nextturn.exception.checkin.CheckInException;
import com.nextturn.exception.counter.CounterErrorCode;
import com.nextturn.exception.counter.CounterException;
import com.nextturn.exception.queue.QueueErrorCode;
import com.nextturn.exception.queue.QueueException;
import com.nextturn.exception.ticket.TicketErrorCode;
import com.nextturn.exception.ticket.TicketException;
import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import com.nextturn.repository.appointment.TenantAppointmentRepository;
import com.nextturn.repository.service.TenantServiceRepository;
import com.nextturn.repository.staff.TenantStaffRepository;
import com.nextturn.repository.ticket.TenantProviderReassignmentAuditRepository;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.service.BaseService;
import com.nextturn.service.checkin.TenantReceptionQrTokenService;
import com.nextturn.service.feedback.TenantFeedbackService;
import com.nextturn.service.notification.TenantQueueAlertService;
import com.nextturn.service.queue.TenantLobbySseBroadcaster;
import com.nextturn.service.queue.TenantQueueCallingService;
import com.nextturn.service.queue.TenantSpecialistDispatchService;
import com.nextturn.service.queue.TenantTicketStateMachine;
import com.nextturn.service.tenant.TenantCacheService;
import com.nextturn.service.ticket.TenantTicketQueryService;
import com.nextturn.service.ticket.TenantTicketSequenceGenerator;
import com.nextturn.service.ticket.TenantTicketSequenceGenerator.GeneratedTicketNumber;
import com.nextturn.service.ticket.TenantTicketSseBroadcaster;
import com.nextturn.service.ticket.TenantTicketValidator;
import com.nextturn.config.AsyncConfig;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.sse.SseKeyedRunnable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * Default implementation of {@link TenantQueueCallingService} orchestrating the strict
 * Queue Calling FSM (WAITING -> CALLING -> SERVING -> COMPLETED / NO_SHOW) with weighted priority
 * scoring, specialist capacity checks, load balancing, optimistic locking, and SSE broadcasts (REQ-QC-01..04).
 */
@Service
public class TenantQueueCallingServiceImpl extends BaseService implements TenantQueueCallingService {

    private static final Logger log = LoggerFactory.getLogger(TenantQueueCallingServiceImpl.class);
    private static final long NO_SHOW_MIN_RECALLS = 3L;
    private static final long NO_SHOW_MIN_WAIT_MINUTES = 3L;
    private static final double AUTO_COMPLETE_MULTIPLIER = 1.5d;

    private final TenantQueueTicketRepository ticketRepository;
    private final TenantServiceRepository serviceRepository;
    private final TenantStaffRepository staffRepository;
    private final TenantAppointmentRepository appointmentRepository;
    private final TenantTicketStateMachine stateMachine;
    private final TenantSpecialistDispatchService specialistDispatchService;
    private final TenantTicketQueryService ticketQueryService;
    private final TenantTicketSseBroadcaster ticketSseBroadcaster;
    private final TenantLobbySseBroadcaster lobbySseBroadcaster;
    private final Clock clock;
    private TenantQueueAlertService queueAlertService;
    private TenantFeedbackService feedbackService;
    private com.nextturn.service.dashboard.DashboardAnalyticsSyncService dashboardAnalyticsSyncService;
    private Executor postCommitExecutor;
    private TenantProviderReassignmentAuditRepository reassignmentAuditRepository;
    private TenantTicketValidator ticketValidator;
    private TenantTicketSequenceGenerator ticketSequenceGenerator;
    private TenantReceptionQrTokenService receptionQrTokenService;
    private TenantCacheService cacheService;

    @Autowired(required = false)
    public void setReassignmentAuditRepository(TenantProviderReassignmentAuditRepository reassignmentAuditRepository) {
        this.reassignmentAuditRepository = reassignmentAuditRepository;
    }

    @Autowired(required = false)
    public void setTicketValidator(TenantTicketValidator ticketValidator) {
        this.ticketValidator = ticketValidator;
    }

    @Autowired(required = false)
    public void setTicketSequenceGenerator(TenantTicketSequenceGenerator ticketSequenceGenerator) {
        this.ticketSequenceGenerator = ticketSequenceGenerator;
    }

    @Autowired(required = false)
    public void setReceptionQrTokenService(TenantReceptionQrTokenService receptionQrTokenService) {
        this.receptionQrTokenService = receptionQrTokenService;
    }

    @Autowired(required = false)
    public void setCacheService(TenantCacheService cacheService) {
        this.cacheService = cacheService;
    }

    @Autowired(required = false)
    @Qualifier(AsyncConfig.QUEUE_EVENT_EXECUTOR)
    public void setPostCommitExecutor(Executor postCommitExecutor) {
        this.postCommitExecutor = postCommitExecutor;
    }

    @Autowired(required = false)
    public void setDashboardAnalyticsSyncService(
            com.nextturn.service.dashboard.DashboardAnalyticsSyncService dashboardAnalyticsSyncService) {
        this.dashboardAnalyticsSyncService = dashboardAnalyticsSyncService;
    }

    @Autowired(required = false)
    public void setQueueAlertService(TenantQueueAlertService queueAlertService) {
        this.queueAlertService = queueAlertService;
    }

    @Autowired(required = false)
    public void setFeedbackService(TenantFeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    public TenantQueueCallingServiceImpl(
            TenantQueueTicketRepository ticketRepository,
            TenantServiceRepository serviceRepository,
            TenantStaffRepository staffRepository,
            TenantAppointmentRepository appointmentRepository,
            TenantTicketStateMachine stateMachine,
            TenantSpecialistDispatchService specialistDispatchService,
            TenantTicketQueryService ticketQueryService,
            TenantTicketSseBroadcaster ticketSseBroadcaster,
            TenantLobbySseBroadcaster lobbySseBroadcaster,
            TransactionTemplate transactionTemplate
    ) {
        this(ticketRepository, serviceRepository, staffRepository, appointmentRepository, stateMachine,
                specialistDispatchService, ticketQueryService, ticketSseBroadcaster, lobbySseBroadcaster,
                transactionTemplate, Clock.systemUTC());
    }

    @Autowired
    public TenantQueueCallingServiceImpl(
            TenantQueueTicketRepository ticketRepository,
            TenantServiceRepository serviceRepository,
            TenantStaffRepository staffRepository,
            TenantAppointmentRepository appointmentRepository,
            TenantTicketStateMachine stateMachine,
            TenantSpecialistDispatchService specialistDispatchService,
            TenantTicketQueryService ticketQueryService,
            @Autowired(required = false) TenantTicketSseBroadcaster ticketSseBroadcaster,
            @Autowired(required = false) TenantLobbySseBroadcaster lobbySseBroadcaster,
            @Autowired(required = false) TransactionTemplate transactionTemplate,
            @Autowired(required = false) Clock clock
    ) {
        super(transactionTemplate);
        this.ticketRepository = ticketRepository;
        this.serviceRepository = serviceRepository;
        this.staffRepository = staffRepository;
        this.appointmentRepository = appointmentRepository;
        this.stateMachine = stateMachine;
        this.specialistDispatchService = specialistDispatchService;
        this.ticketQueryService = ticketQueryService;
        this.ticketSseBroadcaster = ticketSseBroadcaster;
        this.lobbySseBroadcaster = lobbySseBroadcaster;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    public TicketResponse callNextTicket(CallNextTicketRequest request, AuthenticatedUser caller) {
        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalTime nowTime = now.toLocalTime();

        CallOutcome outcome = executeInTransaction(status -> {
            TenantService service = serviceRepository.findByIdAndIsDeletedFalse(request.getServiceId().trim())
                    .filter(s -> s.getStatus() == ServiceStatus.ACTIVE)
                    .orElseThrow(() -> new TicketException(TicketErrorCode.SERVICE_UNAVAILABLE_FOR_TICKET));

            TenantStaff counterStaff = resolveCounterStaff(request.getCounterStaffId(), caller);
            if (counterStaff != null && ticketRepository.existsByCounterStaffIdAndWorkDateAndStatus(
                    counterStaff.getId(), today, TicketStatus.CALLING)) {
                throw new CounterException(CounterErrorCode.COUNTER_HAS_ACTIVE_CALL);
            }

            // REQ-QC-01: Must have >= 1 active certified specialist available in shift
            specialistDispatchService.assertSpecialistCapacityAvailable(service, today, nowTime);

            TenantQueueTicket nextTicket = ticketRepository
                    .findNextPriorityWaitingTicketForUpdate(service.getId(), today, now)
                    .orElseThrow(() -> new QueueException(QueueErrorCode.QUEUE_EMPTY));

            stateMachine.assertValidTransition(nextTicket, TicketStatus.CALLING, null);
            TicketStatus prevStatus = nextTicket.getStatus();

            nextTicket.setStatus(TicketStatus.CALLING);
            nextTicket.setCounterStaff(counterStaff);
            nextTicket.setCalledAt(now);
            if (request.getCounterLabel() != null && !request.getCounterLabel().isBlank()) {
                nextTicket.setCounterLabel(request.getCounterLabel().trim());
            }

            TenantQueueTicket saved = saveAndFlushSafe(nextTicket);
            stateMachine.recordAuditLog(saved, prevStatus, TicketStatus.CALLING, resolveActorId(counterStaff, caller));

            TenantQueueTicket initialized = ticketRepository.findByIdWithDetails(saved.getId()).orElse(saved);
            return new CallOutcome(initialized, ticketQueryService.enrichWithQueueMetrics(initialized));
        });

        broadcastAll(tenantCode, outcome.ticket(), "TICKET_CALLED");
        LogContract.info(log, LogDomain.QUEUE, "ticket_called")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .entity("ticket", maskSensitiveId(outcome.response().getTicketCode()))
                .field("customerType", outcome.response().getCustomerType())
                .field("serviceCode", outcome.response().getServiceCode())
                .emit();
        return outcome.response();
    }

    @Override
    public TicketResponse recallTicket(String ticketId, TicketTransitionRequest request, AuthenticatedUser caller) {
        String tenantCode = resolveCurrentTenantCode();
        CallOutcome outcome = executeInTransaction(status -> {
            TenantQueueTicket ticket = findTicketOrThrow(ticketId);
            Integer expectedVersion = request != null ? request.getExpectedVersion() : null;
            stateMachine.assertValidTransition(ticket, TicketStatus.CALLING, expectedVersion);

            int nextRecall = (ticket.getRecallCount() != null ? ticket.getRecallCount() : 0) + 1;
            ticket.setRecallCount(nextRecall);
            if (request != null && request.getCounterLabel() != null && !request.getCounterLabel().isBlank()) {
                ticket.setCounterLabel(request.getCounterLabel().trim());
            }
            // Note: Keep original calledAt intact so the 3-minute waiting timer for NO_SHOW remains accurate

            TenantQueueTicket saved = saveAndFlushSafe(ticket);
            TenantStaff actorStaff = resolveCounterStaff(null, caller);
            stateMachine.recordAuditLog(saved, TicketStatus.CALLING, TicketStatus.CALLING, resolveActorId(actorStaff, caller));

            TenantQueueTicket initialized = ticketRepository.findByIdWithDetails(saved.getId()).orElse(saved);
            return new CallOutcome(initialized, ticketQueryService.enrichWithQueueMetrics(initialized));
        });

        broadcastAll(tenantCode, outcome.ticket(), "TICKET_RECALLED");
        return outcome.response();
    }

    @Override
    public TicketResponse serveTicket(String ticketId, ServeTicketRequest request, AuthenticatedUser caller) {
        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalTime nowTime = now.toLocalTime();

        CallOutcome outcome = executeInTransaction(status -> {
            TenantQueueTicket ticket = findTicketOrThrow(ticketId);
            Integer expectedVersion = request != null ? request.getExpectedVersion() : null;
            stateMachine.assertValidTransition(ticket, TicketStatus.SERVING, expectedVersion);

            String requestedProviderId = request != null ? request.getProviderId() : null;
            TenantStaff specialist = selectSpecialistForServe(ticket, requestedProviderId, today, nowTime);

            TicketStatus prevStatus = ticket.getStatus();
            ticket.setStatus(TicketStatus.SERVING);
            ticket.setProvider(specialist);
            ticket.setServedAt(now);

            TenantQueueTicket saved = saveAndFlushSafe(ticket);
            TenantStaff actorStaff = resolveCounterStaff(null, caller);
            stateMachine.recordAuditLog(saved, prevStatus, TicketStatus.SERVING, resolveActorId(actorStaff, caller));

            TenantQueueTicket initialized = ticketRepository.findByIdWithDetails(saved.getId()).orElse(saved);
            return new CallOutcome(initialized, ticketQueryService.enrichWithQueueMetrics(initialized));
        });

        broadcastAll(tenantCode, outcome.ticket(), "TICKET_SERVING");
        LogContract.info(log, LogDomain.QUEUE, "ticket_serving")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .entity("ticket", maskSensitiveId(outcome.response().getTicketCode()))
                .field("provider", outcome.response().getProviderName())
                .emit();
        return outcome.response();
    }

    @Override
    public TicketResponse reassignTicketProvider(
            String ticketId,
            ReassignTicketProviderRequest request,
            AuthenticatedUser caller
    ) {
        if (request == null) {
            throw new TicketException(TicketErrorCode.INVALID_TICKET_STATE, "Yêu cầu chuyển chuyên viên không được để trống.");
        }
        boolean autoRoute = Boolean.TRUE.equals(request.getAutoRoute());
        String targetProviderId = (request.getProviderId() != null && !request.getProviderId().isBlank())
                ? request.getProviderId().trim()
                : null;
        if (autoRoute && targetProviderId != null) {
            throw new TicketException(
                    TicketErrorCode.INVALID_TICKET_STATE,
                    "Không thể đồng thời chỉ định chuyên viên thay thế và bật chế độ tự động phân bổ."
            );
        }
        if (!autoRoute && targetProviderId == null) {
            throw new TicketException(
                    TicketErrorCode.INVALID_TICKET_STATE,
                    "Vui lòng chọn chuyên viên thay thế hoặc bật chế độ tự động phân bổ."
            );
        }

        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalTime nowTime = now.toLocalTime();
        String cleanReason = (request.getReason() != null && !request.getReason().isBlank())
                ? request.getReason().trim()
                : null;

        CallOutcome outcome = executeInTransaction(status -> {
            TenantQueueTicket ticket = findTicketOrThrow(ticketId);
            stateMachine.assertValidProviderReassignment(ticket, request.getExpectedVersion());

            String priorProviderId = ticket.getProvider() != null ? ticket.getProvider().getId() : null;
            String excludedAppointmentId = ticket.getAppointment() != null ? ticket.getAppointment().getId() : null;
            Integer serviceDuration = ticket.getService() != null ? ticket.getService().getStandardDuration() : null;

            TenantStaff resolvedProvider = null;
            ProviderAssignmentMode mode;
            if (autoRoute) {
                mode = ProviderAssignmentMode.AUTO_ROUTE;
            } else {
                mode = ProviderAssignmentMode.SPECIFIC;
                resolvedProvider = specialistDispatchService.selectOrValidateSpecialist(
                        ticket.getService().getId(),
                        targetProviderId,
                        today,
                        nowTime,
                        serviceDuration,
                        excludedAppointmentId
                );
            }

            ticket.setProvider(resolvedProvider);
            TenantQueueTicket saved = saveAndFlushSafe(ticket);

            if (saved.getAppointment() != null && appointmentRepository != null) {
                saved.getAppointment().setRequestedProvider(resolvedProvider);
                appointmentRepository.save(saved.getAppointment());
            }

            TenantStaff actorStaff = resolveCounterStaff(null, caller);
            String actorId = resolveActorId(actorStaff, caller);
            stateMachine.recordAuditLog(saved, saved.getStatus(), saved.getStatus(), actorId);
            recordReassignmentAudit(saved.getAppointment(), saved, actorId, priorProviderId,
                    resolvedProvider != null ? resolvedProvider.getId() : null, mode, cleanReason);

            TenantQueueTicket initialized = ticketRepository.findByIdWithDetails(saved.getId()).orElse(saved);
            return new CallOutcome(initialized, ticketQueryService.enrichWithQueueMetrics(initialized));
        });

        broadcastAll(tenantCode, outcome.ticket(), "TICKET_PROVIDER_REASSIGNED");
        LogContract.info(log, LogDomain.QUEUE, "ticket_provider_reassigned")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .entity("ticket", maskSensitiveId(outcome.response().getTicketCode()))
                .field("autoRoute", autoRoute)
                .field("provider", outcome.response().getProviderName())
                .emit();
        return outcome.response();
    }

    @Override
    public TicketResponse immediateIntakeTicket(
            String ticketId,
            ImmediateIntakeRequest request,
            AuthenticatedUser caller
    ) {
        boolean autoRoute = request != null && Boolean.TRUE.equals(request.getAutoRoute());
        String explicitProviderId = (request != null && request.getProviderId() != null && !request.getProviderId().isBlank())
                ? request.getProviderId().trim()
                : null;
        if (autoRoute && explicitProviderId != null) {
            throw new TicketException(
                    TicketErrorCode.INVALID_TICKET_STATE,
                    "Không thể đồng thời chỉ định chuyên viên thay thế và bật chế độ tự động phân bổ."
            );
        }

        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalTime nowTime = now.toLocalTime();
        String cleanReason = (request != null && request.getReason() != null && !request.getReason().isBlank())
                ? request.getReason().trim()
                : null;

        CallOutcome outcome = executeInTransaction(status -> {
            TenantQueueTicket ticket = findTicketOrThrow(ticketId);
            Integer expectedVersion = request != null ? request.getExpectedVersion() : null;
            stateMachine.assertValidImmediateIntake(ticket, expectedVersion);

            String priorProviderId = ticket.getProvider() != null ? ticket.getProvider().getId() : null;
            String excludedAppointmentId = ticket.getAppointment() != null ? ticket.getAppointment().getId() : null;
            Integer serviceDuration = ticket.getService() != null ? ticket.getService().getStandardDuration() : null;
            String serviceId = ticket.getService().getId();

            TenantStaff specialist;
            ProviderAssignmentMode auditMode = null;
            if (autoRoute) {
                specialist = specialistDispatchService.selectOrValidateSpecialist(
                        serviceId, null, today, nowTime, serviceDuration, excludedAppointmentId
                );
                auditMode = ProviderAssignmentMode.AUTO_ROUTE;
            } else if (explicitProviderId != null) {
                specialist = specialistDispatchService.selectOrValidateSpecialist(
                        serviceId, explicitProviderId, today, nowTime, serviceDuration, excludedAppointmentId
                );
                if (!Objects.equals(priorProviderId, specialist.getId())) {
                    auditMode = ProviderAssignmentMode.SPECIFIC;
                }
            } else if (priorProviderId != null) {
                specialist = specialistDispatchService.selectOrValidateSpecialist(
                        serviceId, priorProviderId, today, nowTime, serviceDuration, excludedAppointmentId
                );
            } else {
                specialist = specialistDispatchService.selectOrValidateSpecialist(
                        serviceId, null, today, nowTime, serviceDuration, excludedAppointmentId
                );
            }

            TicketStatus prevStatus = ticket.getStatus();
            TenantStaff counterStaff = resolveCounterStaff(
                    request != null ? request.getCounterStaffId() : null, caller
            );

            ticket.setStatus(TicketStatus.SERVING);
            ticket.setProvider(specialist);
            if (ticket.getCounterStaff() == null && counterStaff != null) {
                ticket.setCounterStaff(counterStaff);
            }
            if (request != null && request.getCounterLabel() != null && !request.getCounterLabel().isBlank()) {
                ticket.setCounterLabel(request.getCounterLabel().trim());
            }
            if (ticket.getCalledAt() == null) {
                ticket.setCalledAt(now);
            }
            ticket.setServedAt(now);

            TenantQueueTicket saved = saveAndFlushSafe(ticket);

            if (auditMode != null && saved.getAppointment() != null && appointmentRepository != null) {
                saved.getAppointment().setRequestedProvider(specialist);
                appointmentRepository.save(saved.getAppointment());
            }

            String actorId = resolveActorId(counterStaff, caller);
            stateMachine.recordAuditLog(saved, prevStatus, TicketStatus.SERVING, actorId);
            if (auditMode != null) {
                recordReassignmentAudit(saved.getAppointment(), saved, actorId, priorProviderId,
                        specialist.getId(), auditMode, cleanReason);
            }

            TenantQueueTicket initialized = ticketRepository.findByIdWithDetails(saved.getId()).orElse(saved);
            return new CallOutcome(initialized, ticketQueryService.enrichWithQueueMetrics(initialized));
        });

        broadcastAll(tenantCode, outcome.ticket(), "TICKET_SERVING");
        LogContract.info(log, LogDomain.QUEUE, "ticket_immediate_intake")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .entity("ticket", maskSensitiveId(outcome.response().getTicketCode()))
                .field("provider", outcome.response().getProviderName())
                .emit();
        return outcome.response();
    }

    @Override
    public TicketResponse immediateIntakeAppointment(ImmediateIntakeRequest request, AuthenticatedUser caller) {
        if (request == null
                || ((request.getAppointmentId() == null || request.getAppointmentId().isBlank())
                        && (request.getQrToken() == null || request.getQrToken().isBlank()))) {
            throw new TicketException(
                    TicketErrorCode.INVALID_TICKET_STATE,
                    "Vui lòng cung cấp appointmentId hoặc qrToken để tiếp nhận ngay khách đặt lịch."
            );
        }
        boolean autoRoute = Boolean.TRUE.equals(request.getAutoRoute());
        String explicitProviderId = (request.getProviderId() != null && !request.getProviderId().isBlank())
                ? request.getProviderId().trim()
                : null;
        if (autoRoute && explicitProviderId != null) {
            throw new TicketException(
                    TicketErrorCode.INVALID_TICKET_STATE,
                    "Không thể đồng thời chỉ định chuyên viên thay thế và bật chế độ tự động phân bổ."
            );
        }
        if (ticketValidator == null || ticketSequenceGenerator == null) {
            throw new TicketException(TicketErrorCode.INVALID_TICKET_STATE, "Dịch vụ cấp vé chưa sẵn sàng.");
        }

        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalTime nowTime = now.toLocalTime();

        TenantReceptionPoint receptionPoint = null;
        if (request.getReceptionQrToken() != null && !request.getReceptionQrToken().isBlank()
                && receptionQrTokenService != null) {
            receptionPoint = receptionQrTokenService.validateAndResolveToken(request.getReceptionQrToken());
        }

        IssueTicketRequest validationReq = IssueTicketRequest.builder()
                .appointmentId(request.getAppointmentId())
                .qrToken(request.getQrToken())
                .receptionQrToken(request.getReceptionQrToken())
                .build();
        TenantAppointment appointment = ticketValidator.validateAppointmentForCheckIn(validationReq, today);

        if (appointment.getStatus() == AppointmentStatus.CHECKED_IN) {
            Optional<TenantQueueTicket> existingTicket = ticketRepository.findByAppointmentIdWithDetails(appointment.getId());
            if (existingTicket.isPresent()) {
                return immediateIntakeTicket(existingTicket.get().getId(), request, caller);
            }
        }

        if (receptionPoint != null && receptionPoint.getService() != null
                && appointment.getService() != null
                && !receptionPoint.getService().getId().equals(appointment.getService().getId())) {
            throw new CheckInException(CheckInErrorCode.SERVICE_MISMATCH_WITH_RECEPTION);
        }

        TenantService service = ticketValidator.validateActiveService(
                appointment.getService() != null ? appointment.getService().getId() : null
        );
        ticketValidator.validateTenantDailyTicketQuota(tenantCode, today);

        String cleanReason = (request.getReason() != null && !request.getReason().isBlank())
                ? request.getReason().trim()
                : null;
        final TenantReceptionPoint resolvedReceptionPoint = receptionPoint;
        String lockOwnerToken = ticketSequenceGenerator.acquireTicketLock(tenantCode, service.getId(), today);

        CallOutcome outcome;
        try {
            outcome = executeInTransaction(status -> {
                Optional<TenantQueueTicket> existingInsideLock =
                        ticketRepository.findByAppointmentIdWithDetails(appointment.getId());
                if (existingInsideLock.isPresent()) {
                    TenantQueueTicket existing = existingInsideLock.get();
                    if (existing.getStatus() == TicketStatus.SERVING) {
                        return new CallOutcome(existing, ticketQueryService.enrichWithQueueMetrics(existing));
                    }
                    throw new QueueException(QueueErrorCode.ACTIVE_TICKET_IN_QUEUE);
                }

                String priorProviderId = appointment.getRequestedProvider() != null
                        ? appointment.getRequestedProvider().getId()
                        : null;

                // Validate & select free specialist BEFORE consuming a ticket sequence or mutating appointment
                TenantStaff specialist;
                ProviderAssignmentMode auditMode = null;
                if (autoRoute) {
                    specialist = specialistDispatchService.selectOrValidateSpecialist(
                            service.getId(), null, today, nowTime, service.getStandardDuration(), appointment.getId()
                    );
                    auditMode = ProviderAssignmentMode.AUTO_ROUTE;
                } else if (explicitProviderId != null) {
                    specialist = specialistDispatchService.selectOrValidateSpecialist(
                            service.getId(), explicitProviderId, today, nowTime, service.getStandardDuration(), appointment.getId()
                    );
                    if (!Objects.equals(priorProviderId, specialist.getId())) {
                        auditMode = ProviderAssignmentMode.SPECIFIC;
                    }
                } else if (priorProviderId != null) {
                    specialist = specialistDispatchService.selectOrValidateSpecialist(
                            service.getId(), priorProviderId, today, nowTime, service.getStandardDuration(), appointment.getId()
                    );
                } else {
                    specialist = specialistDispatchService.selectOrValidateSpecialist(
                            service.getId(), null, today, nowTime, service.getStandardDuration(), appointment.getId()
                    );
                }

                GeneratedTicketNumber generated = ticketSequenceGenerator.nextTicketNumber(tenantCode, service, today);
                TenantStaff counterStaff = resolveCounterStaff(request.getCounterStaffId(), caller);
                String counterLabel = (request.getCounterLabel() != null && !request.getCounterLabel().isBlank())
                        ? request.getCounterLabel().trim()
                        : null;

                TenantQueueTicket ticket = TenantQueueTicket.builder()
                        .id(UUID.randomUUID().toString())
                        .ticketCode(generated.ticketCode())
                        .sequenceNumber(generated.sequenceNumber())
                        .workDate(today)
                        .service(service)
                        .appointment(appointment)
                        .provider(specialist)
                        .counterStaff(counterStaff)
                        .counterLabel(counterLabel)
                        .receptionPoint(resolvedReceptionPoint)
                        .customerName(appointment.getCustomerName())
                        .customerPhone(appointment.getCustomerPhone())
                        .customerType(TicketCustomerType.APPOINTMENT)
                        .status(TicketStatus.SERVING)
                        .recallCount(0)
                        .autoCompleted(false)
                        .approachingAlertSent(false)
                        .issuedAt(now)
                        .calledAt(now)
                        .servedAt(now)
                        .build();

                TenantQueueTicket saved = saveAndFlushSafe(ticket);

                if (appointmentRepository != null) {
                    if (auditMode != null) {
                        appointment.setRequestedProvider(specialist);
                    }
                    appointment.setStatus(AppointmentStatus.CHECKED_IN);
                    appointmentRepository.save(appointment);
                }

                String actorId = resolveActorId(counterStaff, caller);
                stateMachine.recordAuditLog(saved, TicketStatus.WAITING, TicketStatus.SERVING, actorId);
                if (auditMode != null) {
                    recordReassignmentAudit(appointment, saved, actorId, priorProviderId,
                            specialist.getId(), auditMode, cleanReason);
                }

                TenantQueueTicket initialized = ticketRepository.findByIdWithDetails(saved.getId()).orElse(saved);
                return new CallOutcome(initialized, ticketQueryService.enrichWithQueueMetrics(initialized));
            });
        } finally {
            ticketSequenceGenerator.releaseTicketLock(tenantCode, service.getId(), today, lockOwnerToken);
        }

        if (cacheService != null) {
            try {
                long todayTotal = ticketRepository.countByWorkDate(today);
                cacheService.setCachedCount(ValkeyKeyConstant.tenantTodayTicketsKey(tenantCode), todayTotal, Duration.ofSeconds(60));
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.QUEUE, "telemetry_cache_refresh")
                        .outcome(LogOutcome.DEGRADED)
                        .tenant(tenantCode)
                        .cause(ex)
                        .emit();
            }
        }
        if (dashboardAnalyticsSyncService != null && outcome.ticket() != null) {
            try {
                dashboardAnalyticsSyncService.onTicketIssued(tenantCode, outcome.ticket());
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.QUEUE, "dashboard_analytics_hook")
                        .outcome(LogOutcome.DEGRADED)
                        .tenant(tenantCode)
                        .entity("ticket", maskSensitiveId(outcome.response().getTicketCode()))
                        .cause(ex)
                        .emit();
            }
        }

        broadcastAll(tenantCode, outcome.ticket(), "TICKET_SERVING");
        LogContract.info(log, LogDomain.QUEUE, "appointment_immediate_intake")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .entity("ticket", maskSensitiveId(outcome.response().getTicketCode()))
                .field("appointmentCode", appointment.getAppointmentCode())
                .field("provider", outcome.response().getProviderName())
                .emit();
        return outcome.response();
    }

    @Override
    public TicketResponse completeTicket(String ticketId, TicketTransitionRequest request, AuthenticatedUser caller) {
        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);

        CallOutcome outcome = executeInTransaction(status -> {
            TenantQueueTicket ticket = findTicketOrThrow(ticketId);
            Integer expectedVersion = request != null ? request.getExpectedVersion() : null;
            stateMachine.assertValidTransition(ticket, TicketStatus.COMPLETED, expectedVersion);

            TicketStatus prevStatus = ticket.getStatus();
            ticket.setStatus(TicketStatus.COMPLETED);
            ticket.setCompletedAt(now);
            ticket.setAutoCompleted(false);
            if (ticket.getServedAt() != null && !now.isBefore(ticket.getServedAt())) {
                ticket.setActualDuration((int) Duration.between(ticket.getServedAt(), now).getSeconds());
            }
            if (feedbackService != null) {
                feedbackService.prepareFeedbackToken(ticket, now);
            }

            TenantQueueTicket saved = saveAndFlushSafe(ticket);
            TenantStaff actorStaff = resolveCounterStaff(null, caller);
            stateMachine.recordAuditLog(saved, prevStatus, TicketStatus.COMPLETED, resolveActorId(actorStaff, caller));

            TenantQueueTicket initialized = ticketRepository.findByIdWithDetails(saved.getId()).orElse(saved);
            return new CallOutcome(initialized, ticketQueryService.enrichWithQueueMetrics(initialized));
        });

        broadcastAll(tenantCode, outcome.ticket(), "TICKET_COMPLETED");
        return outcome.response();
    }

    @Override
    public TicketResponse markNoShow(String ticketId, TicketTransitionRequest request, AuthenticatedUser caller) {
        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);

        CallOutcome outcome = executeInTransaction(status -> {
            TenantQueueTicket ticket = findTicketOrThrow(ticketId);
            Integer expectedVersion = request != null ? request.getExpectedVersion() : null;
            stateMachine.assertValidTransition(ticket, TicketStatus.NO_SHOW, expectedVersion);

            int recalls = ticket.getRecallCount() != null ? ticket.getRecallCount() : 0;
            long minutesSinceCalled = ticket.getCalledAt() != null && !now.isBefore(ticket.getCalledAt())
                    ? Duration.between(ticket.getCalledAt(), now).toMinutes()
                    : 0L;

            if (recalls < NO_SHOW_MIN_RECALLS && minutesSinceCalled < NO_SHOW_MIN_WAIT_MINUTES) {
                throw new QueueException(QueueErrorCode.NO_SHOW_PRECONDITION_NOT_MET);
            }

            TicketStatus prevStatus = ticket.getStatus();
            ticket.setStatus(TicketStatus.NO_SHOW);
            ticket.setCompletedAt(now);

            TenantStaff actorStaff = resolveCounterStaff(null, caller);
            if (ticket.getCounterStaff() == null && actorStaff != null) {
                ticket.setCounterStaff(actorStaff);
            }

            // Sync linked pre-booked appointment to NO_SHOW per REQ-QC-04
            TenantAppointment linkedAppointment = ticket.getAppointment();
            if (linkedAppointment != null && appointmentRepository != null) {
                linkedAppointment.setStatus(AppointmentStatus.NO_SHOW);
                appointmentRepository.save(linkedAppointment);
            }

            TenantQueueTicket saved = saveAndFlushSafe(ticket);
            stateMachine.recordAuditLog(saved, prevStatus, TicketStatus.NO_SHOW, resolveActorId(actorStaff, caller));

            TenantQueueTicket initialized = ticketRepository.findByIdWithDetails(saved.getId()).orElse(saved);
            return new CallOutcome(initialized, ticketQueryService.enrichWithQueueMetrics(initialized));
        });

        broadcastAll(tenantCode, outcome.ticket(), "TICKET_NO_SHOW");
        return outcome.response();
    }

    @Override
    public int autoCompleteOverdueTickets() {
        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);

        List<TenantQueueTicket> completed = executeInTransaction(status -> {
            List<TenantQueueTicket> servingTickets = ticketRepository.findAllServingWithDetails();
            if (servingTickets == null || servingTickets.isEmpty()) {
                return List.of();
            }

            List<TenantQueueTicket> overdue = servingTickets.stream()
                    .filter(t -> isOverdueForAutoComplete(t, now))
                    .toList();
            if (overdue.isEmpty()) {
                return List.of();
            }

            for (TenantQueueTicket ticket : overdue) {
                stateMachine.assertValidTransition(ticket, TicketStatus.COMPLETED, ticket.getVersion());
                ticket.setStatus(TicketStatus.COMPLETED);
                ticket.setCompletedAt(now);
                ticket.setAutoCompleted(true);
                ticket.setActualDuration((int) Duration.between(ticket.getServedAt(), now).getSeconds());
                if (feedbackService != null) {
                    feedbackService.prepareFeedbackToken(ticket, now);
                }
            }

            List<TenantQueueTicket> savedList = ticketRepository.saveAll(overdue);
            ticketRepository.flush();

            for (TenantQueueTicket saved : savedList) {
                stateMachine.recordAuditLog(saved, TicketStatus.SERVING, TicketStatus.COMPLETED, "SYSTEM_AUTO_COMPLETE");
            }
            return savedList;
        });

        for (TenantQueueTicket ticket : completed) {
            broadcastAll(tenantCode, ticket, "TICKET_AUTO_COMPLETED");
        }
        return completed.size();
    }

    @Override
    public QueueBoardResponse getQueueBoard(String serviceId) {
        resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalTime nowTime = now.toLocalTime();
        String cleanServiceId = (serviceId != null && !serviceId.isBlank()) ? serviceId.trim() : null;

        return executeInTransaction(status -> {
            List<TenantQueueTicket> todayTickets =
                    ticketRepository.findByWorkDateAndOptionalServiceWithDetails(today, cleanServiceId);

            List<QueueTicketSummaryResponse> waiting = todayTickets.stream()
                    .filter(t -> t.getStatus() == TicketStatus.WAITING)
                    .map(t -> toBoardCard(t, now))
                    .sorted(Comparator
                            .comparingLong(QueueTicketSummaryResponse::getPriorityScore).reversed()
                            .thenComparing(QueueTicketSummaryResponse::getIssuedAt)
                            .thenComparingInt(QueueTicketSummaryResponse::getSequenceNumber))
                    .toList();

            List<QueueTicketSummaryResponse> calling = todayTickets.stream()
                    .filter(t -> t.getStatus() == TicketStatus.CALLING)
                    .map(t -> toBoardCard(t, now))
                    .toList();

            List<QueueTicketSummaryResponse> serving = todayTickets.stream()
                    .filter(t -> t.getStatus() == TicketStatus.SERVING)
                    .map(t -> toBoardCard(t, now))
                    .toList();

            List<QueueTicketSummaryResponse> completed = todayTickets.stream()
                    .filter(t -> t.getStatus() == TicketStatus.COMPLETED)
                    .map(t -> toBoardCard(t, now))
                    .toList();

            return QueueBoardResponse.builder()
                    .workDate(today)
                    .serviceId(cleanServiceId)
                    .waitingTickets(waiting)
                    .callingTickets(calling)
                    .servingTickets(serving)
                    .completedTickets(completed)
                    .specialists(specialistDispatchService.getSpecialistWorkloads(cleanServiceId, today, nowTime))
                    .build();
        });
    }

    @Override
    public LobbyDisplayResponse getLobbyDisplay() {
        String tenantCode = resolveCurrentTenantCode();
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();

        return executeInTransaction(status -> {
            List<TenantQueueTicket> active = ticketRepository.findActiveLobbyTicketsByWorkDate(today);
            List<QueueTicketSummaryResponse> calling = active.stream()
                    .filter(t -> t.getStatus() == TicketStatus.CALLING)
                    .map(t -> toPublicLobbyCard(t, now))
                    .toList();
            List<QueueTicketSummaryResponse> serving = active.stream()
                    .filter(t -> t.getStatus() == TicketStatus.SERVING)
                    .map(t -> toPublicLobbyCard(t, now))
                    .toList();

            return LobbyDisplayResponse.builder()
                    .tenantCode(tenantCode)
                    .workDate(today)
                    .callingTickets(calling)
                    .servingTickets(serving)
                    .generatedAt(now)
                    .build();
        });
    }

    @Override
    public SseEmitter subscribeToLobbyDisplay() {
        return subscribeToLobbyDisplay(null);
    }

    @Override
    public SseEmitter subscribeToLobbyDisplay(String lastEventId) {
        String tenantCode = resolveCurrentTenantCode();
        if (lobbySseBroadcaster == null) {
            SseEmitter emitter = new SseEmitter(0L);
            emitter.complete();
            return emitter;
        }
        return (lastEventId != null && !lastEventId.isBlank())
                ? lobbySseBroadcaster.subscribe(tenantCode, lastEventId)
                : lobbySseBroadcaster.subscribe(tenantCode);
    }

    private boolean isOverdueForAutoComplete(TenantQueueTicket ticket, LocalDateTime now) {
        if (ticket.getServedAt() == null || now.isBefore(ticket.getServedAt())) {
            return false;
        }
        int standardDuration = (ticket.getService() != null
                && ticket.getService().getStandardDuration() != null
                && ticket.getService().getStandardDuration() > 0)
                ? ticket.getService().getStandardDuration()
                : 15;
        long elapsedSeconds = Duration.between(ticket.getServedAt(), now).getSeconds();
        double thresholdSeconds = standardDuration * 60.0d * AUTO_COMPLETE_MULTIPLIER;
        return elapsedSeconds >= thresholdSeconds;
    }

    /**
     * Chooses the specialist for a serve transition:
     * <ul>
     *     <li>An explicit request is validated strictly (existing behavior).</li>
     *     <li>Otherwise, if the ticket carries an appointment-preferred provider, honor it
     *     best-effort; if it is off-shift or busy, fall back to least-loaded auto-assignment.</li>
     *     <li>Otherwise use the existing least-loaded auto-assignment.</li>
     * </ul>
     */
    private TenantStaff selectSpecialistForServe(
            TenantQueueTicket ticket,
            String requestedProviderId,
            LocalDate today,
            LocalTime nowTime
    ) {
        String serviceId = ticket.getService().getId();
        Integer serviceDuration = ticket.getService().getStandardDuration();
        String excludedAppointmentId = ticket.getAppointment() != null ? ticket.getAppointment().getId() : null;
        if (requestedProviderId != null && !requestedProviderId.isBlank()) {
            return specialistDispatchService.selectOrValidateSpecialist(
                    serviceId, requestedProviderId, today, nowTime, serviceDuration, excludedAppointmentId
            );
        }
        if (ticket.getProvider() != null && ticket.getProvider().getId() != null) {
            try {
                return specialistDispatchService.selectOrValidateSpecialist(
                        serviceId, ticket.getProvider().getId(), today, nowTime, serviceDuration, excludedAppointmentId
                );
            } catch (QueueException ex) {
                // Preferred specialist unavailable -> seamlessly fall back to auto-assignment.
            }
        }
        return specialistDispatchService.selectOrValidateSpecialist(
                serviceId, null, today, nowTime, serviceDuration, excludedAppointmentId
        );
    }

    private void recordReassignmentAudit(
            TenantAppointment appointment,
            TenantQueueTicket ticket,
            String actorId,
            String previousProviderId,
            String newProviderId,
            ProviderAssignmentMode mode,
            String reason
    ) {
        if (reassignmentAuditRepository == null) {
            return;
        }
        String safeActor = (actorId != null && !actorId.isBlank()) ? actorId.trim() : "COUNTER_STAFF";
        TenantProviderReassignmentAudit audit = TenantProviderReassignmentAudit.builder()
                .id(UUID.randomUUID().toString())
                .appointment(appointment)
                .ticket(ticket)
                .actorId(safeActor)
                .previousProviderId(previousProviderId)
                .newProviderId(newProviderId)
                .assignmentMode(mode)
                .reason(reason)
                .build();
        reassignmentAuditRepository.save(audit);
    }

    private TenantQueueTicket findTicketOrThrow(String ticketId) {
        if (ticketId == null || ticketId.isBlank()) {
            throw new TicketException(TicketErrorCode.TICKET_NOT_FOUND);
        }
        return ticketRepository.findByIdWithDetails(ticketId.trim())
                .orElseThrow(() -> new TicketException(TicketErrorCode.TICKET_NOT_FOUND));
    }

    private TenantQueueTicket saveAndFlushSafe(TenantQueueTicket ticket) {
        try {
            TenantQueueTicket saved = ticketRepository.save(ticket);
            ticketRepository.flush();
            return saved;
        } catch (OptimisticLockingFailureException ex) {
            throw new QueueException(QueueErrorCode.VERSION_CONFLICT);
        }
    }

    private TenantStaff resolveCounterStaff(String explicitStaffId, AuthenticatedUser caller) {
        if (staffRepository == null) {
            return null;
        }
        if (explicitStaffId != null && !explicitStaffId.isBlank()) {
            return staffRepository.findByIdAndIsDeletedFalse(explicitStaffId.trim()).orElse(null);
        }
        if (caller == null) {
            return null;
        }
        if (caller.userId() != null && !caller.userId().isBlank()) {
            var bySub = staffRepository.findByKeycloakUserIdAndIsDeletedFalse(caller.userId().trim());
            if (bySub.isPresent()) {
                return bySub.get();
            }
        }
        if (caller.email() != null && !caller.email().isBlank()) {
            return staffRepository.findByEmailAndIsDeletedFalse(caller.email().trim()).orElse(null);
        }
        return null;
    }

    private String resolveActorId(TenantStaff staff, AuthenticatedUser caller) {
        if (staff != null) {
            return staff.getStaffCode() != null ? staff.getStaffCode() : staff.getId();
        }
        if (caller != null) {
            return caller.email() != null ? caller.email() : caller.userId();
        }
        return "COUNTER_STAFF";
    }

    private QueueTicketSummaryResponse toBoardCard(TenantQueueTicket t, LocalDateTime now) {
        return QueueTicketSummaryResponse.builder()
                .id(t.getId())
                .ticketCode(t.getTicketCode())
                .sequenceNumber(t.getSequenceNumber())
                .serviceId(t.getService() != null ? t.getService().getId() : null)
                .serviceCode(t.getService() != null ? t.getService().getServiceCode() : null)
                .serviceName(t.getService() != null ? t.getService().getServiceName() : null)
                .customerType(t.getCustomerType())
                .customerName(t.getCustomerName())
                .customerPhone(t.getCustomerPhone())
                .status(t.getStatus())
                .priorityScore(stateMachine.computePriorityScore(t, now))
                .waitingMinutes(stateMachine.computeWaitingMinutes(t, now))
                .recallCount(t.getRecallCount())
                .version(t.getVersion())
                .autoCompleted(t.getAutoCompleted())
                .actualDuration(t.getActualDuration())
                .counterStaffId(t.getCounterStaff() != null ? t.getCounterStaff().getId() : null)
                .counterStaffName(t.getCounterStaff() != null ? t.getCounterStaff().getFullName() : null)
                .counterLabel(t.getCounterLabel())
                .providerId(t.getProvider() != null ? t.getProvider().getId() : null)
                .providerName(t.getProvider() != null ? t.getProvider().getFullName() : null)
                .issuedAt(t.getIssuedAt())
                .calledAt(t.getCalledAt())
                .servedAt(t.getServedAt())
                .completedAt(t.getCompletedAt())
                .build();
    }

    /**
     * Public lobby frame: only display-safe fields are populated. Internal DB identifiers,
     * customer PII (name/phone) and staff/provider identities are intentionally omitted, mirroring
     * the SSE snapshot emitted by {@code TenantLobbySseBroadcasterImpl#toSummaryCard}.
     */
    private QueueTicketSummaryResponse toPublicLobbyCard(TenantQueueTicket t, LocalDateTime now) {
        return QueueTicketSummaryResponse.builder()
                .ticketCode(t.getTicketCode())
                .sequenceNumber(t.getSequenceNumber())
                .serviceCode(t.getService() != null ? t.getService().getServiceCode() : null)
                .serviceName(t.getService() != null ? t.getService().getServiceName() : null)
                .customerType(t.getCustomerType())
                .status(t.getStatus())
                .priorityScore(stateMachine.computePriorityScore(t, now))
                .waitingMinutes(stateMachine.computeWaitingMinutes(t, now))
                .recallCount(t.getRecallCount())
                .version(t.getVersion())
                .autoCompleted(t.getAutoCompleted())
                .counterLabel(t.getCounterLabel())
                .issuedAt(t.getIssuedAt())
                .calledAt(t.getCalledAt())
                .servedAt(t.getServedAt())
                .completedAt(t.getCompletedAt())
                .build();
    }

    private void broadcastAll(String tenantCode, TenantQueueTicket ticket, String eventType) {
        if (ticket == null) {
            return;
        }
        String traceId = MDC.get(LogContract.MDC_TRACE_ID);
        Runnable fanOutTask = () -> executeBroadcastAllWithContext(tenantCode, traceId, ticket, eventType);
        dispatchAfterCommit(fanOutTask, tenantCode, ticket.getTicketCode());
    }

    private void dispatchAfterCommit(Runnable task, String tenantCode, String ticketCode) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submitPostCommit(task, tenantCode, ticketCode);
                }
            });
            return;
        }
        submitPostCommit(task, tenantCode, ticketCode);
    }

    private void submitPostCommit(Runnable task, String tenantCode, String ticketCode) {
        if (postCommitExecutor != null) {
            try {
                postCommitExecutor.execute(new SseKeyedRunnable(tenantCode, task));
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.QUEUE, "post_commit_fanout_submit")
                        .outcome(LogOutcome.DEGRADED)
                        .tenant(tenantCode)
                        .entity("ticket", maskSensitiveId(ticketCode))
                        .cause(ex)
                        .emit();
            }
            return;
        }
        task.run();
    }

    private void executeBroadcastAllWithContext(
            String tenantCode,
            String traceId,
            TenantQueueTicket ticket,
            String eventType
    ) {
        String previousTenant = TenantContextHolder.getTenantCode();
        String previousTrace = MDC.get(LogContract.MDC_TRACE_ID);
        try {
            if (tenantCode != null && !tenantCode.isBlank()) {
                TenantContextHolder.setTenantCode(tenantCode);
            }
            if (traceId != null && !traceId.isBlank()) {
                LogContract.bindTraceId(traceId);
            }
            executeBroadcastAll(tenantCode, ticket, eventType);
        } finally {
            if (previousTenant != null) {
                TenantContextHolder.setTenantCode(previousTenant);
            } else {
                TenantContextHolder.clear();
            }
            if (previousTrace != null) {
                LogContract.bindTraceId(previousTrace);
            } else {
                LogContract.clearTraceId();
            }
        }
    }

    private void executeBroadcastAll(String tenantCode, TenantQueueTicket ticket, String eventType) {
        if (queueAlertService != null) {
            try {
                if (TicketStatus.CALLING.equals(ticket.getStatus())
                        && ("TICKET_CALLED".equals(eventType) || "TICKET_RECALLED".equals(eventType))) {
                    queueAlertService.dispatchCounterCallNotification(ticket);
                }
                if (ticket.getService() != null) {
                    queueAlertService.processWaitingTurnAlerts(ticket.getService().getId(), ticket.getWorkDate());
                }
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.QUEUE, "notification_hook")
                        .outcome(LogOutcome.DEGRADED)
                        .entity("ticket", maskSensitiveId(ticket.getTicketCode()))
                        .cause(ex)
                        .emit();
            }
        }
        if (feedbackService != null
                && TicketStatus.COMPLETED.equals(ticket.getStatus())
                && ("TICKET_COMPLETED".equals(eventType) || "TICKET_AUTO_COMPLETED".equals(eventType))) {
            try {
                feedbackService.dispatchFeedbackSurvey(tenantCode, ticket);
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.QUEUE, "feedback_survey_hook")
                        .outcome(LogOutcome.DEGRADED)
                        .entity("ticket", maskSensitiveId(ticket.getTicketCode()))
                        .cause(ex)
                        .emit();
            }
        }
        if (dashboardAnalyticsSyncService != null) {
            try {
                if ("TICKET_SERVING".equals(eventType)) {
                    dashboardAnalyticsSyncService.onTicketServing(tenantCode, ticket);
                } else if ("TICKET_COMPLETED".equals(eventType) || "TICKET_AUTO_COMPLETED".equals(eventType)) {
                    dashboardAnalyticsSyncService.onTicketCompleted(tenantCode, ticket);
                } else if ("TICKET_NO_SHOW".equals(eventType)) {
                    dashboardAnalyticsSyncService.onTicketNoShow(tenantCode, ticket);
                }
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.QUEUE, "dashboard_analytics_hook")
                        .outcome(LogOutcome.DEGRADED)
                        .entity("ticket", maskSensitiveId(ticket.getTicketCode()))
                        .cause(ex)
                        .emit();
            }
        }
        if (ticketSseBroadcaster != null && ticket.getService() != null) {
            try {
                ticketSseBroadcaster.broadcastQueueUpdate(
                        tenantCode, ticket.getService().getId(), ticket.getWorkDate(), eventType
                );
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.QUEUE, "ticket_sse_hook")
                        .outcome(LogOutcome.DEGRADED)
                        .entity("ticket", maskSensitiveId(ticket.getTicketCode()))
                        .cause(ex)
                        .emit();
            }
        }
        if (lobbySseBroadcaster != null) {
            try {
                lobbySseBroadcaster.broadcastLobbyEvent(tenantCode, eventType, ticket);
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.QUEUE, "lobby_sse_hook")
                        .outcome(LogOutcome.DEGRADED)
                        .entity("ticket", maskSensitiveId(ticket.getTicketCode()))
                        .cause(ex)
                        .emit();
            }
        }
    }

    /**
     * Redacts a ticket code/id before it reaches application logs, keeping only the last two
     * characters so operators can correlate events without leaking a full identifier.
     */
    static String maskSensitiveId(String value) {
        if (value == null || value.isBlank()) {
            return "***";
        }
        String trimmed = value.trim();
        if (trimmed.length() <= 2) {
            return "***";
        }
        return "***" + trimmed.substring(trimmed.length() - 2);
    }

    private record CallOutcome(TenantQueueTicket ticket, TicketResponse response) {
    }
}
