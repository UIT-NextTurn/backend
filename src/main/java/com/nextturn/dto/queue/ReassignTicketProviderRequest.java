package com.nextturn.dto.queue;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request payload for consensual Service Point (Specialist) reassignment on a WAITING or CALLING
 * Queue Ticket. Supports either assigning a specific eligible alternative specialist or clearing
 * the locked specialist to pooled auto-routing.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Request payload to reassign a WAITING or CALLING queue ticket's Service Point")
public class ReassignTicketProviderRequest {

    @Schema(description = "Target eligible Specialist staff UUID (required when autoRoute is false)")
    private String providerId;

    @Schema(description = "When true, clears the locked Service Point and switches to pooled auto-routing", defaultValue = "false")
    @Builder.Default
    private Boolean autoRoute = false;

    @Size(max = 500, message = "Lý do chuyển chuyên viên không được vượt quá 500 ký tự")
    @Schema(description = "Optional operational reason for consensual reassignment (e.g., busy with Walk-in Customer, emergency absence)")
    private String reason;

    @Schema(description = "Expected optimistic lock version for concurrency control (returns 409 Conflict if stale)")
    private Integer expectedVersion;
}
