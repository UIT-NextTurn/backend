package com.nextturn.service.ticket.impl;

import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.service.ticket.PublicTicketAccessTokenService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Optional;

/**
 * Default HMAC-SHA256 implementation of {@link PublicTicketAccessTokenService}.
 * <p>
 * Tokens embed a 128-bit random nonce, tenant code, target identifier, and expiry timestamp,
 * signed with HMAC-SHA256 and verified in constant time via {@link MessageDigest#isEqual}.
 */
@Service
public class PublicTicketAccessTokenServiceImpl implements PublicTicketAccessTokenService {

    private static final String ACCESS_TOKEN_PREFIX = "NTTK.";
    private static final String PHONE_VERIFICATION_PREFIX = "NTPV.";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final long DEFAULT_ACCESS_TOKEN_TTL_SECONDS = 48L * 60L * 60L;
    private static final long DEFAULT_RECOVERY_ASSERTION_TTL_SECONDS = 300L;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final byte[] signingSecret;
    private final long accessTokenTtlSeconds;
    private final long recoveryAssertionTtlSeconds;
    private final Clock clock;

    @Autowired
    public PublicTicketAccessTokenServiceImpl(
            @Value("${nextturn.ticket.access-token.secret:}") String configuredSecret,
            @Value("${nextturn.ticket.access-token.ttl-seconds:172800}") long accessTokenTtlSeconds,
            @Value("${nextturn.ticket.recovery-assertion.ttl-seconds:300}") long recoveryAssertionTtlSeconds
    ) {
        this(configuredSecret, accessTokenTtlSeconds, recoveryAssertionTtlSeconds, Clock.systemUTC());
    }

    public PublicTicketAccessTokenServiceImpl(
            String configuredSecret,
            long accessTokenTtlSeconds,
            long recoveryAssertionTtlSeconds,
            Clock clock
    ) {
        this.signingSecret = resolveSecretBytes(configuredSecret);
        this.accessTokenTtlSeconds = accessTokenTtlSeconds > 0
                ? accessTokenTtlSeconds
                : DEFAULT_ACCESS_TOKEN_TTL_SECONDS;
        this.recoveryAssertionTtlSeconds = recoveryAssertionTtlSeconds > 0
                ? recoveryAssertionTtlSeconds
                : DEFAULT_RECOVERY_ASSERTION_TTL_SECONDS;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    public String issueAccessToken(String tenantCode, TicketResponse ticket) {
        if (tenantCode == null || tenantCode.isBlank() || ticket == null
                || ticket.getTicketCode() == null || ticket.getTicketCode().isBlank()) {
            return null;
        }
        String cleanTenant = tenantCode.trim().toLowerCase();
        String ticketId = ticket.getId() != null ? ticket.getId().trim() : "";
        String ticketCode = ticket.getTicketCode().trim().toUpperCase();
        String workDate = ticket.getWorkDate() != null ? ticket.getWorkDate().toString() : "";
        long expiresAtEpoch = clock.instant().getEpochSecond() + accessTokenTtlSeconds;
        String nonce = generateNonce();

        String rawPayload = cleanTenant + "|" + ticketId + "|" + ticketCode + "|" + workDate + "|" + expiresAtEpoch + "|" + nonce;
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(rawPayload.getBytes(StandardCharsets.UTF_8));
        String signature = computeHmac(rawPayload);
        return ACCESS_TOKEN_PREFIX + encodedPayload + "." + signature;
    }

    @Override
    public boolean isValidAccessToken(String rawToken, String tenantCode, TicketResponse ticket) {
        if (rawToken == null || rawToken.isBlank()
                || tenantCode == null || tenantCode.isBlank()
                || ticket == null || ticket.getTicketCode() == null || ticket.getTicketCode().isBlank()) {
            return false;
        }
        String cleanToken = rawToken.trim();
        if (!cleanToken.startsWith(ACCESS_TOKEN_PREFIX)) {
            return false;
        }

        String[] parts = cleanToken.split("\\.");
        if (parts.length != 3) {
            return false;
        }

        String rawPayload;
        try {
            rawPayload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return false;
        }

        String expectedSig = computeHmac(rawPayload);
        if (!MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                parts[2].getBytes(StandardCharsets.UTF_8))) {
            return false;
        }

        String[] fields = rawPayload.split("\\|", -1);
        if (fields.length != 6) {
            return false;
        }

        String tokenTenant = fields[0];
        String tokenTicketId = fields[1];
        String tokenTicketCode = fields[2];
        String tokenWorkDate = fields[3];
        long expiresAtEpoch;
        try {
            expiresAtEpoch = Long.parseLong(fields[4]);
        } catch (NumberFormatException ex) {
            return false;
        }

        if (clock.instant().getEpochSecond() > expiresAtEpoch) {
            return false;
        }

        if (!tenantCode.trim().equalsIgnoreCase(tokenTenant)) {
            return false;
        }

        if (!ticket.getTicketCode().trim().equalsIgnoreCase(tokenTicketCode)) {
            return false;
        }

        if (!tokenTicketId.isEmpty() && ticket.getId() != null && !ticket.getId().isBlank()
                && !tokenTicketId.equals(ticket.getId().trim())) {
            return false;
        }

        if (!tokenWorkDate.isEmpty() && ticket.getWorkDate() != null
                && !tokenWorkDate.equals(ticket.getWorkDate().toString())) {
            return false;
        }

        return true;
    }

    @Override
    public String issuePhoneVerificationToken(String tenantCode, String customerPhone) {
        if (tenantCode == null || tenantCode.isBlank()
                || customerPhone == null || customerPhone.isBlank()) {
            throw new IllegalArgumentException("tenantCode and customerPhone are required");
        }
        String cleanTenant = tenantCode.trim().toLowerCase();
        String cleanPhone = customerPhone.trim();
        long expiresAtEpoch = clock.instant().getEpochSecond() + recoveryAssertionTtlSeconds;
        String nonce = generateNonce();

        String rawPayload = cleanTenant + "|" + cleanPhone + "|" + expiresAtEpoch + "|" + nonce;
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(rawPayload.getBytes(StandardCharsets.UTF_8));
        String signature = computeHmac(rawPayload);
        return PHONE_VERIFICATION_PREFIX + encodedPayload + "." + signature;
    }

    @Override
    public Optional<String> verifyPhoneVerificationToken(String rawToken, String tenantCode) {
        if (rawToken == null || rawToken.isBlank() || tenantCode == null || tenantCode.isBlank()) {
            return Optional.empty();
        }
        String cleanToken = rawToken.trim();
        if (!cleanToken.startsWith(PHONE_VERIFICATION_PREFIX)) {
            return Optional.empty();
        }

        String[] parts = cleanToken.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }

        String rawPayload;
        try {
            rawPayload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }

        String expectedSig = computeHmac(rawPayload);
        if (!MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                parts[2].getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }

        String[] fields = rawPayload.split("\\|", -1);
        if (fields.length != 4) {
            return Optional.empty();
        }

        String tokenTenant = fields[0];
        String tokenPhone = fields[1];
        long expiresAtEpoch;
        try {
            expiresAtEpoch = Long.parseLong(fields[2]);
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }

        if (clock.instant().getEpochSecond() > expiresAtEpoch) {
            return Optional.empty();
        }
        if (!tenantCode.trim().equalsIgnoreCase(tokenTenant)) {
            return Optional.empty();
        }
        if (tokenPhone.isBlank()) {
            return Optional.empty();
        }

        return Optional.of(tokenPhone);
    }

    private static byte[] resolveSecretBytes(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            return configuredSecret.trim().getBytes(StandardCharsets.UTF_8);
        }
        byte[] randomSecret = new byte[32];
        SECURE_RANDOM.nextBytes(randomSecret);
        return randomSecret;
    }

    private static String generateNonce() {
        byte[] bytes = new byte[16];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String computeHmac(String payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(signingSecret, HMAC_ALGORITHM));
            byte[] rawHmac = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(rawHmac);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 ticket capability signature", ex);
        }
    }
}
