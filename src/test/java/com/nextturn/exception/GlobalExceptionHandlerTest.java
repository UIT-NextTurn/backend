package com.nextturn.exception;

import com.nextturn.dto.BaseResponse;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import com.nextturn.exception.ticket.TicketErrorCode;
import com.nextturn.exception.ticket.TicketException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.CannotCreateTransactionException;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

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
    @DisplayName("BaseResponse.timestamp should use UTC regardless of JVM default timezone")
    void baseResponseTimestampShouldUseUtcRegardlessOfJvmTimezone() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"));
            LocalDateTime beforeUtc = LocalDateTime.now(ZoneOffset.UTC);
            BaseResponse<Void> response = BaseResponse.ok("ok");
            LocalDateTime afterUtc = LocalDateTime.now(ZoneOffset.UTC);

            assertThat(response.getTimestamp()).isNotNull();
            assertThat(Duration.between(beforeUtc, response.getTimestamp()).abs().toSeconds()).isLessThan(5);
            assertThat(Duration.between(response.getTimestamp(), afterUtc).abs().toSeconds()).isLessThan(5);
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
