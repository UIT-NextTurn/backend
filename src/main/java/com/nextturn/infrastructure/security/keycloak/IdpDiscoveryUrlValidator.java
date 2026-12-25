package com.nextturn.infrastructure.security.keycloak;

import com.nextturn.exception.admin.AdminErrorCode;
import com.nextturn.exception.admin.AdminException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Validates external Identity Provider discovery URLs to prevent SSRF from Keycloak
 * into internal Docker/Kubernetes services, loopback interfaces, link-local metadata
 * endpoints, or private RFC1918 networks.
 */
@Component
public class IdpDiscoveryUrlValidator {

    private static final Pattern IPV4_LITERAL_PATTERN = Pattern.compile(
            "^(\\d{1,3}\\.){3}\\d{1,3}$"
    );

    private static final Pattern NUMERIC_OR_HEX_LABEL_PATTERN = Pattern.compile(
            "^(?:0x[0-9a-f]+|0[0-7]+|\\d+)$"
    );

    private static final Pattern VALID_HOSTNAME_PATTERN = Pattern.compile(
            "^(?=.{3,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$"
    );

    private static final List<String> DISALLOWED_HOST_SUFFIXES = List.of(
            ".localhost",
            ".local",
            ".localdomain",
            ".internal",
            ".home.arpa",
            ".lan",
            ".corp",
            ".intranet",
            ".svc",
            ".cluster.local",
            ".docker",
            ".invalid"
    );

    @FunctionalInterface
    public interface DnsResolver {
        InetAddress[] resolveAll(String host) throws UnknownHostException;
    }

    private final DnsResolver dnsResolver;

    @Autowired
    public IdpDiscoveryUrlValidator() {
        this(InetAddress::getAllByName);
    }

    public IdpDiscoveryUrlValidator(DnsResolver dnsResolver) {
        this.dnsResolver = dnsResolver != null ? dnsResolver : InetAddress::getAllByName;
    }

    /**
     * Validates an optional discovery URL if present (non-null and non-blank).
     *
     * @param rawDiscoveryUrl discovery URL supplied by tenant admin
     * @return trimmed valid HTTPS URL, or {@code null} if {@code rawDiscoveryUrl} is null or blank
     */
    public String validateIfPresent(String rawDiscoveryUrl) {
        if (rawDiscoveryUrl == null || rawDiscoveryUrl.isBlank()) {
            return null;
        }
        return validate(rawDiscoveryUrl);
    }

    /**
     * Validates a required discovery URL, enforcing HTTPS on port 443, public FQDN syntax,
     * no userinfo, no literal IP addresses, and globally routable DNS resolution.
     *
     * @param rawDiscoveryUrl discovery URL to validate
     * @return trimmed valid HTTPS URL
     */
    public String validate(String rawDiscoveryUrl) {
        if (rawDiscoveryUrl == null || rawDiscoveryUrl.isBlank()) {
            throw invalidUrl("Discovery URL must not be blank");
        }

        String trimmed = rawDiscoveryUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw invalidUrl("Discovery URL is malformed");
        }

        if (!uri.isAbsolute() || uri.isOpaque()) {
            throw invalidUrl("Discovery URL must be an absolute HTTPS URL");
        }

        String scheme = uri.getScheme();
        if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
            throw invalidUrl("Discovery URL must use the https:// scheme");
        }

        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw invalidUrl("Discovery URL must not contain userinfo credentials");
        }

        String rawAuthority = uri.getRawAuthority();
        if (rawAuthority != null && rawAuthority.contains("@")) {
            throw invalidUrl("Discovery URL must not contain userinfo credentials");
        }

        int port = uri.getPort();
        if (port != -1 && port != 443) {
            throw invalidUrl("Discovery URL must use standard HTTPS port 443");
        }

        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw invalidUrl("Discovery URL must contain a valid public hostname");
        }

        String host = normalizeHost(rawHost);
        validateHostnameSyntax(host);
        validateResolvedAddresses(host);

        return trimmed;
    }

    private String normalizeHost(String rawHost) {
        String lower = rawHost.trim().toLowerCase(Locale.ROOT);
        while (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        return lower;
    }

    private void validateHostnameSyntax(String host) {
        if (host.isEmpty()) {
            throw invalidUrl("Discovery URL must contain a valid public hostname");
        }

        if (host.contains(":") || host.startsWith("[") || host.endsWith("]")) {
            throw invalidUrl("Discovery URL must not use a literal IPv6 address");
        }

        if (IPV4_LITERAL_PATTERN.matcher(host).matches() || isNumericIpEncoding(host)) {
            throw invalidUrl("Discovery URL must not use a literal IP address");
        }

        if ("localhost".equals(host) || !host.contains(".")) {
            throw invalidUrl("Discovery URL must use a public fully-qualified domain name");
        }

        for (String suffix : DISALLOWED_HOST_SUFFIXES) {
            if (host.endsWith(suffix)) {
                throw invalidUrl("Discovery URL hostname [" + host + "] targets a disallowed internal or reserved domain");
            }
        }

        if (!VALID_HOSTNAME_PATTERN.matcher(host).matches()) {
            throw invalidUrl("Discovery URL hostname [" + host + "] is not a valid public domain name");
        }
    }

    private boolean isNumericIpEncoding(String host) {
        String[] labels = host.split("\\.");
        for (String label : labels) {
            if (!NUMERIC_OR_HEX_LABEL_PATTERN.matcher(label).matches()) {
                return false;
            }
        }
        return labels.length > 0;
    }

    private void validateResolvedAddresses(String host) {
        InetAddress[] addresses;
        try {
            addresses = dnsResolver.resolveAll(host);
        } catch (UnknownHostException ex) {
            throw invalidUrl("Discovery URL host [" + host + "] could not be resolved via DNS");
        }

        if (addresses == null || addresses.length == 0) {
            throw invalidUrl("Discovery URL host [" + host + "] did not resolve to any IP address");
        }

        for (InetAddress address : addresses) {
            if (address == null || isDisallowedAddress(address)) {
                throw invalidUrl("Discovery URL host [" + host + "] resolves to a non-public or restricted IP address");
            }
        }
    }

    static boolean isDisallowedAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }

        byte[] raw = address.getAddress();
        if (address instanceof Inet4Address && raw.length == 4) {
            return isNonGlobalIpv4(raw);
        }

        if (address instanceof Inet6Address && raw.length == 16) {
            return isNonGlobalIpv6(raw);
        }

        return true;
    }

    private static boolean isNonGlobalIpv4(byte[] bytes) {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        int b2 = bytes[2] & 0xFF;

        // 0.0.0.0/8 (This network / unspecified)
        if (b0 == 0) {
            return true;
        }
        // 10.0.0.0/8 (RFC 1918)
        if (b0 == 10) {
            return true;
        }
        // 100.64.0.0/10 (RFC 6598 Shared Address Space / CGNAT)
        if (b0 == 100 && (b1 >= 64 && b1 <= 127)) {
            return true;
        }
        // 127.0.0.0/8 (Loopback)
        if (b0 == 127) {
            return true;
        }
        // 169.254.0.0/16 (Link-local / cloud metadata)
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 172.16.0.0/12 (RFC 1918)
        if (b0 == 172 && (b1 >= 16 && b1 <= 31)) {
            return true;
        }
        // 192.0.0.0/24 (IETF Protocol Assignments)
        if (b0 == 192 && b1 == 0 && b2 == 0) {
            return true;
        }
        // 192.168.0.0/16 (RFC 1918)
        if (b0 == 192 && b1 == 168) {
            return true;
        }
        // 198.18.0.0/15 (Benchmarking)
        if (b0 == 198 && (b1 == 18 || b1 == 19)) {
            return true;
        }
        // 224.0.0.0/4 (Multicast) and 240.0.0.0/4 (Reserved / Broadcast)
        return b0 >= 224;
    }

    private static boolean isNonGlobalIpv6(byte[] bytes) {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;

        // Unique Local Addresses fc00::/7
        if ((b0 & 0xFE) == 0xFC) {
            return true;
        }

        // Link-local fe80::/10 and site-local fec0::/10
        if (b0 == 0xFE && (b1 & 0xC0) == 0x80) {
            return true;
        }
        if (b0 == 0xFE && (b1 & 0xC0) == 0xC0) {
            return true;
        }

        // Multicast ff00::/8
        if (b0 == 0xFF) {
            return true;
        }

        // Check IPv4-mapped IPv6 ::ffff:0:0/96
        boolean firstTenZero = true;
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                firstTenZero = false;
                break;
            }
        }
        if (firstTenZero && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
            byte[] ipv4 = new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
            return isNonGlobalIpv4(ipv4);
        }

        // IPv4-compatible IPv6 ::/96 (includes :: and ::1)
        if (firstTenZero && bytes[10] == 0 && bytes[11] == 0) {
            return true;
        }

        // Discard-Only 100::/64
        if (b0 == 0x01 && b1 == 0x00 && bytes[2] == 0 && bytes[3] == 0
                && bytes[4] == 0 && bytes[5] == 0 && bytes[6] == 0 && bytes[7] == 0) {
            return true;
        }

        // NAT64 well-known prefix 64:ff9b::/96
        if (b0 == 0x00 && b1 == 0x64 && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B
                && bytes[4] == 0 && bytes[5] == 0 && bytes[6] == 0 && bytes[7] == 0
                && bytes[8] == 0 && bytes[9] == 0 && bytes[10] == 0 && bytes[11] == 0) {
            return true;
        }

        return false;
    }

    private AdminException invalidUrl(String detail) {
        return new AdminException(AdminErrorCode.IDP_DISCOVERY_URL_INVALID, detail);
    }
}
