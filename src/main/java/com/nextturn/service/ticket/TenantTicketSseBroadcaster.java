package com.nextturn.service.ticket;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDate;

/**
 * Contract for real-time Server-Sent Events (SSE) queue progress broadcasting
 * to subscribed customer virtual ticket views (REQ-TICKET-03).
 */
public interface TenantTicketSseBroadcaster {

    /**
     * Subscribes a customer's browser to live queue updates for a specific ticket.
     *
     * @param tenantCode tenant code
     * @param ticketId   ticket UUID or code
     * @return configured {@link SseEmitter}
     */
    SseEmitter subscribe(String tenantCode, String ticketId);

    /**
     * Subscribes a customer's browser to live queue updates with optional {@code Last-Event-ID} replay support.
     */
    default SseEmitter subscribe(String tenantCode, String ticketId, String lastEventId) {
        return subscribe(tenantCode, ticketId);
    }

    /**
     * Subscribes a customer's browser to live queue updates with optional {@code Last-Event-ID} replay support
     * and an authorization flag indicating whether the subscriber presented a valid capability token or
     * authenticated owner session eligible to receive {@code feedbackToken} on ticket completion.
     */
    default SseEmitter subscribe(String tenantCode, String ticketId, String lastEventId, boolean authorized) {
        return lastEventId != null
                ? subscribe(tenantCode, ticketId, lastEventId)
                : subscribe(tenantCode, ticketId);
    }

    /**
     * Broadcasts updated queue metrics to all active SSE subscribers in the given tenant/service/date queue.
     *
     * @param tenantCode tenant code
     * @param serviceId  service UUID
     * @param workDate   operating work date
     * @param eventType  event identifier (e.g. {@code TICKET_ISSUED}, {@code QUEUE_ADVANCED})
     */
    void broadcastQueueUpdate(String tenantCode, String serviceId, LocalDate workDate, String eventType);

    /**
     * Sends an SSE comment heartbeat to all active ticket emitters and evicts dead connections.
     *
     * @return number of healthy emitters successfully pinged
     */
    default int sendHeartbeats() {
        return 0;
    }
}
