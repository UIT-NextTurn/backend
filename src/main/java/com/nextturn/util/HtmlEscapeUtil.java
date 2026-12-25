package com.nextturn.util;

import org.springframework.web.util.HtmlUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * Shared HTML output encoding and URL scheme sanitization utility for outbound HTML emails.
 * <p>
 * Uses UTF-8 mode of {@link HtmlUtils#htmlEscape(String, String)} so HTML special characters
 * ({@code <}, {@code >}, {@code &}, {@code "}, {@code '}) are entity-encoded while Vietnamese
 * and other Unicode characters are preserved verbatim.
 */
public final class HtmlEscapeUtil {

    private static final String SAFE_FALLBACK_URL = "#";

    private HtmlEscapeUtil() {
        // Prevent instantiation
    }

    /**
     * HTML-escapes the given value using UTF-8 encoding.
     *
     * @param value raw text value (may be {@code null})
     * @return HTML-escaped string, or empty string if {@code value} is {@code null}
     */
    public static String escape(String value) {
        if (value == null) {
            return "";
        }
        return HtmlUtils.htmlEscape(value, StandardCharsets.UTF_8.name());
    }

    /**
     * Validates that a URL uses an {@code http} or {@code https} scheme with a non-blank host.
     * Rejects unsafe schemes (such as {@code javascript:}, {@code data:}, {@code vbscript:})
     * and malformed URIs by falling back to {@code "#"}.
     * <p>
     * Callers substituting the returned value into HTML attributes must still HTML-escape it
     * with {@link #escape(String)}.
     *
     * @param url candidate URL string
     * @return trimmed safe HTTP(S) URL, or {@code "#"} if invalid or disallowed
     */
    public static String sanitizeHttpUrl(String url) {
        if (url == null || url.isBlank()) {
            return SAFE_FALLBACK_URL;
        }
        String trimmed = url.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return SAFE_FALLBACK_URL;
            }
        }
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) {
                return SAFE_FALLBACK_URL;
            }
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return SAFE_FALLBACK_URL;
            }
            return trimmed;
        } catch (Exception ex) {
            return SAFE_FALLBACK_URL;
        }
    }
}
