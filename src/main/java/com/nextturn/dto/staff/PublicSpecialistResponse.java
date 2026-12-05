package com.nextturn.dto.staff;

import com.nextturn.entity.TenantStaff;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Minimal, PII-free public projection of a bookable {@code SPECIALIST}.
 * Only display-safe identifiers are exposed; contact details are never returned.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Public specialist option for the customer booking picker (no contact details)")
public class PublicSpecialistResponse {

    @Schema(description = "Staff UUID used as the requestedProviderId value", example = "8f14e45f-ceea-467f-a8d0-2b1c9d3a4e01")
    private String id;

    @Schema(description = "Human-readable staff badge code", example = "STAFF-0007")
    private String staffCode;

    @Schema(description = "Specialist display name", example = "BS. Nguyễn Thị Lan")
    private String fullName;

    public static PublicSpecialistResponse fromEntity(TenantStaff staff) {
        if (staff == null) {
            return null;
        }
        return PublicSpecialistResponse.builder()
                .id(staff.getId())
                .staffCode(staff.getStaffCode())
                .fullName(staff.getFullName())
                .build();
    }
}
