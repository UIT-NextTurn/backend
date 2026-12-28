package com.nextturn.exception;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nextturn.dto.BaseResponse;
import com.nextturn.dto.checkin.AppointmentCheckInRequest;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import com.nextturn.exception.ticket.TicketErrorCode;
import com.nextturn.exception.ticket.TicketException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    @DisplayName("Should unwrap TenantException from CannotCreateTransactionException and return 404 TENANT_001")
    void shouldUnwrapTenantExceptionFromTransactionException() {
        TenantException cause = new TenantException(
                TenantErrorCode.TENANT_NOT_FOUND,
                "Tenant not found with code: smoke-missing-tenant-999"
        );
        CannotCreateTransactionException txEx = new CannotCreateTransactionException(
                "Could not open JPA EntityManager for transaction",
                cause
        );

        ResponseEntity<BaseResponse<Object>> response = handler.handleTransactionException(
                txEx,
                new MockHttpServletRequest(),
                new MockHttpServletResponse()
        );

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getErrorCode()).isEqualTo(TenantErrorCode.TENANT_NOT_FOUND.code());
        assertThat(response.getBody().getMessage()).contains("smoke-missing-tenant-999");
    }

    @Test
    @DisplayName("Should return 500 SYS_001 for non-domain TransactionException")
    void shouldReturn500ForGenericTransactionException() {
        CannotCreateTransactionException txEx = new CannotCreateTransactionException(
                "Could not open JPA EntityManager for transaction",
                new IllegalStateException("Connection pool exhausted")
        );

        ResponseEntity<BaseResponse<Object>> response = handler.handleTransactionException(
                txEx,
                new MockHttpServletRequest(),
                new MockHttpServletResponse()
        );

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getErrorCode()).isEqualTo(SystemErrorCode.INTERNAL_ERROR.code());
    }

    @Test
    @DisplayName("Should unwrap TenantException from DataAccessException and return 404 TENANT_001")
    void shouldUnwrapTenantExceptionFromDataAccessException() {
        TenantException cause = new TenantException(
                TenantErrorCode.TENANT_NOT_FOUND,
                "Tenant not found with code: unknown-tenant"
        );
        DataAccessResourceFailureException daEx = new DataAccessResourceFailureException("Unable to acquire connection", cause);

        ResponseEntity<BaseResponse<Object>> response = handler.handleDatabaseException(
                daEx,
                new MockHttpServletRequest(),
                new MockHttpServletResponse()
        );

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getErrorCode()).isEqualTo(TenantErrorCode.TENANT_NOT_FOUND.code());
    }

    @Test
    @DisplayName("Should include structured UTC timestamp data for TICKET_012 and TICKET_013 in BaseResponse")
    void shouldIncludeStructuredDataForCheckInWindowExceptions() {
        Map<String, Object> windowData = Map.of(
                "currentDateTime", "2026-12-28T09:30:00Z",
                "earliestCheckInAt", "2026-12-28T09:45:00Z",
                "latestCheckInAt", "2026-12-28T10:10:00Z",
                "slotStartAt", "2026-12-28T10:00:00Z"
        );
        TicketException ex = new TicketException(
                TicketErrorCode.CHECKIN_TOO_EARLY,
                "Bạn đến quá sớm",
                windowData
        );

        ResponseEntity<BaseResponse<Object>> response = handler.handleBaseException(
                ex,
                new MockHttpServletRequest(),
                new MockHttpServletResponse()
        );

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getErrorCode()).isEqualTo("TICKET_012");
        assertThat(response.getBody().getData()).isEqualTo(windowData);
    }

    @Test
    @DisplayName("Should reject offset-naive clientTimestamp with 400 Bad Request and accept offset-aware ISO-8601")
    void shouldRejectOffsetNaiveClientTimestampWith400BadRequest() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TestCheckInController())
                .setControllerAdvice(handler)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();

        // Offset-naive timestamp MUST be rejected with 400 Bad Request (SYS_002)
        mockMvc.perform(post("/test/check-in")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appointmentId\":\"APT-1\",\"clientTimestamp\":\"2026-12-28T16:48:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.VALIDATION_ERROR.code()));

        // Offset-aware timestamp succeeds
        mockMvc.perform(post("/test/check-in")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appointmentId\":\"APT-1\",\"clientTimestamp\":\"2026-12-28T16:48:00+07:00\"}"))
                .andExpect(status().isOk());
    }

    @RestController
    static class TestCheckInController {
        @PostMapping("/test/check-in")
        public ResponseEntity<BaseResponse<String>> checkIn(@RequestBody AppointmentCheckInRequest request) {
            return ResponseEntity.ok(BaseResponse.<String>builder().status(200).success(true).data("ok").build());
        }
    }
}
