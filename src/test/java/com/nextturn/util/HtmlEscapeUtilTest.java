package com.nextturn.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HtmlEscapeUtilTest {

    @Test
    @DisplayName("Should HTML-escape special characters while preserving Vietnamese UTF-8 characters")
    void shouldEscapeHtmlSpecialCharactersAndPreserveUtf8() {
        String raw = "<b>Nguyễn Văn A & \"Bạn\" 'C'</b>";
        String escaped = HtmlEscapeUtil.escape(raw);

        assertThat(escaped)
                .isEqualTo("&lt;b&gt;Nguyễn Văn A &amp; &quot;Bạn&quot; &#39;C&#39;&lt;/b&gt;")
                .doesNotContain("<b>")
                .doesNotContain("</b>")
                .contains("Nguyễn Văn A");
    }

    @Test
    @DisplayName("Should return empty string for null input")
    void shouldReturnEmptyStringForNull() {
        assertThat(HtmlEscapeUtil.escape(null)).isEmpty();
    }

    @Test
    @DisplayName("Should allow valid http and https URLs and reject unsafe schemes")
    void shouldSanitizeHttpUrls() {
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("https://nextturn.vn/activate?token=abc&ref=1"))
                .isEqualTo("https://nextturn.vn/activate?token=abc&ref=1");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("http://localhost:3000/feedback/tok123?tenantCode=clinic-alpha"))
                .isEqualTo("http://localhost:3000/feedback/tok123?tenantCode=clinic-alpha");

        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("javascript:alert(1)")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("JaVaScRiPt:alert(1)")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("data:text/html,<script>alert(1)</script>")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("vbscript:msgbox(1)")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("ftp://example.com/file")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("http:javascript:alert(1)")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("//evil.example.com/phish")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("https://example.com/\" onclick=\"alert(1)")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl("   ")).isEqualTo("#");
        assertThat(HtmlEscapeUtil.sanitizeHttpUrl(null)).isEqualTo("#");
    }
}
