package com.nextturn.dto.staff;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.util.List;

/**
 * Minimal, PII-free public projection of a bookable {@code SPECIALIST} together with the sorted
 * list of dates in the requested range on which the specialist has an eligible scheduled shift.
 * Contact details are never exposed.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Public specialist option with eligible dates across a booking window (no contact details)")
public class PublicSpecialistAvailabilityResponse {

    @Schema(description = "Staff UUID used as the requestedProviderId value", example = "8f14e45f-ceea-467f-a8d0-2b1c9d3a4e01")
    private String id;

    @Schema(description = "Human-readable staff badge code", example = "STAFF-0007")
    private String staffCode;

    @Schema(description = "Specialist display name", example = "BS. Nguyễn Thị Lan")
    private String fullName;

    @Schema(description = "Sorted ascending ISO dates (YYYY-MM-DD) within the requested window when this specialist is eligible")
    private List<LocalDate> availableDates;
}
