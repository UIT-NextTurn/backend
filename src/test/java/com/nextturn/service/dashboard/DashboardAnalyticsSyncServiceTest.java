package com.nextturn.service.dashboard;

import com.nextturn.entity.CentralTenant;
import com.nextturn.entity.CentralTenantQuota;
import com.nextturn.entity.TenantQueueTicket;
import com.nextturn.entity.TenantService;
import com.nextturn.enums.TicketCustomerType;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.repository.dashboard.DashboardAnalyticsRepository;
import com.nextturn.repository.tenant.CentralTenantQuotaRepository;
import com.nextturn.service.dashboard.impl.DashboardAnalyticsSyncServiceImpl;
import com.nextturn.service.notification.EmailService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DashboardAnalyticsSyncServiceTest {

    @Test
    @DisplayName("Quota alert email should HTML-escape tenantName in body while keeping subject plain text")
    void shouldHtmlEscapeQuotaAlertEmail() {
        DashboardAnalyticsRepository analyticsRepository = mock(DashboardAnalyticsRepository.class);
        CentralTenantRepository centralTenantRepository = mock(CentralTenantRepository.class);
        CentralTenantQuotaRepository quotaRepository = mock(CentralTenantQuotaRepository.class);
        EmailService emailService = mock(EmailService.class);

        Clock fixedClock = Clock.fixed(Instant.parse("2026-11-25T02:00:00Z"), ZoneId.of("Asia/Ho_Chi_Minh"));
        DashboardAnalyticsSyncServiceImpl syncService = new DashboardAnalyticsSyncServiceImpl(
                analyticsRepository,
                null,
                centralTenantRepository,
                quotaRepository,
                null,
                null,
                emailService,
                fixedClock
        );

        String tenantCode = "clinic-alpha";
        LocalDate workDate = LocalDate.of(2026, 11, 25);
        CentralTenant tenant = CentralTenant.builder()
                .id("tenant-1")
                .tenantCode(tenantCode)
                .tenantName("Phòng khám <b>Alpha & Co</b>")
                .adminEmail("admin@clinic-alpha.vn")
                .build();
        CentralTenantQuota quota = CentralTenantQuota.builder()
                .id("quota-1")
                .tenantId("tenant-1")
                .dailyTicketQuota(100)
                .build();

        when(centralTenantRepository.findByTenantCodeIgnoreCaseAndIsDeletedFalse(tenantCode))
                .thenReturn(Optional.of(tenant));
        when(quotaRepository.findByTenantId("tenant-1"))
                .thenReturn(Optional.of(quota));
        when(analyticsRepository.incrementAndFetchTenantDailyTicketCount("tenant-1", workDate, 100))
                .thenReturn(90);
        when(emailService.isConfigured()).thenReturn(true);

        TenantQueueTicket ticket = TenantQueueTicket.builder()
                .id("tkt-1")
                .service(TenantService.builder().id("srv-1").serviceName("Khám Nội").build())
                .customerType(TicketCustomerType.WALK_IN)
                .workDate(workDate)
                .issuedAt(LocalDateTime.of(2026, 11, 25, 9, 0))
                .build();

        syncService.onTicketIssued(tenantCode, ticket);

        ArgumentCaptor<String> subjectCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendHtmlEmailAsync(eq("admin@clinic-alpha.vn"), subjectCaptor.capture(), htmlCaptor.capture());

        assertThat(subjectCaptor.getValue())
                .contains("Phòng khám <b>Alpha & Co</b>")
                .doesNotContain("&lt;b&gt;");

        String html = htmlCaptor.getValue();
        assertThat(html)
                .doesNotContain("<b>Alpha & Co</b>")
                .contains("Phòng khám &lt;b&gt;Alpha &amp; Co&lt;/b&gt;");
    }
}
