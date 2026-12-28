package com.nextturn.dto.appointment;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request payload for consensual Service Point (Specialist) reassignment on a CONFIRMED Appointment
 * before check-in. Supports either assigning a specific eligible alternative specialist or clearing
 * the appointed specialist to pooled auto-routing.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Request payload to reassign a CONFIRMED appointment's Service Point before check-in")
public class ReassignAppointmentProviderRequest {

    @Schema(description = "Target eligible Specialist staff UUID (required when autoRoute is false)")
    private String providerId;

    @Schema(description = "When true, clears the appointed Service Point and switches to pooled auto-routing", defaultValue = "false")
    @Builder.Default
    private Boolean autoRoute = false;

    @Size(max = 500, message = "Lý do chuyển chuyên viên không được vượt quá 500 ký tự")
    @Schema(description = "Optional operational reason for consensual reassignment (e.g., busy with Walk-in Customer, emergency absence)")
    private String reason;
}
