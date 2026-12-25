package com.nextturn.service.appointment;

import com.nextturn.entity.TenantAppointment;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.service.appointment.impl.TenantAppointmentNotificationServiceImpl;
import com.nextturn.service.notification.EmailService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class TenantAppointmentNotificationServiceTest {

    @Test
    @DisplayName("Confirmation email should HTML-escape customerName and tenantName while keeping subject plain text")
    void shouldHtmlEscapeConfirmationEmailVariables() {
        EmailService emailService = mock(EmailService.class);
        TenantAppointmentNotificationServiceImpl notificationService =
                new TenantAppointmentNotificationServiceImpl(emailService);

        TenantService service = TenantService.builder()
                .id("srv-1")
                .serviceName("Khám Nội & <b>Nhi</b>")
                .build();
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1")
                .workDate(LocalDate.of(2026, 11, 25))
                .slotStart(LocalTime.of(9, 0))
                .slotEnd(LocalTime.of(9, 30))
                .build();
        TenantAppointment appointment = TenantAppointment.builder()
                .id("apt-1")
                .appointmentCode("APT-20261125-0001")
                .customerName("<b>Nguyễn Văn Marker</b>")
                .customerEmail("victim@example.com")
                .service(service)
                .slot(slot)
                .qrToken("QR-001")
                .build();

        notificationService.sendConfirmationEmailAsync(appointment, "Phòng khám A & B");

        ArgumentCaptor<String> subjectCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendHtmlEmailAsync(eq("victim@example.com"), subjectCaptor.capture(), htmlCaptor.capture());

        // Subject remains plain text (no HTML entities)
        assertThat(subjectCaptor.getValue()).contains("Phòng khám A & B").doesNotContain("&amp;");

        // HTML body escapes raw tags and preserves Vietnamese UTF-8
        String html = htmlCaptor.getValue();
        assertThat(html)
                .doesNotContain("<b>Nguyễn Văn Marker</b>")
                .contains("&lt;b&gt;Nguyễn Văn Marker&lt;/b&gt;")
                .doesNotContain("<b>Nhi</b>")
                .contains("Khám Nội &amp; &lt;b&gt;Nhi&lt;/b&gt;")
                .contains("Phòng khám A &amp; B");
    }

    @Test
    @DisplayName("Cancellation email should HTML-escape cancellationReason while keeping subject plain text")
    void shouldHtmlEscapeCancellationEmailVariables() {
        EmailService emailService = mock(EmailService.class);
        TenantAppointmentNotificationServiceImpl notificationService =
                new TenantAppointmentNotificationServiceImpl(emailService);

        TenantService service = TenantService.builder()
                .id("srv-1")
                .serviceName("Khám tổng quát")
                .build();
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id("slot-1")
                .workDate(LocalDate.of(2026, 11, 25))
                .slotStart(LocalTime.of(10, 0))
                .slotEnd(LocalTime.of(10, 30))
                .build();
        TenantAppointment appointment = TenantAppointment.builder()
                .id("apt-2")
                .appointmentCode("APT-20261125-0002")
                .customerName("Trần Thị Bình")
                .customerEmail("victim@example.com")
                .service(service)
                .slot(slot)
                .cancellationReason("<u>Bận công tác đột xuất</u>")
                .build();

        notificationService.sendCancellationEmailAsync(appointment, "Phòng khám A & B");

        ArgumentCaptor<String> subjectCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendHtmlEmailAsync(eq("victim@example.com"), subjectCaptor.capture(), htmlCaptor.capture());

        assertThat(subjectCaptor.getValue()).contains("Phòng khám A & B").doesNotContain("&amp;");

        String html = htmlCaptor.getValue();
        assertThat(html)
                .doesNotContain("<u>Bận công tác đột xuất</u>")
                .contains("&lt;u&gt;Bận công tác đột xuất&lt;/u&gt;")
                .contains("Trần Thị Bình");
    }
}
