package com.nextturn.controller.appointment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.config.CorsConfig;
import com.nextturn.config.RestClientConfig;
import com.nextturn.config.ScalarConfig;
import com.nextturn.dto.appointment.AppointmentResponse;
import com.nextturn.dto.appointment.CreateAppointmentRequest;
import com.nextturn.enums.AppointmentStatus;
import com.nextturn.exception.GlobalExceptionHandler;
import com.nextturn.exception.appointment.AppointmentErrorCode;
import com.nextturn.exception.appointment.AppointmentException;
import com.nextturn.infrastructure.multitenancy.TenantContextFilter;
import com.nextturn.infrastructure.security.TestSecurityConfig;
import com.nextturn.infrastructure.security.config.SecurityConfig;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtGrantedAuthoritiesConverter;
import com.nextturn.infrastructure.security.principal.CurrentUserArgumentResolver;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.service.appointment.TenantAppointmentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = TenantAppointmentController.class)
@EnableMethodSecurity(prePostEnabled = true)
@Import({
        ScalarConfig.class,
        RestClientConfig.class,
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
class TenantAppointmentControllerTest {

    private static final String TENANT_CODE = "clinic-alpha";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private KeycloakJwtAuthenticationConverter authenticationConverter;

    @MockitoBean
    private TenantAppointmentService appointmentService;

    private AbstractAuthenticationToken auth(String role, String userId) {
        Jwt jwt = Jwt.withTokenValue("mock-jwt")
                .header("alg", "RS256")
                .subject(userId)
                .claim("email", userId + "@example.com")
                .claim("tenant_code", TENANT_CODE)
                .claim("resource_access", Map.of("nextturn-backend", Map.of("roles", List.of(role))))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();
        return authenticationConverter.convert(jwt);
    }

    private AppointmentResponse sampleAppointment(String userId) {
        return AppointmentResponse.builder()
                .id("apt-1")
                .appointmentCode("APT-20261203-0001")
                .tenantCode(TENANT_CODE)
                .userId(userId)
                .status(AppointmentStatus.CONFIRMED)
                .build();
    }

    private CreateAppointmentRequest sampleCreateRequest() {
        return CreateAppointmentRequest.builder()
                .slotId("slot-1")
                .holdingToken("hold-tok-123")
                .customerName("Nguyễn Văn Khách")
                .customerPhone("0901234567")
                .customerEmail("khach@example.com")
                .build();
    }

    @Test
    @DisplayName("POST /api/v1/appointments - END_USER creates with authenticated userId")
    void endUserCreatesAppointment() throws Exception {
        when(appointmentService.createAppointment(any(CreateAppointmentRequest.class), eq("cust-1")))
                .thenReturn(sampleAppointment("cust-1"));

        mockMvc.perform(post("/api/v1/appointments")
                        .with(authentication(auth("END_USER", "cust-1")))
                        .header("X-Tenant-Code", TENANT_CODE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sampleCreateRequest())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value(201));

        verify(appointmentService).createAppointment(any(CreateAppointmentRequest.class), eq("cust-1"));
    }

    @Test
    @DisplayName("POST /api/v1/customer/appointments - END_USER creates with authenticated userId")
    void endUserCreatesCustomerAppointment() throws Exception {
        when(appointmentService.createAppointment(any(CreateAppointmentRequest.class), eq("cust-1")))
                .thenReturn(sampleAppointment("cust-1"));

        mockMvc.perform(post("/api/v1/customer/appointments")
                        .with(authentication(auth("END_USER", "cust-1")))
                        .header("X-Tenant-Code", TENANT_CODE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sampleCreateRequest())))
                .andExpect(status().isCreated());

        verify(appointmentService).createAppointment(any(CreateAppointmentRequest.class), eq("cust-1"));
    }

    @Test
    @DisplayName("POST /api/v1/appointments - TENANT_ADMIN creates appointment")
    void staffCreatesAppointment() throws Exception {
        when(appointmentService.createAppointment(any(CreateAppointmentRequest.class), eq("staff-1")))
                .thenReturn(sampleAppointment(null));

        mockMvc.perform(post("/api/v1/appointments")
                        .with(authentication(auth("TENANT_ADMIN", "staff-1")))
                        .header("X-Tenant-Code", TENANT_CODE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sampleCreateRequest())))
                .andExpect(status().isCreated());

        verify(appointmentService).createAppointment(any(CreateAppointmentRequest.class), eq("staff-1"));
    }

    @Test
    @DisplayName("GET /api/v1/appointments - END_USER is forbidden")
    void endUserCannotListAllAppointments() throws Exception {
        mockMvc.perform(get("/api/v1/appointments")
                        .with(authentication(auth("END_USER", "cust-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("GET /api/v1/customer/appointments - END_USER is forbidden")
    void endUserCannotListAllCustomerAppointments() throws Exception {
        mockMvc.perform(get("/api/v1/customer/appointments")
                        .with(authentication(auth("END_USER", "cust-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("GET /api/v1/appointments - TENANT_ADMIN and COUNTER_STAFF are allowed")
    void staffCanListAllAppointments() throws Exception {
        when(appointmentService.getAllTenantAppointments()).thenReturn(List.of(sampleAppointment("cust-1")));

        mockMvc.perform(get("/api/v1/appointments")
                        .with(authentication(auth("TENANT_ADMIN", "admin-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value("apt-1"));

        mockMvc.perform(get("/api/v1/appointments")
                        .with(authentication(auth("COUNTER_STAFF", "staff-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("GET /api/v1/appointments?workDate&status - forwards both filters to service")
    void staffCanFilterAppointmentsByWorkDateAndStatus() throws Exception {
        LocalDate workDate = LocalDate.of(2026, 12, 20);
        when(appointmentService.getAllTenantAppointments(workDate, AppointmentStatus.CONFIRMED))
                .thenReturn(List.of(sampleAppointment("cust-1")));

        mockMvc.perform(get("/api/v1/appointments")
                        .with(authentication(auth("COUNTER_STAFF", "staff-1")))
                        .header("X-Tenant-Code", TENANT_CODE)
                        .param("workDate", "2026-12-20")
                        .param("status", "CONFIRMED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].id").value("apt-1"))
                .andExpect(jsonPath("$.data[0].status").value("CONFIRMED"));

        verify(appointmentService).getAllTenantAppointments(workDate, AppointmentStatus.CONFIRMED);
    }

    @Test
    @DisplayName("GET /api/v1/appointments?workDate - forwards workDate filter only")
    void staffCanFilterAppointmentsByWorkDateOnly() throws Exception {
        LocalDate workDate = LocalDate.of(2026, 12, 20);
        when(appointmentService.getAllTenantAppointments(workDate, null))
                .thenReturn(List.of(sampleAppointment("cust-1")));

        mockMvc.perform(get("/api/v1/appointments")
                        .with(authentication(auth("TENANT_ADMIN", "admin-1")))
                        .header("X-Tenant-Code", TENANT_CODE)
                        .param("workDate", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value("apt-1"));

        verify(appointmentService).getAllTenantAppointments(workDate, null);
    }

    @Test
    @DisplayName("GET /api/v1/appointments?status - forwards status filter only")
    void staffCanFilterAppointmentsByStatusOnly() throws Exception {
        when(appointmentService.getAllTenantAppointments(null, AppointmentStatus.CANCELLED))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/v1/appointments")
                        .with(authentication(auth("TENANT_ADMIN", "admin-1")))
                        .header("X-Tenant-Code", TENANT_CODE)
                        .param("status", "CANCELLED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        verify(appointmentService).getAllTenantAppointments(null, AppointmentStatus.CANCELLED);
    }

    @Test
    @DisplayName("GET /api/v1/appointments - rejects invalid workDate or status query parameters with 400")
    void rejectsInvalidAppointmentFilterParams() throws Exception {
        mockMvc.perform(get("/api/v1/appointments")
                        .with(authentication(auth("COUNTER_STAFF", "staff-1")))
                        .header("X-Tenant-Code", TENANT_CODE)
                        .param("workDate", "20-12-2026"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/appointments")
                        .with(authentication(auth("COUNTER_STAFF", "staff-1")))
                        .header("X-Tenant-Code", TENANT_CODE)
                        .param("status", "NOT_A_STATUS"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/customer/appointments - TENANT_ADMIN and COUNTER_STAFF are allowed")
    void staffCanListAllCustomerAppointments() throws Exception {
        when(appointmentService.getAllTenantAppointments()).thenReturn(List.of(sampleAppointment("cust-1")));

        mockMvc.perform(get("/api/v1/customer/appointments")
                        .with(authentication(auth("TENANT_ADMIN", "admin-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/customer/appointments")
                        .with(authentication(auth("COUNTER_STAFF", "staff-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("GET /api/v1/appointments/{id} - END_USER reads own appointment")
    void endUserCanReadOwnAppointment() throws Exception {
        when(appointmentService.getAppointmentById("apt-1", "cust-1", false))
                .thenReturn(sampleAppointment("cust-1"));

        mockMvc.perform(get("/api/v1/appointments/apt-1")
                        .with(authentication(auth("END_USER", "cust-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value("cust-1"));

        verify(appointmentService).getAppointmentById("apt-1", "cust-1", false);
    }

    @Test
    @DisplayName("GET /api/v1/appointments/{id} - END_USER reading another user's appointment gets 403")
    void endUserCannotReadAnotherUsersAppointment() throws Exception {
        when(appointmentService.getAppointmentById("apt-1", "cust-2", false))
                .thenThrow(new AppointmentException(AppointmentErrorCode.UNAUTHORIZED_APPOINTMENT_ACCESS));

        mockMvc.perform(get("/api/v1/appointments/apt-1")
                        .with(authentication(auth("END_USER", "cust-2")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("APPT_015"));
    }

    @Test
    @DisplayName("GET /api/v1/appointments/{id} - staff reads any appointment")
    void staffCanReadAnyAppointment() throws Exception {
        when(appointmentService.getAppointmentById("apt-1", "admin-1", true))
                .thenReturn(sampleAppointment("cust-1"));

        mockMvc.perform(get("/api/v1/appointments/apt-1")
                        .with(authentication(auth("TENANT_ADMIN", "admin-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isOk());

        verify(appointmentService).getAppointmentById("apt-1", "admin-1", true);
    }

    @Test
    @DisplayName("GET /api/v1/customer/appointments/{id} - staff reads any appointment")
    void staffCanReadAnyCustomerAppointment() throws Exception {
        when(appointmentService.getAppointmentById("apt-1", "staff-1", true))
                .thenReturn(sampleAppointment("cust-1"));

        mockMvc.perform(get("/api/v1/customer/appointments/apt-1")
                        .with(authentication(auth("COUNTER_STAFF", "staff-1")))
                        .header("X-Tenant-Code", TENANT_CODE))
                .andExpect(status().isOk());

        verify(appointmentService).getAppointmentById("apt-1", "staff-1", true);
    }
}
