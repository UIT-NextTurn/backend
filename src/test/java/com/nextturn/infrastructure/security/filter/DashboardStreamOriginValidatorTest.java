package com.nextturn.infrastructure.security.filter;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Unit-level checks of the Ticket 3B browser-origin guard (no Spring context).
 */
class DashboardStreamOriginValidatorTest {

    private final DashboardStreamOriginValidator guard =
            new DashboardStreamOriginValidator(List.of("http://localhost:3000", "http://localhost:5173"));

    private static MockHttpServletRequest request(String method, String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setRequestURI(uri);
        return request;
    }

    @Test
    @DisplayName("Ticket 3B: cross-site SSE handshakes are refused with a JSON envelope and the chain stops")
    void crossSiteStream_IsRefused() throws Exception {
        MockHttpServletRequest request = request("GET", "/api/v1/dashboard/overview/stream");
        request.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        guard.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("\"errorCode\":\"SYS_009\"");
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    @DisplayName("Ticket 3B: a disallowed Origin on the SSE read is refused with a JSON envelope")
    void disallowedOriginStream_IsRefused() throws Exception {
        MockHttpServletRequest request = request("GET", "/api/v1/dashboard/overview/stream");
        request.addHeader("Origin", "https://evil.example.com");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        guard.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("\"errorCode\":\"SYS_009\"");
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    @DisplayName("Ticket 3B: allow-listed same-origin browser handshakes and Bearer clients pass through untouched")
    void allowedRequests_PassThrough() throws Exception {
        MockHttpServletRequest sameOrigin = request("GET", "/api/v1/dashboard/overview/stream");
        sameOrigin.addHeader("Sec-Fetch-Site", "same-origin");
        sameOrigin.addHeader("Origin", "http://localhost:3000");

        MockHttpServletRequest bearer = request("GET", "/api/v1/dashboard/overview/stream");
        bearer.addHeader("Origin", "https://evil.example.com");
        bearer.addHeader("Authorization", "Bearer some-jwt");

        MockHttpServletRequest otherEndpoint = request("GET", "/api/v1/dashboard/overview");
        otherEndpoint.addHeader("Sec-Fetch-Site", "cross-site");

        for (MockHttpServletRequest request : List.of(sameOrigin, bearer, otherEndpoint)) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);
            guard.doFilter(request, response, chain);
            assertThat(response.getStatus()).isEqualTo(200);
            verify(chain).doFilter(request, response);
        }
    }
}