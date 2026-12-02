package com.nextturn.util;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIpUtilTest {

    private static MockHttpServletRequest request(String remoteAddr) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        return request;
    }

    @Test
    @DisplayName("X-Forwarded-For multi-hop returns the left-most (originating) client")
    void forwardedForMultiHopReturnsClient() {
        MockHttpServletRequest request = request("10.0.0.1");
        request.addHeader("X-Forwarded-For", "203.0.113.7, 70.41.3.18, 150.172.238.178");

        assertThat(ClientIpUtil.resolve(request)).isEqualTo("203.0.113.7");
    }

    @Test
    @DisplayName("Single-value X-Forwarded-For is trimmed and returned")
    void forwardedForSingleValueIsTrimmed() {
        MockHttpServletRequest request = request("10.0.0.1");
        request.addHeader("X-Forwarded-For", "  198.51.100.23  ");

        assertThat(ClientIpUtil.resolve(request)).isEqualTo("198.51.100.23");
    }

    @Test
    @DisplayName("Falls back to remoteAddr when X-Forwarded-For is absent")
    void fallsBackToRemoteAddrWithoutHeader() {
        assertThat(ClientIpUtil.resolve(request("192.0.2.44"))).isEqualTo("192.0.2.44");
    }

    @Test
    @DisplayName("Falls back to remoteAddr when the first hop is blank or unknown")
    void fallsBackWhenFirstHopIsBlankOrUnknown() {
        MockHttpServletRequest blank = request("192.0.2.44");
        blank.addHeader("X-Forwarded-For", " , 10.0.0.9");
        assertThat(ClientIpUtil.resolve(blank)).isEqualTo("192.0.2.44");

        MockHttpServletRequest unknown = request("192.0.2.44");
        unknown.addHeader("X-Forwarded-For", "unknown");
        assertThat(ClientIpUtil.resolve(unknown)).isEqualTo("192.0.2.44");
    }

    @Test
    @DisplayName("Never returns null for a null request")
    void nullRequestIsSafe() {
        HttpServletRequest nullRequest = null;
        assertThat(ClientIpUtil.resolve(nullRequest)).isEqualTo("0.0.0.0");
    }
}