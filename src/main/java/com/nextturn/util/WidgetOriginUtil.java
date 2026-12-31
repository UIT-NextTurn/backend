package com.nextturn.util;

import com.nextturn.entity.CentralAllowedDomain;

import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * Normalization and matching utilities for embedded Widget host origins and legacy
 * {@code central__allowed_domains} entries (REQ-AUTH-06, REQ-AUTH-08).
 * <p>
 * Supports both strict normalized origins ({@code https://clinic.vn}, {@code https://app.clinic.vn:8443},
 * {@code http://localhost:3000}) and legacy bare hostnames/wildcards ({@code localhost:3000},
 * {@code booking.shop-b.internal}, {@code *.clinic.vn}) without truncating schemes on {@code ':'}.
 */
public final class WidgetOriginUtil {

    private WidgetOriginUtil() {
        // Utility class
    }

    /**
     * Strictly normalizes a host origin to lowercase {@code scheme://host[:nonDefaultPort]}.
     * Rejects wildcards, paths (other than empty or {@code "/"}), queries, fragments, credentials,
     * opaque origins, and plain {@code http://} for non-localhost hosts.
     *
     * @param rawOrigin raw origin string
     * @return canonical origin string, or {@code null} if invalid
     */
    public static String normalizeStrictOrigin(String rawOrigin) {
        if (rawOrigin == null) {
            return null;
        }
        String trimmed = rawOrigin.trim();
        if (trimmed.isEmpty() || trimmed.contains("*") || trimmed.contains("?") || trimmed.contains("#")) {
            return null;
        }

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (Exception ex) {
            return null;
        }

        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : null;
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            return null;
        }

        if (uri.getRawUserInfo() != null) {
            return null;
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            return null;
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return null;
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return null;
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("null".equals(lowerHost)) {
            return null;
        }

        if ("http".equals(scheme) && !isLocalhostHost(lowerHost)) {
            return null;
        }

        int port = uri.getPort();
        if (port == 0 || port < -1 || port > 65535) {
            return null;
        }
        boolean isDefaultPort = ("https".equals(scheme) && port == 443)
                || ("http".equals(scheme) && port == 80);

        return (port == -1 || isDefaultPort)
                ? scheme + "://" + lowerHost
                : scheme + "://" + lowerHost + ":" + port;
    }

    /**
     * Extracts a canonical origin ({@code scheme://host[:port]}) from an HTTP {@code Origin},
     * {@code Referer}, or {@code originDomain} URL (tolerating a path/query in {@code Referer}).
     */
    public static String extractCanonicalOrigin(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.trim();
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : null;
            String host = uri.getHost();
            if (("https".equals(scheme) || "http".equals(scheme)) && host != null && !host.isBlank()) {
                int port = uri.getPort();
                boolean isDefaultPort = ("https".equals(scheme) && port == 443)
                        || ("http".equals(scheme) && port == 80);
                String lowerHost = host.toLowerCase(Locale.ROOT);
                return (port == -1 || isDefaultPort)
                        ? scheme + "://" + lowerHost
                        : scheme + "://" + lowerHost + ":" + port;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Projects a stored {@code central__allowed_domains.domain_name} entry into a valid CSP
     * {@code frame-ancestors} origin (e.g. {@code https://clinic.vn}, {@code http://localhost:3000}).
     * Returns {@code null} for wildcards or unparseable entries so CSP stays fail-closed.
     */
    public static String toCspOrigin(String storedDomainName) {
        if (storedDomainName == null || storedDomainName.isBlank()) {
            return null;
        }
        String trimmed = storedDomainName.trim();
        if (trimmed.contains("*")) {
            return null;
        }
        if (trimmed.contains("://")) {
            return normalizeStrictOrigin(trimmed);
        }
        // Legacy bare host[:port] entries (e.g. "localhost:3000" or "booking.shop-b.internal")
        String hostOnly = trimmed.contains(":") ? trimmed.substring(0, trimmed.indexOf(':')) : trimmed;
        String defaultScheme = isLocalhostHost(hostOnly.toLowerCase(Locale.ROOT)) ? "http" : "https";
        return normalizeStrictOrigin(defaultScheme + "://" + trimmed);
    }

    /**
     * Checks whether a candidate origin or hostname matches any entry in {@code allowedDomains}.
     * Supports both full origins ({@code https://clinic.vn[:port]}) and legacy host/wildcard entries.
     */
    public static boolean isDomainWhitelisted(String candidate, List<?> allowedDomains) {
        if (candidate == null || candidate.isBlank() || allowedDomains == null || allowedDomains.isEmpty()) {
            return false;
        }

        String candidateOrigin = extractCanonicalOrigin(candidate);
        String candidateHostPort = extractHostAndPort(candidate);
        String candidateHost = stripPort(candidateHostPort);
        if (candidateHost == null || candidateHost.isBlank()) {
            return false;
        }

        for (Object entry : allowedDomains) {
            if (entry == null) {
                continue;
            }
            String domainName;
            if (entry instanceof CentralAllowedDomain cad) {
                domainName = cad.getDomainName();
            } else if (entry instanceof String str) {
                domainName = str;
            } else {
                domainName = entry.toString();
            }
            if (domainName == null || domainName.isBlank()) {
                continue;
            }
            if (matchesSingleEntry(candidateOrigin, candidateHostPort, candidateHost, domainName.trim())) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesSingleEntry(
            String candidateOrigin,
            String candidateHostPort,
            String candidateHost,
            String allowedEntry
    ) {
        String allowedLower = allowedEntry.toLowerCase(Locale.ROOT);
        if ("*".equals(allowedLower)) {
            return true;
        }

        // Full-origin whitelist entry (e.g. https://clinic.vn or https://app.clinic.vn:8443 or http://localhost:3000)
        if (allowedLower.contains("://")) {
            String normalizedAllowedOrigin = extractCanonicalOrigin(allowedLower);
            if (normalizedAllowedOrigin == null) {
                return false;
            }
            if (candidateOrigin != null) {
                return normalizedAllowedOrigin.equals(candidateOrigin);
            }
            // Legacy caller passed a bare host without scheme: compare host[:port]
            String allowedHostPort = extractHostAndPort(normalizedAllowedOrigin);
            String allowedHost = stripPort(allowedHostPort);
            return allowedHostPort != null
                    && (allowedHostPort.equals(candidateHostPort)
                    || (!allowedHostPort.contains(":") && allowedHost.equals(candidateHost)));
        }

        // Legacy bare hostname / host:port / wildcard subdomain entry
        String allowedHostPort = extractHostAndPort(allowedLower);
        String allowedHost = stripPort(allowedHostPort);
        if (allowedHost == null || allowedHost.isBlank()) {
            return false;
        }

        if (allowedHost.startsWith("*.")) {
            String baseDomain = allowedHost.substring(2);
            return candidateHost.endsWith("." + baseDomain) && candidateHost.length() > baseDomain.length() + 1;
        }

        if (allowedHostPort.equals(candidateHostPort)) {
            return true;
        }
        return allowedHost.equals(candidateHost);
    }

    private static String extractHostAndPort(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.contains("://")) {
            try {
                URI uri = new URI(trimmed);
                String host = uri.getHost();
                if (host != null && !host.isBlank()) {
                    int port = uri.getPort();
                    String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
                    boolean isDefaultPort = ("https".equals(scheme) && port == 443)
                            || ("http".equals(scheme) && port == 80);
                    return (port == -1 || isDefaultPort)
                            ? host.toLowerCase(Locale.ROOT)
                            : host.toLowerCase(Locale.ROOT) + ":" + port;
                }
            } catch (Exception ignored) {
            }
            trimmed = trimmed.substring(trimmed.indexOf("://") + 3);
        }
        int slashIdx = trimmed.indexOf('/');
        if (slashIdx >= 0) {
            trimmed = trimmed.substring(0, slashIdx);
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String stripPort(String hostAndPort) {
        if (hostAndPort == null || hostAndPort.isBlank()) {
            return null;
        }
        int colonIdx = hostAndPort.indexOf(':');
        return colonIdx >= 0 ? hostAndPort.substring(0, colonIdx) : hostAndPort;
    }

    public static boolean isLocalhostHost(String host) {
        if (host == null) {
            return false;
        }
        String lower = host.trim().toLowerCase(Locale.ROOT);
        return "localhost".equals(lower) || "127.0.0.1".equals(lower) || "[::1]".equals(lower);
    }
}
