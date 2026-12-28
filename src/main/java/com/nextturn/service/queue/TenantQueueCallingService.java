package com.nextturn.service.queue;

import com.nextturn.dto.queue.CallNextTicketRequest;
import com.nextturn.dto.queue.ImmediateIntakeRequest;
import com.nextturn.dto.queue.LobbyDisplayResponse;
import com.nextturn.dto.queue.QueueBoardResponse;
import com.nextturn.dto.queue.ReassignTicketProviderRequest;
import com.nextturn.dto.queue.ServeTicketRequest;
import com.nextturn.dto.queue.TicketTransitionRequest;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Primary service contract for Counter Staff Queue Calling FSM workflows (REQ-QC-01 to REQ-QC-04).
 */
public interface TenantQueueCallingService {

    TicketResponse callNextTicket(CallNextTicketRequest request, AuthenticatedUser caller);

    TicketResponse recallTicket(String ticketId, TicketTransitionRequest request, AuthenticatedUser caller);

    TicketResponse serveTicket(String ticketId, ServeTicketRequest request, AuthenticatedUser caller);

    /**
     * Consensually reassigns a WAITING or CALLING queue ticket to another eligible in-shift
     * Service Point or clears its locked Service Point for pooled auto-routing, recording an
     * immutable audit trail entry and broadcasting the updated ticket state over SSE.
     */
    TicketResponse reassignTicketProvider(String ticketId, ReassignTicketProviderRequest request, AuthenticatedUser caller);

    /**
     * Atomically admits a WAITING or CALLING queue ticket directly into SERVING on an available
     * Service Point (explicit or auto-routed), enforcing optimistic locking and C_MAX = 1.
     */
    TicketResponse immediateIntakeTicket(String ticketId, ImmediateIntakeRequest request, AuthenticatedUser caller);

    /**
     * Atomically checks in an arriving CONFIRMED appointment and admits the customer directly into
     * SERVING on an available Service Point (explicit or auto-routed) without losing Appointment-to-Ticket linkage.
     */
    TicketResponse immediateIntakeAppointment(ImmediateIntakeRequest request, AuthenticatedUser caller);

    TicketResponse completeTicket(String ticketId, TicketTransitionRequest request, AuthenticatedUser caller);

    TicketResponse markNoShow(String ticketId, TicketTransitionRequest request, AuthenticatedUser caller);

    int autoCompleteOverdueTickets();

    QueueBoardResponse getQueueBoard(String serviceId);

    LobbyDisplayResponse getLobbyDisplay();

    SseEmitter subscribeToLobbyDisplay();

    default SseEmitter subscribeToLobbyDisplay(String lastEventId) {
        return subscribeToLobbyDisplay();
    }
}
