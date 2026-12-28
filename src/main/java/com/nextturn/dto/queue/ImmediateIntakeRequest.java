package com.nextturn.dto.queue;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request payload for atomic immediate intake of an arriving Booking Customer directly into
 * {@code SERVING} on an available Service Point (either a chosen eligible specialist or the
 * least-loaded free specialist under auto-routing).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Request payload to immediately admit an arriving Booking Customer into SERVING")
public class ImmediateIntakeRequest {

    @Schema(description = "CONFIRMED appointment UUID or code (used for atomic check-in + immediate intake)")
    private String appointmentId;

    @Schema(description = "Appointment QR token (alternative to appointmentId for atomic check-in + immediate intake)")
    private String qrToken;

    @Schema(description = "Optional dynamic/static reception point QR token scanned at the lobby")
    private String receptionQrToken;

    @Schema(description = "Optional explicit target Specialist staff UUID; if omitted and autoRoute is true, picks least-loaded free specialist")
    private String providerId;

    @Schema(description = "When true, ignores any appointed specialist lock and auto-routes to the least-loaded free Service Point", defaultValue = "false")
    @Builder.Default
    private Boolean autoRoute = false;

    @Size(max = 500, message = "Lý do chuyển chuyên viên không được vượt quá 500 ký tự")
    @Schema(description = "Optional operational reason when consensually reassigning Service Point during immediate intake")
    private String reason;

    @Schema(description = "Optional counter staff UUID override (defaults to authenticated staff)")
    private String counterStaffId;

    @Schema(description = "Optional counter label shown on Lobby Display (e.g., 'Quầy 1')", example = "Quầy 1")
    private String counterLabel;

    @Schema(description = "Expected optimistic lock version (used when admitting an already-issued WAITING/CALLING ticket)")
    private Integer expectedVersion;
}
