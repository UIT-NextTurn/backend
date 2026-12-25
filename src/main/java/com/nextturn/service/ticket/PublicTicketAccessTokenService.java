package com.nextturn.service.ticket;

import com.nextturn.dto.ticket.TicketResponse;

import java.util.Optional;

/**
 * Service for issuing and verifying HMAC-signed per-ticket capability tokens
 * ({@code ticketAccessToken}) and short-lived phone-verification assertions used
 * to protect public ticket-holder actions and phone-based recovery.
 */
public interface PublicTicketAccessTokenService {

    /**
     * Issues a high-entropy, HMAC-signed capability token bound to the given tenant and ticket.
     *
     * @param tenantCode tenant code
     * @param ticket     issued or recovered ticket snapshot
     * @return signed capability token string
     */
    String issueAccessToken(String tenantCode, TicketResponse ticket);

    /**
     * Validates a presented {@code ticketAccessToken} against the active tenant and target ticket.
     * Returns {@code false} (never throws) when missing, malformed, tampered, expired, or mismatched.
     *
     * @param rawToken   presented capability token
     * @param tenantCode active tenant code
     * @param ticket     resolved ticket snapshot
     * @return {@code true} only if cryptographically valid, unexpired, and bound to this tenant and ticket
     */
    boolean isValidAccessToken(String rawToken, String tenantCode, TicketResponse ticket);

    /**
     * Issues a short-lived HMAC-signed phone-verification assertion after OTP verification
     * so the customer can call {@code GET /api/v1/public/tickets/recover}.
     *
     * @param tenantCode    tenant code
     * @param customerPhone verified 10-digit customer phone number
     * @return signed phone-verification assertion token
     */
    String issuePhoneVerificationToken(String tenantCode, String customerPhone);

    /**
     * Verifies a short-lived phone-verification assertion for the active tenant and extracts
     * the verified customer phone number.
     *
     * @param rawToken   presented phone-verification assertion
     * @param tenantCode active tenant code
     * @return verified phone number if valid and unexpired; empty otherwise
     */
    Optional<String> verifyPhoneVerificationToken(String rawToken, String tenantCode);
}
