package com.nextturn.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/**
 * Base runtime exception wrapping domain {@link BaseErrorCode}.
 */
@Getter
public class BaseException extends RuntimeException {

    private final String code;
    private final HttpStatus httpStatus;
    private final Object data;

    public BaseException(BaseErrorCode errorCode) {
        this(errorCode, errorCode.message(), null);
    }

    public BaseException(BaseErrorCode errorCode, String customMessage) {
        this(errorCode, customMessage, null);
    }

    public BaseException(BaseErrorCode errorCode, Object data) {
        this(errorCode, errorCode.message(), data);
    }

    public BaseException(BaseErrorCode errorCode, String customMessage, Object data) {
        super(customMessage);
        this.code = errorCode.code();
        this.httpStatus = errorCode.httpStatus();
        this.data = data;
    }

    public int getStatus() {
        return httpStatus != null ? httpStatus.value() : HttpStatus.BAD_REQUEST.value();
    }
}
