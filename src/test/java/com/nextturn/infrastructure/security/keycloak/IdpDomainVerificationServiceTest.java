package com.nextturn.infrastructure.security.keycloak;

import com.nextturn.exception.admin.AdminErrorCode;
import com.nextturn.exception.admin.AdminException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdpDomainVerificationServiceTest {

    @Test
    @DisplayName("Should normalize valid corporate email domain")
    void shouldAcceptValidCorporateDomain() {
        IdpDomainVerificationService service = new IdpDomainVerificationService(host -> List.of());

        assertThat(service.normalizeAndValidateDomain("  Clinic-Saigon.VN  ")).isEqualTo("clinic-saigon.vn");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "gmail.com",
            "sub.gmail.com",
            "outlook.com",
            "hotmail.com",
            "yahoo.com",
            "icloud.com",
            "proton.me",
            "nextturn.com",
            "staff.nextturn.com",
            "nextturn.vn",
            "example-target-domain.invalid",
            "clinic.local",
            "service.internal",
            "localhost",
            "@clinic.vn",
            "bad domain.vn",
            ""
    })
    @DisplayName("Should reject shared public providers, platform domains, reserved TLDs, and malformed domains")
    void shouldRejectDisallowedDomains(String candidate) {
        IdpDomainVerificationService service = new IdpDomainVerificationService(host -> List.of());

        assertThatThrownBy(() -> service.normalizeAndValidateDomain(candidate))
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> {
                    AdminException adminEx = (AdminException) ex;
                    assertThat(adminEx.getCode()).isEqualTo(AdminErrorCode.IDP_DOMAIN_INVALID.code());
                    assertThat(adminEx.getHttpStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                });
    }

    @Test
    @DisplayName("Should verify DNS TXT record on _nextturn-verification subdomain or apex domain")
    void shouldVerifyDnsTxtRecord() {
        String token = "nextturn-domain-verification=abcdef123456";
        Map<String, List<String>> records = Map.of(
                "_nextturn-verification.clinic.vn", List.of("\"" + token + "\""),
                "hospital.vn", List.of("v=spf1 include:_spf.google.com ~all", token)
        );
        IdpDomainVerificationService service = new IdpDomainVerificationService(
                host -> records.getOrDefault(host, List.of())
        );

        assertThat(service.verifyDnsTxtOwnership("clinic.vn", token)).isTrue();
        assertThat(service.verifyDnsTxtOwnership("hospital.vn", token)).isTrue();
        assertThat(service.verifyDnsTxtOwnership("clinic.vn", "nextturn-domain-verification=wrong")).isFalse();
        assertThat(service.verifyDnsTxtOwnership("unverified.vn", token)).isFalse();
    }

    @Test
    @DisplayName("Should generate unique DNS TXT verification tokens with expected prefix")
    void shouldGenerateUniqueTokens() {
        IdpDomainVerificationService service = new IdpDomainVerificationService(host -> List.of());

        String first = service.generateVerificationToken();
        String second = service.generateVerificationToken();

        assertThat(first).startsWith(IdpDomainVerificationService.TOKEN_PREFIX);
        assertThat(second).startsWith(IdpDomainVerificationService.TOKEN_PREFIX);
        assertThat(first).isNotEqualTo(second);
    }
}
