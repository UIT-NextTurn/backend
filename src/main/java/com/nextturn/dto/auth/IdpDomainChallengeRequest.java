package com.nextturn.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Payload submitted by a TENANT_ADMIN to claim or verify ownership of a corporate email domain via DNS TXT.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Corporate email domain ownership challenge or verification request")
public class IdpDomainChallengeRequest {

    @NotBlank(message = "Email domain is required")
    @Schema(description = "Corporate email domain to claim and verify via DNS TXT", example = "clinic-saigon.vn")
    private String emailDomain;
}
