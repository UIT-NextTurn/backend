package com.nextturn.infrastructure.security.keycloak;

import com.nextturn.exception.admin.AdminErrorCode;
import com.nextturn.exception.admin.AdminException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdpDiscoveryUrlValidatorTest {

    private static IdpDiscoveryUrlValidator validatorResolvingTo(String... ips) {
        return new IdpDiscoveryUrlValidator(host -> {
            InetAddress[] addresses = new InetAddress[ips.length];
            for (int i = 0; i < ips.length; i++) {
                addresses[i] = InetAddress.getByName(ips[i]);
            }
            return addresses;
        });
    }

    @Test
    @DisplayName("Should accept valid HTTPS public discovery URL on default port or port 443")
    void shouldAcceptValidPublicHttpsUrl() {
        IdpDiscoveryUrlValidator validator = validatorResolvingTo("142.250.190.46");

        String resultDefaultPort = validator.validate("  https://accounts.google.com/.well-known/openid-configuration  ");
        String resultExplicit443 = validator.validate("https://login.microsoftonline.com:443/common/v2.0/.well-known/openid-configuration");

        assertThat(resultDefaultPort).isEqualTo("https://accounts.google.com/.well-known/openid-configuration");
        assertThat(resultExplicit443).isEqualTo("https://login.microsoftonline.com:443/common/v2.0/.well-known/openid-configuration");
    }

    @Test
    @DisplayName("Should return null from validateIfPresent when URL is null or blank")
    void shouldAllowNullOrBlankInValidateIfPresent() {
        IdpDiscoveryUrlValidator validator = validatorResolvingTo("1.1.1.1");

        assertThat(validator.validateIfPresent(null)).isNull();
        assertThat(validator.validateIfPresent("   ")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://nextturn-backend:8080/api/v1/health",
            "http://accounts.google.com/.well-known/openid-configuration",
            "https://accounts.google.com:8443/.well-known/openid-configuration",
            "https://user:pass@accounts.google.com/.well-known/openid-configuration",
            "https://127.0.0.1/.well-known/openid-configuration",
            "https://169.254.169.254/latest/meta-data/",
            "https://10.0.0.5/.well-known/openid-configuration",
            "https://192.168.1.10/.well-known/openid-configuration",
            "https://[::1]/.well-known/openid-configuration",
            "https://nextturn-backend/.well-known/openid-configuration",
            "https://localhost/.well-known/openid-configuration",
            "https://keycloak.internal/.well-known/openid-configuration",
            "https://api.svc.cluster.local/.well-known/openid-configuration",
            "https://host.docker.internal/.well-known/openid-configuration",
            "https://example-target-domain.invalid/.well-known/openid-configuration",
            "ftp://accounts.google.com/.well-known/openid-configuration",
            "not a url"
    })
    @DisplayName("Should reject non-HTTPS, non-443, userinfo, IP literal, and internal hostnames with HTTP 400")
    void shouldRejectDisallowedDiscoveryUrls(String candidate) {
        IdpDiscoveryUrlValidator validator = validatorResolvingTo("142.250.190.46");

        assertThatThrownBy(() -> validator.validate(candidate))
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> {
                    AdminException adminEx = (AdminException) ex;
                    assertThat(adminEx.getCode()).isEqualTo(AdminErrorCode.IDP_DISCOVERY_URL_INVALID.code());
                    assertThat(adminEx.getHttpStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "127.0.0.1",
            "10.0.0.1",
            "172.16.0.1",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "0.0.0.0",
            "224.0.0.1",
            "::1",
            "fe80::1",
            "fc00::1",
            "ff02::1"
    })
    @DisplayName("Should reject public-looking hostname when DNS resolves to any non-global IP")
    void shouldRejectHostResolvingToNonGlobalIp(String resolvedIp) {
        IdpDiscoveryUrlValidator validator = validatorResolvingTo("142.250.190.46", resolvedIp);

        assertThatThrownBy(() -> validator.validate("https://idp.evil-rebind.com/.well-known/openid-configuration"))
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> {
                    AdminException adminEx = (AdminException) ex;
                    assertThat(adminEx.getCode()).isEqualTo(AdminErrorCode.IDP_DISCOVERY_URL_INVALID.code());
                    assertThat(adminEx.getHttpStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                });
    }

    @Test
    @DisplayName("Should reject IPv4-mapped IPv6 address wrapping loopback or private IPv4")
    void shouldRejectIpv4MappedPrivateIpv6() throws Exception {
        byte[] mappedLoopback = new byte[]{
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                (byte) 0xFF, (byte) 0xFF,
                127, 0, 0, 1
        };
        InetAddress addr = InetAddress.getByAddress("rebind.example.com", mappedLoopback);
        assertThat(IdpDiscoveryUrlValidator.isDisallowedAddress(addr)).isTrue();
    }

    @Test
    @DisplayName("Should reject hostname when DNS resolution fails")
    void shouldRejectUnresolvableHost() {
        IdpDiscoveryUrlValidator validator = new IdpDiscoveryUrlValidator(host -> {
            throw new UnknownHostException(host);
        });

        assertThatThrownBy(() -> validator.validate("https://nonexistent.clinic.vn/.well-known/openid-configuration"))
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> assertThat(((AdminException) ex).getCode())
                        .isEqualTo(AdminErrorCode.IDP_DISCOVERY_URL_INVALID.code()));
    }
}
