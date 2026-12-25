package com.nextturn.service.ticket;

import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.service.ticket.impl.PublicTicketAccessTokenServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PublicTicketAccessTokenServiceTest {

    private static final String SECRET = "unit-test-ticket-access-secret-32b!";
    private static final Instant BASE_TIME = Instant.parse("2026-06-15T09:00:00Z");

    private TicketResponse sampleTicket(String id, String code) {
        return TicketResponse.builder()
                .id(id)
                .ticketCode(code)
                .workDate(LocalDate.of(2026, 6, 15))
                .build();
    }

    @Test
    @DisplayName("Valid capability token verifies for matching tenant, ticket ID, and code, and rejects tampering/cross-tenant/wrong-ticket")
    void accessTokenVerificationRules() {
        Clock clock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        PublicTicketAccessTokenService service = new PublicTicketAccessTokenServiceImpl(SECRET, 3600, 300, clock);

        TicketResponse ticket = sampleTicket("tkt-1", "A-001");
        String token = service.issueAccessToken("tenant-alpha", ticket);

        assertThat(token).startsWith("NTTK.");
        assertThat(service.isValidAccessToken(token, "tenant-alpha", ticket)).isTrue();
        assertThat(service.isValidAccessToken(token, "TENANT-ALPHA", ticket)).isTrue();

        // Cross-tenant, wrong ticket code, wrong ticket ID, or tampered signature must fail
        assertThat(service.isValidAccessToken(token, "tenant-beta", ticket)).isFalse();
        assertThat(service.isValidAccessToken(token, "tenant-alpha", sampleTicket("tkt-1", "A-002"))).isFalse();
        assertThat(service.isValidAccessToken(token, "tenant-alpha", sampleTicket("tkt-2", "A-001"))).isFalse();
        assertThat(service.isValidAccessToken(token + "x", "tenant-alpha", ticket)).isFalse();
        assertThat(service.isValidAccessToken("", "tenant-alpha", ticket)).isFalse();
        assertThat(service.isValidAccessToken(null, "tenant-alpha", ticket)).isFalse();
    }

    @Test
    @DisplayName("Expired capability token is rejected")
    void expiredAccessToken_IsRejected() {
        PublicTicketAccessTokenService issuer = new PublicTicketAccessTokenServiceImpl(
                SECRET, 60, 300, Clock.fixed(BASE_TIME, ZoneOffset.UTC));
        PublicTicketAccessTokenService verifierAfterExpiry = new PublicTicketAccessTokenServiceImpl(
                SECRET, 60, 300, Clock.fixed(BASE_TIME.plusSeconds(61), ZoneOffset.UTC));

        TicketResponse ticket = sampleTicket("tkt-1", "A-001");
        String token = issuer.issueAccessToken("tenant-alpha", ticket);

        assertThat(verifierAfterExpiry.isValidAccessToken(token, "tenant-alpha", ticket)).isFalse();
    }

    @Test
    @DisplayName("Phone verification assertion verifies matching tenant and rejects cross-tenant or expired tokens")
    void phoneVerificationAssertionRules() {
        PublicTicketAccessTokenService issuer = new PublicTicketAccessTokenServiceImpl(
                SECRET, 3600, 120, Clock.fixed(BASE_TIME, ZoneOffset.UTC));
        PublicTicketAccessTokenService verifierAfterExpiry = new PublicTicketAccessTokenServiceImpl(
                SECRET, 3600, 120, Clock.fixed(BASE_TIME.plusSeconds(121), ZoneOffset.UTC));

        String assertion = issuer.issuePhoneVerificationToken("tenant-alpha", "0901234567");

        assertThat(assertion).startsWith("NTPV.");
        assertThat(issuer.verifyPhoneVerificationToken(assertion, "tenant-alpha"))
                .isEqualTo(Optional.of("0901234567"));
        assertThat(issuer.verifyPhoneVerificationToken(assertion, "tenant-beta")).isEmpty();
        assertThat(issuer.verifyPhoneVerificationToken(assertion + "tampered", "tenant-alpha")).isEmpty();
        assertThat(verifierAfterExpiry.verifyPhoneVerificationToken(assertion, "tenant-alpha")).isEmpty();
    }
}
