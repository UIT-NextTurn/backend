package com.nextturn.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * DNS TXT domain ownership challenge and verification status for tenant SSO configuration.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "DNS TXT domain ownership challenge and verification status")
public class IdpDomainChallengeResponse {

    @Schema(description = "Normalized corporate email domain", example = "clinic-saigon.vn")
    private String emailDomain;

    @Schema(description = "DNS TXT record host where the challenge token should be published", example = "_nextturn-verification.clinic-saigon.vn")
    private String txtRecordHost;

    @Schema(description = "DNS TXT record value to publish", example = "nextturn-domain-verification=9f86d081884c7d659a2feaa0c55ad015")
    private String txtRecordValue;

    @Schema(description = "Whether DNS TXT ownership verification has succeeded", example = "false")
    private boolean verified;

    @Schema(description = "Timestamp when DNS TXT ownership was verified")
    private LocalDateTime verifiedAt;
}
