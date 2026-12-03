package com.nextturn.infrastructure.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.dto.queue.LobbyDisplayResponse;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.entity.TenantQueueTicket;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantStaff;
import com.nextturn.enums.ServiceStatus;
import com.nextturn.enums.TicketStatus;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.service.queue.TenantTicketStateMachine;
import com.nextturn.service.queue.impl.TenantLobbySseBroadcasterImpl;
import com.nextturn.service.queue.impl.TenantQueueCallingServiceImpl;
import com.nextturn.service.ticket.TenantTicketQueryService;
import com.nextturn.service.ticket.impl.TenantTicketSseBroadcasterImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Privacy regression suite for SSE payloads: public Lobby and Ticket frames must never expose
 * customer PII, staff/provider identities, feedback secrets, or internal database identifiers.
 * The payloads are serialized exactly as Jackson would write them to the event stream.
 */
class SsePayloadPrivacyTest {

    private static final String TENANT_CODE = "clinic_a";
    private static final String SERVICE_ID = "internal-service-id-123";
    private static final LocalDate WORK_DATE = LocalDate.of(2026, 12, 3);
    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-12-03T03:00:00Z"),
            ZoneId.of("Asia/Ho_Chi_Minh")
    );

    private static final String INTERNAL_TICKET_ID = "internal-ticket-id-999";
    private static final String INTERNAL_STAFF_ID = "internal-staff-id-777";
    private static final String STAFF_NAME = "Secret Staff Name";
    private static final String PROVIDER_NAME = "Secret Provider Name";
    private static final String CUSTOMER_NAME = "Jane Customer";
    private static final String CUSTOMER_PHONE = "+84901234567";
    private static final String FEEDBACK_TOKEN = "fb-secret-token-value";

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @AfterEach
    void clearContext() {
        com.nextturn.infrastructure.multitenancy.TenantContextHolder.clear();
    }

    @Test
    @DisplayName("Ticket SSE frames omit internal DB id, feedback secrets, customer PII and staff/provider identities")
    void ticketFramesOmitSensitiveFields() throws Exception {
        TenantTicketQueryService queryService = mock(TenantTicketQueryService.class);
        TicketResponse snapshot = TicketResponse.builder()
                .id(INTERNAL_TICKET_ID)
                .ticketCode("A-123")
                .serviceId(SERVICE_ID)
                .serviceCode("A")
                .serviceName("General Consultation")
                .workDate(WORK_DATE)
                .status(TicketStatus.CALLING)
                .counterLabel(null)
                .counterStaffId(INTERNAL_STAFF_ID)
                .counterStaffName(STAFF_NAME)
                .providerId("internal-provider-id-555")
                .providerName(PROVIDER_NAME)
                .customerName(CUSTOMER_NAME)
                .customerPhone(CUSTOMER_PHONE)
                .feedbackToken(FEEDBACK_TOKEN)
                .feedbackExpiresAt(LocalDateTime.now(FIXED_CLOCK).plusHours(24))
                .build();

        when(queryService.getTicketDetails(INTERNAL_TICKET_ID)).thenReturn(snapshot);
        when(queryService.getTicketDetailsBatch(eq(SERVICE_ID), eq(WORK_DATE), anyCollection()))
                .thenReturn(Map.of(INTERNAL_TICKET_ID, snapshot));

        RecordingEmitter emitter = new RecordingEmitter();
        TenantTicketSseBroadcasterImpl broadcaster = new TenantTicketSseBroadcasterImpl(queryService) {
            @Override
            protected SseEmitter createEmitter() {
                return emitter;
            }
        };

        broadcaster.subscribe(TENANT_CODE, INTERNAL_TICKET_ID);
        broadcaster.broadcastQueueUpdate(TENANT_CODE, SERVICE_ID, WORK_DATE, "TICKET_CALLED");

        assertThat(emitter.payloads).hasSize(2);
        String serializedFrames = serializeAll(emitter.payloads);
        String rawFrameMetadata = String.join("\n", emitter.rawParts);

        assertThat(serializedFrames).contains("A-123");
        assertAbsent(rawFrameMetadata,
                INTERNAL_TICKET_ID,
                FEEDBACK_TOKEN,
                STAFF_NAME,
                PROVIDER_NAME,
                CUSTOMER_NAME,
                CUSTOMER_PHONE);
        assertAbsent(serializedFrames,
                INTERNAL_TICKET_ID,
                FEEDBACK_TOKEN,
                STAFF_NAME,
                PROVIDER_NAME,
                CUSTOMER_NAME,
                CUSTOMER_PHONE,
                "\"ticketId\"",
                "\"feedbackToken\"",
                "\"feedbackExpiresAt\"",
                "\"counterStaffId\"",
                "\"counterStaffName\"",
                "\"providerId\"",
                "\"providerName\"",
                "\"customerName\"",
                "\"customerPhone\"");
    }

    @Test
    @DisplayName("Lobby SSE frames omit internal ids, staff/provider names, customer PII and auth/feedback tokens")
    void lobbyFramesOmitSensitiveFields() throws Exception {
        TenantQueueTicketRepository ticketRepository = mock(TenantQueueTicketRepository.class);

        TenantService service = TenantService.builder()
                .id(SERVICE_ID)
                .serviceCode("B")
                .serviceName("Cardiology")
                .standardDuration(15)
                .status(ServiceStatus.ACTIVE)
                .isDeleted(false)
                .build();
        TenantStaff counterStaff = TenantStaff.builder()
                .id(INTERNAL_STAFF_ID)
                .fullName(STAFF_NAME)
                .build();
        TenantStaff provider = TenantStaff.builder()
                .id("internal-provider-id-555")
                .fullName(PROVIDER_NAME)
                .build();
        TenantQueueTicket ticket = TenantQueueTicket.builder()
                .id(INTERNAL_TICKET_ID)
                .ticketCode("B-045")
                .sequenceNumber(45)
                .workDate(WORK_DATE)
                .service(service)
                .counterStaff(counterStaff)
                .provider(provider)
                .counterLabel("Counter 2")
                .customerName(CUSTOMER_NAME)
                .customerPhone(CUSTOMER_PHONE)
                .status(TicketStatus.CALLING)
                .issuedAt(LocalDateTime.now(FIXED_CLOCK).minusMinutes(3))
                .build();

        when(ticketRepository.findActiveLobbyTicketsByWorkDate(any())).thenReturn(List.of(ticket));

        RecordingEmitter emitter = new RecordingEmitter();
        TenantLobbySseBroadcasterImpl broadcaster = new TenantLobbySseBroadcasterImpl(ticketRepository, null, FIXED_CLOCK, null) {
            @Override
            protected SseEmitter createEmitter() {
                return emitter;
            }
        };

        broadcaster.subscribe(TENANT_CODE);
        broadcaster.broadcastLobbyEvent(TENANT_CODE, "TICKET_CALLED", ticket);

        assertThat(emitter.payloads).hasSize(2);
        String serializedFrames = serializeAll(emitter.payloads);
        String rawFrameMetadata = String.join("\n", emitter.rawParts);

        assertThat(serializedFrames).contains("B-045", "Counter 2", "Cardiology");
        assertAbsent(rawFrameMetadata,
                INTERNAL_TICKET_ID,
                INTERNAL_STAFF_ID,
                SERVICE_ID,
                STAFF_NAME,
                PROVIDER_NAME,
                CUSTOMER_NAME,
                CUSTOMER_PHONE,
                FEEDBACK_TOKEN);
        assertAbsent(serializedFrames,
                INTERNAL_TICKET_ID,
                INTERNAL_STAFF_ID,
                SERVICE_ID,
                STAFF_NAME,
                PROVIDER_NAME,
                CUSTOMER_NAME,
                CUSTOMER_PHONE,
                FEEDBACK_TOKEN,
                "\"id\"",
                "\"serviceId\"",
                "\"customerName\"",
                "\"customerPhone\"",
                "\"counterStaffId\"",
                "\"counterStaffName\"",
                "\"providerId\"",
                "\"providerName\"",
                "\"feedbackToken\"",
                "\"feedbackExpiresAt\"");
    }

    @Test
    @DisplayName("Public lobby REST snapshot omits internal ids, staff/provider names, customer PII and feedback tokens")
    void publicLobbyRestSnapshotOmitsSensitiveFields() throws Exception {
        TenantQueueTicketRepository ticketRepository = mock(TenantQueueTicketRepository.class);

        TenantService service = TenantService.builder()
                .id(SERVICE_ID)
                .serviceCode("B")
                .serviceName("Cardiology")
                .standardDuration(15)
                .status(ServiceStatus.ACTIVE)
                .isDeleted(false)
                .build();
        TenantStaff counterStaff = TenantStaff.builder()
                .id(INTERNAL_STAFF_ID)
                .fullName(STAFF_NAME)
                .build();
        TenantStaff provider = TenantStaff.builder()
                .id("internal-provider-id-555")
                .fullName(PROVIDER_NAME)
                .build();
        TenantQueueTicket ticket = TenantQueueTicket.builder()
                .id(INTERNAL_TICKET_ID)
                .ticketCode("B-045")
                .sequenceNumber(45)
                .workDate(WORK_DATE)
                .service(service)
                .counterStaff(counterStaff)
                .provider(provider)
                .counterLabel("Counter 2")
                .customerName(CUSTOMER_NAME)
                .customerPhone(CUSTOMER_PHONE)
                .status(TicketStatus.CALLING)
                .issuedAt(LocalDateTime.now(FIXED_CLOCK).minusMinutes(3))
                .build();

        when(ticketRepository.findActiveLobbyTicketsByWorkDate(any())).thenReturn(List.of(ticket));

        TenantQueueCallingServiceImpl queueCallingService = new TenantQueueCallingServiceImpl(
                ticketRepository, null, null, null, mock(TenantTicketStateMachine.class),
                null, null, null, null, null, FIXED_CLOCK);

        com.nextturn.infrastructure.multitenancy.TenantContextHolder.setTenantCode(TENANT_CODE);
        LobbyDisplayResponse display = queueCallingService.getLobbyDisplay();
        String json = objectMapper.writeValueAsString(display);

        // Display-safe values remain available to the lobby TV.
        assertThat(json).contains("B-045", "Counter 2", "Cardiology");
        assertAbsent(json,
                INTERNAL_TICKET_ID,
                INTERNAL_STAFF_ID,
                SERVICE_ID,
                STAFF_NAME,
                PROVIDER_NAME,
                CUSTOMER_NAME,
                CUSTOMER_PHONE,
                FEEDBACK_TOKEN,
                "\"id\"",
                "\"serviceId\"",
                "\"customerName\"",
                "\"customerPhone\"",
                "\"counterStaffId\"",
                "\"counterStaffName\"",
                "\"providerId\"",
                "\"providerName\"",
                "\"feedbackToken\"",
                "\"feedbackExpiresAt\"");
    }

    private static void assertAbsent(String haystack, String... forbidden) {
        for (String value : forbidden) {
            assertThat(haystack)
                    .as("SSE frame must not contain %s", value)
                    .doesNotContain(value);
        }
    }

    private String serializeAll(List<Object> payloads) throws Exception {
        List<String> frames = new ArrayList<>();
        for (Object payload : payloads) {
            frames.add(objectMapper.writeValueAsString(payload));
        }
        return String.join("\n", frames);
    }

    /**
     * Captures the raw payload objects passed to the emitter so the test can serialize the exact
     * JSON a real SSE client would receive.
     */
    private static final class RecordingEmitter extends SseEmitter {
        private final List<Object> payloads = new ArrayList<>();
        private final List<String> rawParts = new ArrayList<>();

        RecordingEmitter() {
            super(0L);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            for (DataWithMediaType part : builder.build()) {
                Object data = part.getData();
                if (data instanceof String text) {
                    // SSE metadata such as id:, event: and retry: lines.
                    rawParts.add(text);
                } else if (data != null) {
                    payloads.add(data);
                }
            }
        }
    }
}
