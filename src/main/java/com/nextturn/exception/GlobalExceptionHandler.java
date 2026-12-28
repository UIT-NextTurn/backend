package com.nextturn.exception;

import com.nextturn.dto.BaseResponse;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.HashMap;
import java.util.Map;

/**
 * Global exception handler capturing application exceptions and formatting standard responses with domain error codes.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    public static final int DEFAULT_RATE_LIMIT_RETRY_AFTER_SECONDS = 5;

    @ExceptionHandler(BaseException.class)
    public ResponseEntity<BaseResponse<Object>> handleBaseException(
            BaseException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        LogContract.warn(log, LogDomain.SYSTEM, "domain_exception")
                .outcome(LogOutcome.REJECTED)
                .field("errorCode", ex.getCode())
                .cause(ex)
                .emit();
        if (isCommitted(servletResponse)) {
            return null;
        }
        HttpStatus status = ex.getHttpStatus() != null ? ex.getHttpStatus() : HttpStatus.BAD_REQUEST;
        BaseResponse<Object> responseBody = ex.getData() != null
                ? BaseResponse.error(ex.getStatus(), ex.getMessage(), ex.getCode(), ex.getData())
                : BaseResponse.error(ex.getStatus(), ex.getMessage(), ex.getCode());
        return buildJsonErrorResponse(
                status,
                responseBody,
                request
        );
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<BaseResponse<Object>> handleAccessDeniedException(
            AccessDeniedException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        LogContract.warn(log, LogDomain.SECURITY, "access_denied")
                .outcome(LogOutcome.REJECTED)
                .cause(ex)
                .emit();
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.FORBIDDEN,
                BaseResponse.error(
                        HttpStatus.FORBIDDEN.value(),
                        "Access denied: Insufficient permissions to access this resource",
                        SystemErrorCode.FORBIDDEN.code()
                ),
                request
        );
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<BaseResponse<Object>> handleAuthenticationException(
            AuthenticationException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        LogContract.warn(log, LogDomain.SECURITY, "authentication_required")
                .outcome(LogOutcome.REJECTED)
                .cause(ex)
                .emit();
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.UNAUTHORIZED,
                BaseResponse.error(
                        HttpStatus.UNAUTHORIZED.value(),
                        "Unauthorized: Authentication required",
                        SystemErrorCode.UNAUTHORIZED.code()
                ),
                request
        );
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<BaseResponse<Map<String, String>>> handleValidationException(
            MethodArgumentNotValidException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        if (isCommitted(servletResponse)) {
            return null;
        }
        Map<String, String> errors = new HashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            errors.put(error.getField(), error.getDefaultMessage());
        }
        String firstMessage = errors.values().stream().findFirst().orElse(SystemErrorCode.VALIDATION_ERROR.message());

        BaseResponse<Map<String, String>> response = BaseResponse.<Map<String, String>>builder()
                .status(HttpStatus.BAD_REQUEST.value())
                .success(false)
                .errorCode(SystemErrorCode.VALIDATION_ERROR.code())
                .message(firstMessage)
                .data(errors)
                .build();
        return buildJsonErrorResponse(HttpStatus.BAD_REQUEST, response, request);
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<BaseResponse<Map<String, String>>> handleBindException(
            BindException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        if (isCommitted(servletResponse)) {
            return null;
        }
        Map<String, String> errors = new HashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            errors.put(error.getField(), error.getDefaultMessage());
        }
        BaseResponse<Map<String, String>> response = BaseResponse.<Map<String, String>>builder()
                .status(HttpStatus.BAD_REQUEST.value())
                .success(false)
                .errorCode(SystemErrorCode.VALIDATION_ERROR.code())
                .message(SystemErrorCode.VALIDATION_ERROR.message())
                .data(errors)
                .build();
        return buildJsonErrorResponse(HttpStatus.BAD_REQUEST, response, request);
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<BaseResponse<Object>> handleBadParameterException(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.BAD_REQUEST,
                BaseResponse.error(
                        HttpStatus.BAD_REQUEST.value(),
                        ex.getMessage(),
                        SystemErrorCode.INVALID_PARAMETER.code()
                ),
                request
        );
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<BaseResponse<Object>> handleUnreadableMessage(
            HttpMessageNotReadableException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.BAD_REQUEST,
                BaseResponse.error(
                        HttpStatus.BAD_REQUEST.value(),
                        "Malformed JSON request body",
                        SystemErrorCode.VALIDATION_ERROR.code()
                ),
                request
        );
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<BaseResponse<Object>> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                BaseResponse.error(
                        HttpStatus.UNSUPPORTED_MEDIA_TYPE.value(),
                        ex.getMessage(),
                        SystemErrorCode.UNSUPPORTED_MEDIA_TYPE.code()
                ),
                request
        );
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<BaseResponse<Object>> handleNotFound(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.NOT_FOUND,
                BaseResponse.error(
                        HttpStatus.NOT_FOUND.value(),
                        SystemErrorCode.RESOURCE_NOT_FOUND.message(),
                        SystemErrorCode.RESOURCE_NOT_FOUND.code()
                ),
                request
        );
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<BaseResponse<Object>> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.METHOD_NOT_ALLOWED,
                BaseResponse.error(
                        HttpStatus.METHOD_NOT_ALLOWED.value(),
                        ex.getMessage(),
                        SystemErrorCode.METHOD_NOT_ALLOWED.code()
                ),
                request
        );
    }

    @ExceptionHandler(TransactionException.class)
    public ResponseEntity<BaseResponse<Object>> handleTransactionException(
            TransactionException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        BaseException domainCause = findCause(ex, BaseException.class);
        if (domainCause != null) {
            return handleBaseException(domainCause, request, servletResponse);
        }
        return handleGenericException(ex, request, servletResponse);
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<BaseResponse<Object>> handleDatabaseException(
            DataAccessException ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        BaseException domainCause = findCause(ex, BaseException.class);
        if (domainCause != null) {
            return handleBaseException(domainCause, request, servletResponse);
        }
        LogContract.error(log, LogDomain.SYSTEM, "database_error")
                .outcome(LogOutcome.FAILED)
                .causeWithStack(ex)
                .emit();
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                BaseResponse.error(
                        HttpStatus.INTERNAL_SERVER_ERROR.value(),
                        SystemErrorCode.DATABASE_ERROR.message(),
                        SystemErrorCode.DATABASE_ERROR.code()
                ),
                request
        );
    }

    private <T extends Throwable> T findCause(Throwable root, Class<T> targetType) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = root;
        while (current != null && visited.add(current)) {
            if (targetType.isInstance(current)) {
                return targetType.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }

    @ExceptionHandler({AsyncRequestNotUsableException.class, AsyncRequestTimeoutException.class})
    public ResponseEntity<Void> handleAsyncClientDisconnect(Exception ex) {
        LogContract.debug(log, LogDomain.SYSTEM, "async_stream_closed")
                .outcome(LogOutcome.DEGRADED)
                .cause(ex)
                .emit();
        return null;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<BaseResponse<Object>> handleGenericException(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        LogContract.error(log, LogDomain.SYSTEM, "unhandled_exception")
                .outcome(LogOutcome.FAILED)
                .causeWithStack(ex)
                .emit();
        if (isCommitted(servletResponse)) {
            return null;
        }
        return buildJsonErrorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                BaseResponse.error(
                        HttpStatus.INTERNAL_SERVER_ERROR.value(),
                        "Internal server error: " + ex.getMessage(),
                        SystemErrorCode.INTERNAL_ERROR.code()
                ),
                request
        );
    }

    /**
     * Clears any controller-level {@code produces = text/event-stream} media-type restriction so
     * Spring MVC always serializes error envelopes as {@code application/json} instead of failing
     * content negotiation with HTTP 406 and falling through to {@code /error}.
     */
    private <T> ResponseEntity<BaseResponse<T>> buildJsonErrorResponse(
            HttpStatus status,
            BaseResponse<T> body,
            HttpServletRequest request
    ) {
        if (request != null) {
            request.removeAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE);
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore());
        if (status == HttpStatus.TOO_MANY_REQUESTS) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(DEFAULT_RATE_LIMIT_RETRY_AFTER_SECONDS));
        }
        return builder.body(body);
    }

    private boolean isCommitted(HttpServletResponse response) {
        return response != null && response.isCommitted();
    }
}
