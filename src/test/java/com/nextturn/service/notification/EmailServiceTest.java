package com.nextturn.service.notification;

import com.nextturn.service.notification.impl.EmailServiceImpl;
import jakarta.mail.BodyPart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailServiceTest {

    @Test
    @DisplayName("Should detect unconfigured SMTP when host or credentials are blank")
    void shouldDetectUnconfiguredSmtp() {
        EmailService service = new EmailServiceImpl(null, "localhost", "", "no-reply@nextturn.com", "NextTurn");
        assertThat(service.isConfigured()).isFalse();

        boolean sent = service.sendOtpEmail("test@example.com", "123456", 300).join();
        assertThat(sent).isFalse();
    }

    @Test
    @DisplayName("Should detect configured SMTP when credentials and valid host are provided")
    void shouldDetectConfiguredSmtp() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        EmailService service = new EmailServiceImpl(mailSender, "smtp.gmail.com", "admin@nextturn.com", "no-reply@nextturn.com", "NextTurn");
        assertThat(service.isConfigured()).isTrue();
    }

    @Test
    @DisplayName("Should invoke JavaMailSender when SMTP is properly configured")
    void shouldSendRealEmailWhenConfigured() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(mimeMessage);

        EmailService service = new EmailServiceImpl(mailSender, "smtp.gmail.com", "admin@nextturn.com", "no-reply@nextturn.com", "NextTurn");

        boolean sent = service.sendOtpEmail("recipient@example.com", "888888", 300).join();

        assertThat(sent).isTrue();
        verify(mailSender).send(any(MimeMessage.class));
    }

    @Test
    @DisplayName("Should send tenant admin activation email using template when configured")
    void shouldSendTenantAdminActivationEmailWhenConfigured() throws Exception {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(mimeMessage);

        EmailService service = new EmailServiceImpl(mailSender, "smtp.gmail.com", "admin@nextturn.com", "no-reply@nextturn.com", "NextTurn");

        String adminEmail = "tenant.admin@pk-alpha.vn";
        String tenantName = "Phòng khám Đa khoa Alpha";
        String activationUrl = "https://auth.nextturn.com/auth/realms/nextturn/login-actions/action-token?key=abc123xyz";

        boolean sent = service.sendTenantAdminActivationEmail(adminEmail, tenantName, activationUrl).join();

        assertThat(sent).isTrue();
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender).send(captor.capture());

        MimeMessage sentMessage = captor.getValue();
        assertThat(sentMessage.getSubject()).contains("Kích hoạt tài khoản Quản trị viên cơ sở");

        String body = extractTextContent(sentMessage.getContent());
        assertThat(body).contains("Phòng khám Đa khoa Alpha");
        assertThat(body).contains(activationUrl);
    }

    @Test
    @DisplayName("Should HTML-escape rejectionReason and tenantName in tenant rejection email while keeping subject plain text")
    void shouldHtmlEscapeTenantRegistrationRejectedEmail() throws Exception {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(mimeMessage);

        EmailService service = new EmailServiceImpl(mailSender, "smtp.gmail.com", "admin@nextturn.com", "no-reply@nextturn.com", "NextTurn");

        String tenantName = "Phòng khám <b>Alpha & Beta</b>";
        String rejectionReason = "<i>Thiếu giấy phép kinh doanh & \"chứng chỉ\"</i>";

        boolean sent = service.sendTenantRegistrationRejectedEmail(
                "applicant@example.com", tenantName, "alpha-beta", rejectionReason
        ).join();

        assertThat(sent).isTrue();
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender).send(captor.capture());

        MimeMessage sentMessage = captor.getValue();
        assertThat(sentMessage.getSubject())
                .contains(tenantName)
                .doesNotContain("&lt;b&gt;")
                .doesNotContain("&amp;");

        String body = extractTextContent(sentMessage.getContent());
        assertThat(body)
                .doesNotContain("<i>Thiếu giấy phép kinh doanh")
                .doesNotContain("<b>Alpha & Beta</b>")
                .contains("&lt;i&gt;Thiếu giấy phép kinh doanh &amp; &quot;chứng chỉ&quot;&lt;/i&gt;")
                .contains("Phòng khám &lt;b&gt;Alpha &amp; Beta&lt;/b&gt;");
    }

    @Test
    @DisplayName("Should reject non-HTTP(S) activationLink schemes and escape HTML in staff activation email")
    void shouldRejectUnsafeActivationLinkAndEscapeHtmlInStaffActivationEmail() throws Exception {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(mimeMessage);

        EmailService service = new EmailServiceImpl(mailSender, "smtp.gmail.com", "admin@nextturn.com", "no-reply@nextturn.com", "NextTurn");

        boolean sent = service.sendStaffActivationEmail(
                "staff@example.com",
                "<b>Nguyễn Nhân Viên</b>",
                "Phòng khám <script>x</script>",
                "javascript:alert(1)"
        ).join();

        assertThat(sent).isTrue();
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender).send(captor.capture());

        String body = extractTextContent(captor.getValue().getContent());
        assertThat(body)
                .doesNotContain("javascript:alert(1)")
                .doesNotContain("<b>Nguyễn Nhân Viên</b>")
                .doesNotContain("<script>x</script>")
                .contains("href=\"#\"")
                .contains("&lt;b&gt;Nguyễn Nhân Viên&lt;/b&gt;")
                .contains("Phòng khám &lt;script&gt;x&lt;/script&gt;");
    }

    @Test
    @DisplayName("Should HTML-escape variables in inline fallback HTML builders when template cache is blank")
    void shouldEscapeVariablesInInlineFallbackBuilders() throws Exception {
        EmailServiceImpl service = new EmailServiceImpl(null, "localhost", "", "no-reply@nextturn.com", "NextTurn");

        // Pre-populate templateCache with blank strings so all 7 builders exercise their inline fallback HTML
        var cacheField = EmailServiceImpl.class.getDeclaredField("templateCache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var cache = (java.util.Map<String, String>) cacheField.get(service);
        cache.put("templates/email/otp-verification.html", "");
        cache.put("templates/email/tenant-activation.html", "");
        cache.put("templates/email/staff-activation.html", "");
        cache.put("templates/email/tenant-registration-received.html", "");
        cache.put("templates/email/tenant-registration-internal.html", "");
        cache.put("templates/email/tenant-registration-approved.html", "");
        cache.put("templates/email/tenant-registration-rejected.html", "");

        var otpMethod = EmailServiceImpl.class.getDeclaredMethod("buildOtpHtmlTemplate", String.class, String.class, long.class);
        otpMethod.setAccessible(true);
        String otpHtml = (String) otpMethod.invoke(service, "a@b.com", "<b>123456</b>", 5L);
        assertThat(otpHtml).doesNotContain("<b>123456</b>").contains("&lt;b&gt;123456&lt;/b&gt;");

        var rejectedMethod = EmailServiceImpl.class.getDeclaredMethod(
                "buildTenantRegistrationRejectedHtmlTemplate", String.class, String.class, String.class, String.class);
        rejectedMethod.setAccessible(true);
        String rejectedHtml = (String) rejectedMethod.invoke(service, "a@b.com", "<b>Org</b>", "org", "<i>Bad</i>");
        assertThat(rejectedHtml)
                .doesNotContain("<b>Org</b>")
                .doesNotContain("<i>Bad</i>")
                .contains("&lt;b&gt;Org&lt;/b&gt;")
                .contains("&lt;i&gt;Bad&lt;/i&gt;");

        var approvedMethod = EmailServiceImpl.class.getDeclaredMethod(
                "buildTenantRegistrationApprovedHtmlTemplate", String.class, String.class, String.class, String.class);
        approvedMethod.setAccessible(true);
        String approvedHtml = (String) approvedMethod.invoke(service, "a@b.com", "<b>Org</b>", "org", "javascript:evil()");
        assertThat(approvedHtml)
                .doesNotContain("javascript:evil()")
                .doesNotContain("<b>Org</b>")
                .contains("href=\"#\"")
                .contains("&lt;b&gt;Org&lt;/b&gt;");
    }

    private String extractTextContent(Object content) throws Exception {
        if (content instanceof String str) {
            return str;
        } else if (content instanceof MimeMultipart multipart) {
            StringBuilder sb = new StringBuilder();
            int count = multipart.getCount();
            for (int i = 0; i < count; i++) {
                BodyPart part = multipart.getBodyPart(i);
                sb.append(extractTextContent(part.getContent()));
            }
            return sb.toString();
        }
        return "";
    }
}
