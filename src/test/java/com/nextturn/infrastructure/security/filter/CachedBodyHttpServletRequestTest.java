package com.nextturn.infrastructure.security.filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class CachedBodyHttpServletRequestTest {

    private static final byte[] BODY =
            "{\"streamToken\":\"opaque-token\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    @DisplayName("Buffered body can be replayed through both the reader and the input stream")
    void body_IsReplayable() throws Exception {
        MockHttpServletRequest original = new MockHttpServletRequest("POST", "/api/v1/dashboard/overview/stream-session");
        original.setContent(BODY);
        CachedBodyHttpServletRequest request = new CachedBodyHttpServletRequest(original, BODY);

        assertThat(request.getContentLength()).isEqualTo(BODY.length);
        assertThat(request.getContentLengthLong()).isEqualTo(BODY.length);
        assertThat(request.getReader().readLine()).isEqualTo(new String(BODY, StandardCharsets.UTF_8));
        assertThat(request.getInputStream().readAllBytes()).isEqualTo(BODY);
        assertThat(request.getInputStream().readAllBytes()).isEqualTo(BODY);
    }
}
