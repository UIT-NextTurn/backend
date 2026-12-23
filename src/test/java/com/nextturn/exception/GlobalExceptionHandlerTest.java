package com.nextturn.exception;

import com.nextturn.dto.BaseResponse;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.CannotCreateTransactionException;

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
}
