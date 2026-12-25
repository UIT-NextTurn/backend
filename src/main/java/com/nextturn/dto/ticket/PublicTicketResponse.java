package com.nextturn.dto.ticket;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nextturn.enums.TicketCustomerType;
import com.nextturn.enums.TicketStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Strict public-facing queue ticket response DTO returned by {@code PublicTicketController}
 * and {@code PublicCheckInController}.
 * <p>
 * Never exposes customer PII ({@code customerName}, {@code customerPhone}), internal database
 * identifiers ({@code id}, {@code appointmentId}), or staff/provider identities
 * ({@code counterStaffId}, {@code counterStaffName}, {@code providerId}, {@code providerName}).
 * Sensitive ticket-holder fields ({@code appointmentCode}, {@code feedbackToken},
 * {@code feedbackExpiresAt}) are included only when the caller presents a valid signed
 * {@code ticketAccessToken} or an authenticated session owning the ticket.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Public electronic queue ticket response containing live queue tracking metrics without customer or staff PII")
public class PublicTicketResponse {

    private String ticketCode;
    private Integer sequenceNumber;
    private LocalDate workDate;

    private String serviceId;
    private String serviceCode;
    private String serviceName;
    private Integer serviceStandardDuration;

    private String receptionPointId;
    private String receptionPointName;
    private String counterLabel;

    private Integer recallCount;
    private Integer version;
    private Boolean autoCompleted;
    private Integer actualDuration;

    private TicketCustomerType customerType;
    private TicketStatus status;

    @Schema(description = "Ticket code currently being called or served at counter", example = "A-018")
    private String currentServingNumber;

    @Schema(description = "1-based position of this ticket in the WAITING queue (1 = next to be called)", example = "3")
    private Long queuePosition;

    @Schema(description = "Number of waiting customers ahead of this ticket", example = "2")
    private Long peopleAheadCount;

    @Schema(description = "Estimated waiting time in minutes (peopleAheadCount * serviceStandardDuration)", example = "30")
    private Long estimatedWaitMinutes;

    @Schema(description = "True when peopleAheadCount <= 2 so UI triggers approaching turn alert")
    private Boolean approachingTurnAlert;

    @Schema(description = "Appointment code (returned only to capability-authorized ticket holder or authenticated owner)")
    private String appointmentCode;

    @Schema(description = "One-time CSAT feedback token (returned only to capability-authorized ticket holder or authenticated owner)")
    private String feedbackToken;

    @Schema(description = "Expiration timestamp for the feedback token (returned only to capability-authorized ticket holder or authenticated owner)")
    private LocalDateTime feedbackExpiresAt;

    @Schema(description = "Signed per-ticket capability token issued at check-in or verified recovery to authorize ticket-holder actions")
    private String ticketAccessToken;

    private LocalDateTime issuedAt;
    private LocalDateTime calledAt;
    private LocalDateTime servedAt;
    private LocalDateTime completedAt;

    /**
     * Projects a full {@link TicketResponse} onto the unauthenticated public-only view:
     * preserves live queue tracking metrics while omitting all PII, staff identities,
     * {@code appointmentCode}, {@code feedbackToken}, and {@code ticketAccessToken}.
     */
    public static PublicTicketResponse fromTicketResponsePublicOnly(TicketResponse source) {
        if (source == null) {
            return null;
        }
        return baseBuilder(source).build();
    }

    /**
     * Projects a full {@link TicketResponse} onto the authorized ticket-holder view:
     * strips all customer/staff PII and internal IDs, while including {@code appointmentCode},
     * {@code feedbackToken}, {@code feedbackExpiresAt}, and an optional {@code ticketAccessToken}.
     */
    public static PublicTicketResponse fromTicketResponseAuthorized(
            TicketResponse source,
            String ticketAccessToken
    ) {
        if (source == null) {
            return null;
        }
        return baseBuilder(source)
                .appointmentCode(source.getAppointmentCode())
                .feedbackToken(source.getFeedbackToken())
                .feedbackExpiresAt(source.getFeedbackExpiresAt())
                .ticketAccessToken(ticketAccessToken)
                .build();
    }

    private static PublicTicketResponseBuilder baseBuilder(TicketResponse source) {
        return PublicTicketResponse.builder()
                .ticketCode(source.getTicketCode())
                .sequenceNumber(source.getSequenceNumber())
                .workDate(source.getWorkDate())
                .serviceId(source.getServiceId())
                .serviceCode(source.getServiceCode())
                .serviceName(source.getServiceName())
                .serviceStandardDuration(source.getServiceStandardDuration())
                .receptionPointId(source.getReceptionPointId())
                .receptionPointName(source.getReceptionPointName())
                .counterLabel(source.getCounterLabel())
                .recallCount(source.getRecallCount())
                .version(source.getVersion())
                .autoCompleted(source.getAutoCompleted())
                .actualDuration(source.getActualDuration())
                .customerType(source.getCustomerType())
                .status(source.getStatus())
                .currentServingNumber(source.getCurrentServingNumber())
                .queuePosition(source.getQueuePosition())
                .peopleAheadCount(source.getPeopleAheadCount())
                .estimatedWaitMinutes(source.getEstimatedWaitMinutes())
                .approachingTurnAlert(source.getApproachingTurnAlert())
                .issuedAt(source.getIssuedAt())
                .calledAt(source.getCalledAt())
                .servedAt(source.getServedAt())
                .completedAt(source.getCompletedAt());
    }
}
