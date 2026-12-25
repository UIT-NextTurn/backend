package com.nextturn.infrastructure.security.keycloak;

import com.nextturn.exception.admin.AdminErrorCode;
import com.nextturn.exception.admin.AdminException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Hashtable;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates corporate email domains and verifies DNS TXT ownership before a tenant
 * can register a domain on a Keycloak Organization.
 */
@Component
public class IdpDomainVerificationService {

    public static final String TXT_RECORD_PREFIX = "_nextturn-verification.";
    public static final String TOKEN_PREFIX = "nextturn-domain-verification=";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private static final Pattern EMAIL_DOMAIN_PATTERN = Pattern.compile(
            "^(?=.{3,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$"
    );

    private static final List<String> DISALLOWED_DOMAIN_SUFFIXES = List.of(
            ".localhost",
            ".local",
            ".localdomain",
            ".internal",
            ".invalid",
            ".test",
            ".example",
            ".home.arpa",
            ".lan",
            ".corp",
            ".intranet",
            ".svc",
            ".cluster.local",
            ".docker"
    );

    private static final Set<String> SHARED_PUBLIC_EMAIL_DOMAINS = Set.of(
            "gmail.com",
            "googlemail.com",
            "outlook.com",
            "hotmail.com",
            "live.com",
            "msn.com",
            "yahoo.com",
            "yahoo.co.uk",
            "yahoo.com.vn",
            "ymail.com",
            "rocketmail.com",
            "icloud.com",
            "me.com",
            "mac.com",
            "proton.me",
            "protonmail.com",
            "pm.me",
            "aol.com",
            "zoho.com",
            "zohomail.com",
            "mail.com",
            "gmx.com",
            "gmx.net",
            "yandex.com",
            "yandex.ru",
            "fastmail.com",
            "tutanota.com",
            "tuta.io",
            "hey.com",
            "qq.com",
            "163.com",
            "126.com",
            "naver.com",
            "daum.net"
    );

    private static final Set<String> DEFAULT_PLATFORM_DOMAINS = Set.of(
            "nextturn.com",
            "nextturn.vn",
            "nextturn.io",
            "nextturn.local"
    );

    @FunctionalInterface
    public interface DnsTxtResolver {
        List<String> resolveTxtRecords(String hostname);
    }

    private final DnsTxtResolver dnsTxtResolver;
    private final Set<String> platformDomains;

    @Autowired
    public IdpDomainVerificationService(
            @Value("${app.mail.from:no-reply@nextturn.com}") String platformMailFrom
    ) {
        this(IdpDomainVerificationService::lookupDnsTxtRecords, buildPlatformDomains(platformMailFrom));
    }

    public IdpDomainVerificationService() {
        this(IdpDomainVerificationService::lookupDnsTxtRecords, DEFAULT_PLATFORM_DOMAINS);
    }

    public IdpDomainVerificationService(DnsTxtResolver dnsTxtResolver) {
        this(dnsTxtResolver, DEFAULT_PLATFORM_DOMAINS);
    }

    public IdpDomainVerificationService(DnsTxtResolver dnsTxtResolver, Set<String> platformDomains) {
        this.dnsTxtResolver = dnsTxtResolver != null ? dnsTxtResolver : IdpDomainVerificationService::lookupDnsTxtRecords;
        this.platformDomains = platformDomains != null ? Set.copyOf(platformDomains) : DEFAULT_PLATFORM_DOMAINS;
    }

    /**
     * Normalizes and validates an email domain, rejecting malformed domains, reserved TLDs,
     * shared public email providers, and platform-owned domains.
     *
     * @param rawDomain email domain supplied by tenant admin
     * @return normalized lowercase domain
     */
    public String normalizeAndValidateDomain(String rawDomain) {
        if (rawDomain == null || rawDomain.isBlank()) {
            throw invalidDomain("Email domain is required");
        }

        String normalized = rawDomain.trim().toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }

        if (normalized.contains("@") || normalized.contains(" ")) {
            throw invalidDomain("Email domain must be a valid domain name without '@' or whitespace");
        }

        if (!EMAIL_DOMAIN_PATTERN.matcher(normalized).matches()) {
            throw invalidDomain("Email domain [" + normalized + "] is not a valid domain name");
        }

        for (String suffix : DISALLOWED_DOMAIN_SUFFIXES) {
            if (normalized.endsWith(suffix)) {
                throw invalidDomain("Email domain [" + normalized + "] uses a reserved or internal suffix");
            }
        }

        if (isSharedPublicDomain(normalized)) {
            throw invalidDomain("Shared public email domain [" + normalized + "] cannot be linked to a tenant IdP");
        }

        if (isPlatformDomain(normalized)) {
            throw invalidDomain("Platform domain [" + normalized + "] cannot be claimed by a tenant");
        }

        return normalized;
    }

    /**
     * Generates a cryptographically random DNS TXT verification challenge value.
     */
    public String generateVerificationToken() {
        byte[] bytes = new byte[24];
        SECURE_RANDOM.nextBytes(bytes);
        return TOKEN_PREFIX + HexFormat.of().formatHex(bytes);
    }

    /**
     * Returns the recommended DNS TXT record hostname for publishing the verification token.
     */
    public String buildTxtRecordHost(String normalizedDomain) {
        return TXT_RECORD_PREFIX + normalizedDomain;
    }

    /**
     * Checks whether the expected verification token is published as a DNS TXT record
     * on either {@code _nextturn-verification.<domain>} or {@code <domain>}.
     */
    public boolean verifyDnsTxtOwnership(String normalizedDomain, String expectedToken) {
        if (normalizedDomain == null || normalizedDomain.isBlank()
                || expectedToken == null || expectedToken.isBlank()) {
            return false;
        }

        if (containsToken(dnsTxtResolver.resolveTxtRecords(buildTxtRecordHost(normalizedDomain)), expectedToken)) {
            return true;
        }
        return containsToken(dnsTxtResolver.resolveTxtRecords(normalizedDomain), expectedToken);
    }

    private boolean containsToken(List<String> txtRecords, String expectedToken) {
        if (txtRecords == null || txtRecords.isEmpty()) {
            return false;
        }
        for (String record : txtRecords) {
            if (record == null) {
                continue;
            }
            String cleaned = stripQuotes(record).trim();
            if (expectedToken.equals(cleaned)) {
                return true;
            }
        }
        return false;
    }

    private static String stripQuotes(String raw) {
        String trimmed = raw.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1).replace("\" \"", "");
        }
        return trimmed;
    }

    private boolean isSharedPublicDomain(String domain) {
        for (String publicDomain : SHARED_PUBLIC_EMAIL_DOMAINS) {
            if (domain.equals(publicDomain) || domain.endsWith("." + publicDomain)) {
                return true;
            }
        }
        return false;
    }

    private boolean isPlatformDomain(String domain) {
        for (String platformDomain : platformDomains) {
            if (domain.equals(platformDomain) || domain.endsWith("." + platformDomain)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> buildPlatformDomains(String platformMailFrom) {
        Set<String> domains = new LinkedHashSet<>(DEFAULT_PLATFORM_DOMAINS);
        if (platformMailFrom != null && platformMailFrom.contains("@")) {
            String mailDomain = platformMailFrom.substring(platformMailFrom.lastIndexOf('@') + 1)
                    .trim()
                    .toLowerCase(Locale.ROOT);
            if (!mailDomain.isBlank()) {
                domains.add(mailDomain);
            }
        }
        return Set.copyOf(domains);
    }

    private static List<String> lookupDnsTxtRecords(String hostname) {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.dns.DnsContextFactory");
        env.put("com.sun.jndi.dns.timeout.initial", "2000");
        env.put("com.sun.jndi.dns.timeout.retries", "1");

        DirContext ctx = null;
        try {
            ctx = new InitialDirContext(env);
            Attributes attrs = ctx.getAttributes(hostname, new String[]{"TXT"});
            Attribute txtAttr = attrs.get("TXT");
            if (txtAttr == null) {
                return List.of();
            }
            List<String> results = new ArrayList<>();
            NamingEnumeration<?> all = txtAttr.getAll();
            while (all.hasMore()) {
                Object value = all.next();
                if (value != null) {
                    results.add(value.toString());
                }
            }
            return results;
        } catch (NamingException ex) {
            return List.of();
        } finally {
            if (ctx != null) {
                try {
                    ctx.close();
                } catch (NamingException ignored) {
                }
            }
        }
    }

    private AdminException invalidDomain(String detail) {
        return new AdminException(AdminErrorCode.IDP_DOMAIN_INVALID, detail);
    }
}
