package com.nextturn.controller.staff;

import com.nextturn.config.CorsConfig;
import com.nextturn.config.ScalarConfig;
import com.nextturn.dto.staff.PublicSpecialistAvailabilityResponse;
import com.nextturn.dto.staff.PublicSpecialistResponse;
import com.nextturn.exception.GlobalExceptionHandler;
import com.nextturn.infrastructure.multitenancy.TenantContextFilter;
import com.nextturn.infrastructure.security.TestSecurityConfig;
import com.nextturn.infrastructure.security.config.SecurityConfig;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtGrantedAuthoritiesConverter;
import com.nextturn.infrastructure.security.principal.CurrentUserArgumentResolver;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.service.staff.PublicSpecialistQueryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(PublicSpecialistController.class)
@Import({
        ScalarConfig.class,
        SecurityConfig.class,
        TestSecurityConfig.class,
        CorsConfig.class,
        TenantContextFilter.class,
        KeycloakJwtAuthenticationConverter.class,
        KeycloakJwtGrantedAuthoritiesConverter.class,
        CurrentUserArgumentResolver.class,
        SecurityContextHelper.class,
        GlobalExceptionHandler.class
})
class PublicSpecialistControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PublicSpecialistQueryService publicSpecialistQueryService;

    @Test
    @DisplayName("GET /api/v1/public/specialists: returns eligible specialists with display-safe fields only")
    void shouldReturnEligibleSpecialists() throws Exception {
        LocalDate date = LocalDate.now().plusDays(2);
        PublicSpecialistResponse specialist = PublicSpecialistResponse.builder()
                .id("stf-spec-1")
                .staffCode("STAFF-0007")
                .fullName("BS. Nguyễn Thị Lan")
                .build();
        when(publicSpecialistQueryService.listEligibleSpecialists("srv-1", date))
                .thenReturn(List.of(specialist));

        mockMvc.perform(get("/api/v1/public/specialists")
                        .header("X-Tenant-Code", "tenant-alpha")
                        .param("serviceId", "srv-1")
                        .param("date", date.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.data[0].id").value("stf-spec-1"))
                .andExpect(jsonPath("$.data[0].staffCode").value("STAFF-0007"))
                .andExpect(jsonPath("$.data[0].fullName").value("BS. Nguyễn Thị Lan"))
                .andExpect(jsonPath("$.data[0].phone").doesNotExist())
                .andExpect(jsonPath("$.data[0].phoneNumber").doesNotExist())
                .andExpect(jsonPath("$.data[0].email").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/public/specialists: returns an empty list when selection is disabled")
    void shouldReturnEmptyListWhenDisabled() throws Exception {
        LocalDate date = LocalDate.now().plusDays(2);
        when(publicSpecialistQueryService.listEligibleSpecialists("srv-1", date))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/v1/public/specialists")
                        .param("tenantCode", "tenant-alpha")
                        .param("serviceId", "srv-1")
                        .param("date", date.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    @DisplayName("GET /api/v1/public/specialists/availability: returns eligible specialists with sorted availableDates and no PII")
    void shouldReturnEligibleSpecialistsInRange() throws Exception {
        LocalDate from = LocalDate.of(2026, 12, 11);
        LocalDate to = LocalDate.of(2026, 12, 16);
        PublicSpecialistAvailabilityResponse specialist = PublicSpecialistAvailabilityResponse.builder()
                .id("stf-spec-1")
                .staffCode("STAFF-0007")
                .fullName("BS. Nguyễn Thị Lan")
                .availableDates(List.of(LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 13)))
                .build();
        when(publicSpecialistQueryService.listEligibleSpecialistsInRange("srv-1", from, to))
                .thenReturn(List.of(specialist));

        mockMvc.perform(get("/api/v1/public/specialists/availability")
                        .header("X-Tenant-Code", "tenant-alpha")
                        .param("serviceId", "srv-1")
                        .param("fromDate", "2026-12-11")
                        .param("toDate", "2026-12-16"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.data[0].id").value("stf-spec-1"))
                .andExpect(jsonPath("$.data[0].staffCode").value("STAFF-0007"))
                .andExpect(jsonPath("$.data[0].fullName").value("BS. Nguyễn Thị Lan"))
                .andExpect(jsonPath("$.data[0].availableDates[0]").value("2026-12-11"))
                .andExpect(jsonPath("$.data[0].availableDates[1]").value("2026-12-13"))
                .andExpect(jsonPath("$.data[0].phone").doesNotExist())
                .andExpect(jsonPath("$.data[0].phoneNumber").doesNotExist())
                .andExpect(jsonPath("$.data[0].email").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/public/specialists/availability: returns empty list when selection is disabled")
    void shouldReturnEmptyListInRangeWhenDisabled() throws Exception {
        LocalDate from = LocalDate.of(2026, 12, 11);
        LocalDate to = LocalDate.of(2026, 12, 16);
        when(publicSpecialistQueryService.listEligibleSpecialistsInRange("srv-1", from, to))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/v1/public/specialists/availability")
                        .param("tenantCode", "tenant-alpha")
                        .param("serviceId", "srv-1")
                        .param("fromDate", "2026-12-11")
                        .param("toDate", "2026-12-16"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());
    }
}
