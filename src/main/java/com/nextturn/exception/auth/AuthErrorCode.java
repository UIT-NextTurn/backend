package com.nextturn.exception.auth;

import com.nextturn.exception.BaseErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import org.springframework.http.HttpStatus;

/**
 * Authentication and Keycloak identity routing error codes.
 */
@Getter
@Accessors(fluent = true)
@RequiredArgsConstructor
public enum AuthErrorCode implements BaseErrorCode {

    TENANT_CODE_REQUIRED("AUTH_001", "Tenant code is required", HttpStatus.BAD_REQUEST),
    INVALID_TENANT_CODE_FORMAT("AUTH_002", "Tenant code must contain only lowercase letters, numbers, and hyphens", HttpStatus.BAD_REQUEST),
    TENANT_NOT_FOUND("AUTH_003", "Tenant not found with provided code", HttpStatus.NOT_FOUND),
    TENANT_INACTIVE("AUTH_004", "Tenant facility is not active", HttpStatus.FORBIDDEN),
    INVALID_CREDENTIALS("AUTH_005", "Invalid username or password", HttpStatus.UNAUTHORIZED),
    TOKEN_EXPIRED("AUTH_006", "Authentication token has expired", HttpStatus.UNAUTHORIZED),
    INVALID_TOKEN("AUTH_007", "Malformed or invalid authentication token", HttpStatus.UNAUTHORIZED),
    REFRESH_TOKEN_EXPIRED("AUTH_008", "Refresh token has expired or been revoked", HttpStatus.UNAUTHORIZED),
    TENANT_MISMATCH("AUTH_009", "Header X-Tenant-Code does not match requested tenant", HttpStatus.BAD_REQUEST),
    ROLE_NOT_PERMITTED("AUTH_010", "User role is not permitted for this action or portal", HttpStatus.FORBIDDEN),
    KEYCLOAK_UNAVAILABLE("AUTH_011", "Keycloak identity provider service is currently unavailable", HttpStatus.SERVICE_UNAVAILABLE),
    LOGIN_URL_BUILD_FAILED("AUTH_012", "Failed to generate staff login redirect URL", HttpStatus.INTERNAL_SERVER_ERROR),
    INVALID_OTP("AUTH_013", "Invalid or expired verification code", HttpStatus.BAD_REQUEST),
    OTP_EXPIRED("AUTH_014", "Verification code has expired. Please request a new code.", HttpStatus.BAD_REQUEST),
    OTP_TOO_MANY_ATTEMPTS("AUTH_015", "Too many invalid OTP attempts. Please request a new code.", HttpStatus.TOO_MANY_REQUESTS),
    USER_BLOCKED("AUTH_016", "User account is suspended or blocked", HttpStatus.FORBIDDEN),
    OTP_COOLDOWN_ACTIVE("AUTH_017", "Please wait before requesting a new verification code", HttpStatus.TOO_MANY_REQUESTS),
    OTP_DAILY_LIMIT_EXCEEDED("AUTH_018", "Daily limit of 5 verification codes reached for this contact. Please try again after 24 hours.", HttpStatus.TOO_MANY_REQUESTS),
    WIDGET_KEY_INVALID("AUTH_019", "Invalid or unrecognized widget integration key", HttpStatus.UNAUTHORIZED),
    UNAUTHORIZED_ORIGIN_DOMAIN("AUTH_020", "Website domain is not authorized to embed the widget for this facility", HttpStatus.FORBIDDEN),
    WIDGET_SIGNATURE_INVALID("AUTH_021", "Chữ ký bảo mật không hợp lệ hoặc dữ liệu đã bị sửa đổi. Vui lòng xác thực bằng mã OTP.", HttpStatus.UNAUTHORIZED),
    WIDGET_SIGNATURE_EXPIRED("AUTH_022", "Phiên làm việc đã hết hạn. Vui lòng tải lại trang hoặc xác thực bằng mã OTP.", HttpStatus.UNAUTHORIZED),
    SESSION_REVOKED("AUTH_023", "Dashboard stream session has been revoked", HttpStatus.UNAUTHORIZED),
    WIDGET_NONCE_REPLAYED("AUTH_024", "Phiên xác thực tiện ích đã được sử dụng. Vui lòng khởi tạo lại kết nối.", HttpStatus.CONFLICT);

    private final String code;
    private final String message;
    private final HttpStatus httpStatus;
}
