package com.nextturn.controller.ticket;

import com.nextturn.constant.TenantHeaderConstant;
import com.nextturn.constant.TicketEndpointConstant;
import com.nextturn.controller.BaseController;
import com.nextturn.dto.BaseResponse;
import com.nextturn.dto.ticket.IssueTicketRequest;
import com.nextturn.dto.ticket.PublicTicketResponse;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.entity.CentralUser;
import com.nextturn.entity.TenantAppointment;
import com.nextturn.exception.AppException;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.security.PublicTicketRateLimiter;
import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.repository.appointment.TenantAppointmentRepository;
import com.nextturn.repository.auth.CentralUserRepository;
import com.nextturn.service.ticket.PublicTicketAccessTokenService;
import com.nextturn.service.ticket.TenantTicketService;
import com.nextturn.util.ClientIpUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Optional;

/**
 * Public / Customer-facing REST controller for Electronic Queue Ticket issuance (REQ-TICKET-01),
 * live queue position tracking (REQ-TICKET-02), real-time SSE streaming (REQ-TICKET-03),
 * and OTP-verified phone-based e-ticket recovery (REQ-TICKET-04).
 * <p>
 * All JSON responses use {@link PublicTicketResponse} so customer PII and staff identities are
 * never exposed on public endpoints. Sensitive ticket-holder fields ({@code feedbackToken},
 * {@code appointmentCode}) require a valid signed {@code ticketAccessToken} or an authenticated
 * session matching the ticket owner.
 */
@RestController
@RequestMapping(TicketEndpointConstant.PUBLIC_TICKETS_BASE)
@Tag(name = "Public Electronic Queue Tickets", description = "Customer endpoints for issuing queue tickets, tracking wait positions, SSE progress streaming, and verified ticket recovery (REQ-TICKET-01 to REQ-TICKET-04)")
public class PublicTicketController extends BaseController {

    public static final String X_TICKET_ACCESS_TOKEN_HEADER = "X-Ticket-Access-Token";
    public static final String X_PHONE_VERIFICATION_TOKEN_HEADER = "X-Phone-Verification-Token";

    private final TenantTicketService ticketService;
    private PublicTicketAccessTokenService accessTokenService;
    private PublicTicketRateLimiter rateLimiter;
    private CentralUserRepository centralUserRepository;
    private TenantAppointmentRepository appointmentRepository;

    @Autowired
    public PublicTicketController(TenantTicketService ticketService) {
        this.ticketService = ticketService;
    }

    @Autowired(required = false)
    public void setAccessTokenService(PublicTicketAccessTokenService accessTokenService) {
        this.accessTokenService = accessTokenService;
    }

    @Autowired(required = false)
    public void setRateLimiter(PublicTicketRateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Autowired(required = false)
    public void setCentralUserRepository(CentralUserRepository centralUserRepository) {
        this.centralUserRepository = centralUserRepository;
    }

    @Autowired(required = false)
    public void setAppointmentRepository(TenantAppointmentRepository appointmentRepository) {
        this.appointmentRepository = appointmentRepository;
    }

    @PostMapping
    @Operation(
            summary = "Cấp phát phiếu số thứ tự điện tử (REQ-TICKET-01, REQ-CHECK-IN-01/02)",
            description = "Atomically generates a strictly monotonic daily queue ticket (e.g. A-001..A-999, A-1000) and returns a signed ticketAccessToken without exposing PII."
    )
    public ResponseEntity<BaseResponse<PublicTicketResponse>> issueTicket(
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode,
            @RequestParam(required = false) String tenantCode,
            @Valid @RequestBody IssueTicketRequest request,
            HttpServletRequest httpRequest
    ) {
        ensureTenantContext(headerTenantCode, tenantCode);
        if (rateLimiter != null) {
            rateLimiter.tryAcquireTicketIssue(
                    ClientIpUtil.resolve(httpRequest),
                    request != null ? request.getCustomerPhone() : null
            );
        }
        TicketResponse response = ticketService.issueTicket(request);
        String activeTenant = resolveActiveTenant(headerTenantCode, tenantCode);
        String accessToken = resolveOrMintAccessToken(activeTenant, response);
        PublicTicketResponse publicResponse = PublicTicketResponse.fromTicketResponseAuthorized(response, accessToken);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(BaseResponse.created("Cấp phiếu số thứ tự điện tử thành công", publicResponse));
    }

    @GetMapping(TicketEndpointConstant.TICKET_RECOVER)
    @Operation(
            summary = "Tra cứu và khôi phục phiếu vé theo phiên xác thực OTP (REQ-TICKET-04)",
            description = "Recovers active queue tickets (WAITING, CALLING, SERVING) issued today after verifying either a customer OTP session JWT or a short-lived phone-verification assertion."
    )
    public ResponseEntity<BaseResponse<List<PublicTicketResponse>>> recoverTicketsByPhone(
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode,
            @RequestParam(required = false) String tenantCode,
            @Parameter(description = "Optional 10-digit customer phone number (must match verified OTP session or assertion)")
            @RequestParam(required = false) String customerPhone,
            @RequestHeader(value = X_PHONE_VERIFICATION_TOKEN_HEADER, required = false) String headerVerificationToken,
            @RequestParam(value = "verificationToken", required = false) String queryVerificationToken,
            HttpServletRequest httpRequest
    ) {
        ensureTenantContext(headerTenantCode, tenantCode);
        String activeTenant = resolveActiveTenant(headerTenantCode, tenantCode);
        if (rateLimiter != null) {
            rateLimiter.tryAcquireTicketRecover(ClientIpUtil.resolve(httpRequest), customerPhone);
        }

        String verifiedPhone = resolveVerifiedRecoveryPhone(
                activeTenant,
                customerPhone,
                firstNonBlank(headerVerificationToken, queryVerificationToken)
        );

        List<TicketResponse> tickets = ticketService.recoverTicketsByPhoneToday(verifiedPhone);
        List<PublicTicketResponse> publicTickets = tickets.stream()
                .map(ticket -> PublicTicketResponse.fromTicketResponseAuthorized(
                        ticket,
                        resolveOrMintAccessToken(activeTenant, ticket)
                ))
                .toList();
        return ResponseEntity.ok(BaseResponse.ok("Khôi phục thông tin phiếu vé thành công", publicTickets));
    }

    @GetMapping(TicketEndpointConstant.TICKET_BY_ID_OR_CODE)
    @Operation(
            summary = "Hiển thị thông tin vé ảo & vị trí hàng đợi hiện tại (REQ-TICKET-02)",
            description = "Returns live virtual ticket view without customer/staff PII. Includes feedbackToken and appointmentCode only when a valid ticketAccessToken or authenticated ticket-owner session is presented."
    )
    public ResponseEntity<BaseResponse<PublicTicketResponse>> getTicketDetails(
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode,
            @RequestParam(required = false) String tenantCode,
            @RequestHeader(value = X_TICKET_ACCESS_TOKEN_HEADER, required = false) String headerAccessToken,
            @RequestParam(value = "ticketAccessToken", required = false) String queryAccessToken,
            @Parameter(description = "Ticket UUID or ticket code (e.g. A-001)")
            @PathVariable String ticketIdOrCode,
            HttpServletRequest httpRequest
    ) {
        ensureTenantContext(headerTenantCode, tenantCode);
        if (rateLimiter != null) {
            rateLimiter.tryAcquireTicketDetails(ClientIpUtil.resolve(httpRequest));
        }

        String activeTenant = resolveActiveTenant(headerTenantCode, tenantCode);
        TicketResponse response = ticketService.getTicketDetails(ticketIdOrCode);
        String presentedToken = firstNonBlank(headerAccessToken, queryAccessToken);
        boolean authorized = isAuthorizedForTicketHolderFields(activeTenant, response, presentedToken);

        PublicTicketResponse publicResponse = authorized
                ? PublicTicketResponse.fromTicketResponseAuthorized(response, null)
                : PublicTicketResponse.fromTicketResponsePublicOnly(response);
        return ResponseEntity.ok(BaseResponse.ok("Lấy thông tin phiếu số thứ tự thành công", publicResponse));
    }

    @GetMapping(value = TicketEndpointConstant.TICKET_STREAM, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
            summary = "Đăng ký kênh SSE đồng bộ tiến độ hàng đợi thời gian thực (REQ-TICKET-03)",
            description = "Opens a Server-Sent Events (SSE) stream pushing real-time queue progress updates. Delivers feedbackToken on completion only when authorized via ticketAccessToken or authenticated ticket owner."
    )
    public ResponseEntity<SseEmitter> streamTicketProgress(
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode,
            @RequestHeader(value = "Last-Event-ID", required = false) String headerLastEventId,
            @RequestHeader(value = X_TICKET_ACCESS_TOKEN_HEADER, required = false) String headerAccessToken,
            @RequestParam(value = "lastEventId", required = false) String queryLastEventId,
            @RequestParam(value = "ticketAccessToken", required = false) String queryAccessToken,
            @RequestParam(required = false) String tenantCode,
            @PathVariable String ticketIdOrCode,
            HttpServletRequest httpRequest
    ) {
        ensureTenantContext(headerTenantCode, tenantCode);
        if (rateLimiter != null) {
            rateLimiter.tryAcquireTicketStream(ClientIpUtil.resolve(httpRequest));
        }

        String activeTenant = resolveActiveTenant(headerTenantCode, tenantCode);
        String presentedToken = firstNonBlank(headerAccessToken, queryAccessToken);
        boolean authorized = false;
        if (presentedToken != null || SecurityContextHelper.resolveCurrentUser().isPresent()) {
            try {
                TicketResponse snapshot = ticketService.getTicketDetails(ticketIdOrCode);
                authorized = isAuthorizedForTicketHolderFields(activeTenant, snapshot, presentedToken);
            } catch (RuntimeException ignored) {
                authorized = false;
            }
        }

        String effectiveCursor = com.nextturn.infrastructure.sse.SseSubscriptionHelper
                .resolveCursor(headerLastEventId, queryLastEventId);
        SseEmitter emitter;
        if (authorized) {
            emitter = ticketService.subscribeToTicketStream(ticketIdOrCode, effectiveCursor, true);
        } else {
            emitter = effectiveCursor != null
                    ? ticketService.subscribeToTicketStream(ticketIdOrCode, effectiveCursor)
                    : ticketService.subscribeToTicketStream(ticketIdOrCode);
        }
        return emitter == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(emitter);
    }

    private String resolveVerifiedRecoveryPhone(
            String activeTenant,
            String requestedPhone,
            String verificationToken
    ) {
        String cleanRequestedPhone = normalizeBlank(requestedPhone);

        if (verificationToken != null) {
            if (accessTokenService == null) {
                throw new AppException(
                        SystemErrorCode.FORBIDDEN,
                        "Mã xác thực số điện thoại không hợp lệ hoặc đã hết hạn."
                );
            }
            Optional<String> verifiedFromToken = accessTokenService.verifyPhoneVerificationToken(verificationToken, activeTenant);
            if (verifiedFromToken.isEmpty()) {
                throw new AppException(
                        SystemErrorCode.FORBIDDEN,
                        "Mã xác thực số điện thoại không hợp lệ hoặc đã hết hạn."
                );
            }
            String tokenPhone = verifiedFromToken.get();
            if (cleanRequestedPhone != null && !tokenPhone.equals(cleanRequestedPhone)) {
                throw new AppException(
                        SystemErrorCode.FORBIDDEN,
                        "Số điện thoại yêu cầu không khớp với phiên xác thực OTP."
                );
            }
            return tokenPhone;
        }

        Optional<AuthenticatedUser> currentUserOpt = SecurityContextHelper.resolveCurrentUser();
        if (currentUserOpt.isEmpty()) {
            throw new AppException(
                    SystemErrorCode.UNAUTHORIZED,
                    "Vui lòng xác thực OTP hoặc đăng nhập trước khi khôi phục phiếu vé theo số điện thoại."
            );
        }

        AuthenticatedUser currentUser = currentUserOpt.get();
        if (!currentUser.isEndUser()) {
            throw new AppException(
                    SystemErrorCode.FORBIDDEN,
                    "Phiên đăng nhập không có quyền khôi phục phiếu vé khách hàng."
            );
        }

        String verifiedUserPhone = resolveAuthenticatedUserPhone(currentUser);
        if (verifiedUserPhone == null) {
            throw new AppException(
                    SystemErrorCode.FORBIDDEN,
                    "Tài khoản chưa có số điện thoại được xác thực để khôi phục phiếu vé."
            );
        }
        if (cleanRequestedPhone != null && !verifiedUserPhone.equals(cleanRequestedPhone)) {
            throw new AppException(
                    SystemErrorCode.FORBIDDEN,
                    "Số điện thoại yêu cầu không khớp với tài khoản đã xác thực."
            );
        }
        return verifiedUserPhone;
    }

    private boolean isAuthorizedForTicketHolderFields(
            String activeTenant,
            TicketResponse ticket,
            String presentedAccessToken
    ) {
        if (ticket == null) {
            return false;
        }
        if (presentedAccessToken != null && accessTokenService != null
                && accessTokenService.isValidAccessToken(presentedAccessToken, activeTenant, ticket)) {
            return true;
        }

        Optional<AuthenticatedUser> currentUserOpt = SecurityContextHelper.resolveCurrentUser();
        if (currentUserOpt.isEmpty()) {
            return false;
        }
        AuthenticatedUser user = currentUserOpt.get();

        if (user.isSuperAdmin()) {
            return true;
        }
        if (user.isStaff()) {
            String staffTenant = user.tenantId();
            return staffTenant != null && activeTenant != null && staffTenant.trim().equalsIgnoreCase(activeTenant.trim());
        }
        if (!user.isEndUser()) {
            return false;
        }

        // 1. Check verified phone match between authenticated customer and ticket
        String userPhone = resolveAuthenticatedUserPhone(user);
        if (userPhone != null && ticket.getCustomerPhone() != null
                && userPhone.equals(ticket.getCustomerPhone().trim())) {
            return true;
        }

        // 2. Check appointment ownership when ticket is linked to an appointment
        if (appointmentRepository != null && ticket.getAppointmentId() != null && !ticket.getAppointmentId().isBlank()) {
            Optional<TenantAppointment> appointmentOpt = appointmentRepository.findById(ticket.getAppointmentId());
            if (appointmentOpt.isPresent()) {
                TenantAppointment appointment = appointmentOpt.get();
                if (user.userId() != null && user.userId().equals(appointment.getUserId())) {
                    return true;
                }
                if (user.email() != null && appointment.getCustomerEmail() != null
                        && user.email().equalsIgnoreCase(appointment.getCustomerEmail().trim())) {
                    return true;
                }
            }
        }

        return false;
    }

    private String resolveAuthenticatedUserPhone(AuthenticatedUser user) {
        if (user == null) {
            return null;
        }
        Jwt jwt = user.jwt();
        if (jwt != null) {
            String phoneClaim = firstNonBlank(
                    readStringClaim(jwt, "phone_number"),
                    readStringClaim(jwt, "phone")
            );
            if (phoneClaim != null) {
                return phoneClaim;
            }
        }
        if (centralUserRepository != null) {
            if (user.userId() != null && !user.userId().isBlank()) {
                Optional<CentralUser> byId = centralUserRepository.findById(user.userId());
                if (byId.isPresent() && byId.get().getPhoneNumber() != null && !byId.get().getPhoneNumber().isBlank()) {
                    return byId.get().getPhoneNumber().trim();
                }
            }
            if (user.email() != null && !user.email().isBlank()) {
                Optional<CentralUser> byEmail = centralUserRepository.findByEmailIgnoreCaseAndIsDeletedFalse(user.email().trim());
                if (byEmail.isPresent() && byEmail.get().getPhoneNumber() != null && !byEmail.get().getPhoneNumber().isBlank()) {
                    return byEmail.get().getPhoneNumber().trim();
                }
            }
        }
        return null;
    }

    private String resolveOrMintAccessToken(String activeTenant, TicketResponse ticket) {
        if (ticket == null) {
            return null;
        }
        if (ticket.getTicketAccessToken() != null && !ticket.getTicketAccessToken().isBlank()) {
            return ticket.getTicketAccessToken();
        }
        if (accessTokenService != null && activeTenant != null && !activeTenant.isBlank()) {
            return accessTokenService.issueAccessToken(activeTenant, ticket);
        }
        return null;
    }

    private String resolveActiveTenant(String headerTenantCode, String queryTenantCode) {
        String fromContext = normalizeBlank(TenantContextHolder.getTenantCode());
        if (fromContext != null) {
            return fromContext;
        }
        return firstNonBlank(headerTenantCode, queryTenantCode);
    }

    private static String readStringClaim(Jwt jwt, String claimName) {
        Object raw = jwt.getClaim(claimName);
        return raw instanceof String s ? normalizeBlank(s) : null;
    }

    private static String firstNonBlank(String first, String second) {
        String a = normalizeBlank(first);
        return a != null ? a : normalizeBlank(second);
    }

    private static String normalizeBlank(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
