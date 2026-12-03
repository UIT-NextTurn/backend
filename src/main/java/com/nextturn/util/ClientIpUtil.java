package com.nextturn.util;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Stateless helper resolving the originating client IP from an {@link HttpServletRequest} for rate limiting.
 * <p>
 * Honors the first hop of {@code X-Forwarded-For} (left-most, the original client) when present, and otherwise
 * falls back to {@code request.getRemoteAddr()}. Blank or {@code "unknown"} forwarded entries are skipped and
 * whitespace is trimmed, so malformed headers degrade to the direct peer address instead of breaking the caller.
 */
public final class ClientIpUtil {

    public static final String X_FORWARDED_FOR = "X-Forwarded-For";
    private static final String UNKNOWN = "unknown";
    private static final String FALLBACK_IP = "0.0.0.0";

    private ClientIpUtil() {
        // Utility class
    }

    /**
     * Extracts the client IP for the given request, never returning {@code null}.
     */
    public static String resolve(HttpServletRequest request) {
        if (request == null) {
            return FALLBACK_IP;
        }

        String forwardedFor = request.getHeader(X_FORWARDED_FOR);
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            String firstHop = firstValidHop(forwardedFor);
            if (firstHop != null) {
                return firstHop;
            }
        }

        String remoteAddr = normalize(request.getRemoteAddr());
        return remoteAddr != null ? remoteAddr : FALLBACK_IP;
    }

    private static String firstValidHop(String forwardedFor) {
        int comma = forwardedFor.indexOf(',');
        String first = normalize(comma >= 0 ? forwardedFor.substring(0, comma) : forwardedFor);
        return first;
    }

    private static String normalize(String candidate) {
        if (candidate == null) {
            return null;
        }
        String trimmed = candidate.trim();
        if (trimmed.isEmpty() || UNKNOWN.equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed;
    }
}