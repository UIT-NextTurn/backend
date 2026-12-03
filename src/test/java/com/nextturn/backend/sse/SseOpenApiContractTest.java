package com.nextturn.backend.sse;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the published SSE OpenAPI contract in {@code openapi.yml}: every stream route must document
 * resume cursors and rate limiting, and Dashboard streams must advertise the {@code nt_stream_session}
 * cookie alternative alongside Bearer auth.
 */
class SseOpenApiContractTest {

    private static final List<String> STREAM_ROUTES = List.of(
            "/api/v1/public/queue/display/stream",
            "/api/v1/public/tickets/{ticketIdOrCode}/stream",
            "/api/v1/dashboard/overview/stream",
            "/api/v1/central/dashboard/overview/stream"
    );

    private static final List<String> TOKEN_ROUTES = List.of(
            "/api/v1/dashboard/overview/stream-token",
            "/api/v1/central/dashboard/overview/stream-token"
    );

    private static final List<String> SESSION_ROUTES = List.of(
            "/api/v1/dashboard/overview/stream-session",
            "/api/v1/central/dashboard/overview/stream-session"
    );

    private static final List<String> DASHBOARD_STREAM_ROUTES = List.of(
            "/api/v1/dashboard/overview/stream",
            "/api/v1/central/dashboard/overview/stream"
    );

    private static Map<String, Object> document;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void loadSpec() throws IOException {
        Path spec = locateSpec();
        try (InputStream in = Files.newInputStream(spec)) {
            document = new Yaml().load(in);
        }
        assertThat(document).isNotNull();
    }

    @Test
    @DisplayName("All four SSE stream GET routes exist and produce text/event-stream")
    void allStreamRoutesProduceEventStream() {
        Map<String, Object> paths = paths();
        for (String route : STREAM_ROUTES) {
            Map<String, Object> get = operation(paths, route, "get");
            assertThat(get).as("GET %s", route).isNotNull();
            Map<String, Object> content = content(get);
            assertThat(content)
                    .as("GET %s produces text/event-stream", route)
                    .containsKey("text/event-stream");
        }
    }

    @Test
    @DisplayName("Ticket stream documents 204 No Content for an already-terminal ticket")
    void ticketStreamDocumentsTerminalNoContent() {
        Map<String, Object> get = operation(paths(), "/api/v1/public/tickets/{ticketIdOrCode}/stream", "get");
        Map<String, Object> responses = map(get.get("responses"));
        assertThat(responses)
                .as("GET ticket stream documents 204 for terminal tickets")
                .containsKey("204");
    }

    @Test
    @DisplayName("Both stream-session DELETE routes exist and document 204, no-store, and a cleared cookie")
    void sessionDeleteRoutesDocumentRevocation() {
        Map<String, Object> paths = paths();
        for (String route : SESSION_ROUTES) {
            Map<String, Object> delete = operation(paths, route, "delete");
            assertThat(delete).as("DELETE %s", route).isNotNull();
            Map<String, Object> responses = map(delete.get("responses"));
            Map<String, Object> noContent = map(responses.get("204"));
            assertThat(noContent).as("DELETE %s documents 204", route).isNotNull();
            Map<String, Object> headers = map(noContent.get("headers"));
            assertThat(headers).as("DELETE %s documents Cache-Control", route).containsKey("Cache-Control");
            assertThat(headers).as("DELETE %s documents Set-Cookie", route).containsKey("Set-Cookie");
            assertThat(headerExample(headers, "Cache-Control"))
                    .as("DELETE %s Cache-Control example", route)
                    .isEqualTo("no-store");
            assertThat(headerExample(headers, "Set-Cookie"))
                    .as("DELETE %s clears the cookie", route)
                    .contains("Path=/api/v1", "Max-Age=0", "HttpOnly", "SameSite=Lax");
        }
    }

    @Test
    @DisplayName("Both stream-session POST routes advertise the issued cookie path, lifetime, and attributes")
    void sessionMintRoutesDocumentIssuedCookie() {
        Map<String, Object> paths = paths();
        for (String route : SESSION_ROUTES) {
            Map<String, Object> post = operation(paths, route, "post");
            Map<String, Object> responses = map(post.get("responses"));
            Map<String, Object> headers = map(map(responses.get("204")).get("headers"));
            assertThat(headerExample(headers, "Set-Cookie"))
                    .as("POST %s Set-Cookie example", route)
                    .contains("Path=/api/v1", "Max-Age=36000", "HttpOnly", "SameSite=Lax")
                    .doesNotContain("Path=/;");
        }
    }

    @Test
    @DisplayName("All four SSE stream 200 responses document proxy-safe Cache-Control and X-Accel-Buffering headers")
    void allStreamRoutesDocumentProxySafeHeaders() {
        Map<String, Object> paths = paths();
        for (String route : STREAM_ROUTES) {
            Map<String, Object> get = operation(paths, route, "get");
            Map<String, Object> headers = map(map(map(get.get("responses")).get("200")).get("headers"));
            assertThat(headers).as("GET %s documents response headers", route).isNotNull();
            assertThat(headers)
                    .as("GET %s documents Cache-Control and X-Accel-Buffering", route)
                    .containsKeys("Cache-Control", "X-Accel-Buffering");
            assertThat(headerExample(headers, "Cache-Control"))
                    .as("GET %s Cache-Control example", route)
                    .isEqualTo("no-cache, no-transform");
            assertThat(headerExample(headers, "X-Accel-Buffering"))
                    .as("GET %s X-Accel-Buffering example", route)
                    .isEqualTo("no");
        }
    }

    @Test
    @DisplayName("Stream-token and stream-session POST routes are published")
    void tokenAndSessionRoutesExist() {
        Map<String, Object> paths = paths();
        for (String route : TOKEN_ROUTES) {
            assertThat(operation(paths, route, "post")).as("POST %s", route).isNotNull();
        }
        for (String route : SESSION_ROUTES) {
            assertThat(operation(paths, route, "post")).as("POST %s", route).isNotNull();
        }
    }

    @Test
    @DisplayName("nt_stream_session cookie security scheme exists and is accepted by both Dashboard streams")
    void cookieSessionSchemeIsPublishedAndReferenced() {
        Map<String, Object> components = map(document.get("components"));
        Map<String, Object> schemes = map(components.get("securitySchemes"));
        Map<String, Object> cookieScheme = map(schemes.get("nt_stream_session"));
        assertThat(cookieScheme).isNotNull();
        assertThat(cookieScheme.get("type")).isEqualTo("apiKey");
        assertThat(cookieScheme.get("in")).isEqualTo("cookie");
        assertThat(cookieScheme.get("name")).isEqualTo("nt_stream_session");

        Map<String, Object> paths = paths();
        for (String route : DASHBOARD_STREAM_ROUTES) {
            Map<String, Object> get = operation(paths, route, "get");
            assertThat(securitySchemeNames(get))
                    .as("GET %s accepts nt_stream_session cookies", route)
                    .contains("nt_stream_session", "bearerAuth");
        }
    }

    @Test
    @DisplayName("All four SSE stream GET routes document Last-Event-ID header and lastEventId query cursor")
    void allStreamRoutesDocumentResumeCursors() {
        Map<String, Object> paths = paths();
        for (String route : STREAM_ROUTES) {
            List<Object> parameters = list(operation(paths, route, "get").get("parameters"));
            assertThat(parameters)
                    .as("GET %s defines Last-Event-ID header", route)
                    .anySatisfy(p -> assertThat(nameOf(p)).isEqualTo("Last-Event-ID"));
            assertThat(parameters)
                    .as("GET %s defines lastEventId query param", route)
                    .anySatisfy(p -> assertThat(nameOf(p)).isEqualTo("lastEventId"));
            assertThat(parameters)
                    .as("GET %s Last-Event-ID is a header", route)
                    .anySatisfy(p -> {
                        Map<String, Object> param = map(p);
                        assertThat(param.get("name")).isEqualTo("Last-Event-ID");
                        assertThat(param.get("in")).isEqualTo("header");
                    });
            assertThat(parameters)
                    .as("GET %s lastEventId is a query parameter", route)
                    .anySatisfy(p -> {
                        Map<String, Object> param = map(p);
                        assertThat(param.get("name")).isEqualTo("lastEventId");
                        assertThat(param.get("in")).isEqualTo("query");
                    });
        }
    }

    @Test
    @DisplayName("Every SSE, stream-token and stream-session route documents 429 with Retry-After")
    void allStreamRelatedRoutesDocumentRateLimit() {
        Map<String, Object> paths = paths();
        for (String route : STREAM_ROUTES) {
            assertRetryAfterRateLimit(operation(paths, route, "get"), "GET " + route);
        }
        for (String route : TOKEN_ROUTES) {
            assertRetryAfterRateLimit(operation(paths, route, "post"), "POST " + route);
        }
        for (String route : SESSION_ROUTES) {
            assertRetryAfterRateLimit(operation(paths, route, "post"), "POST " + route);
        }
    }

    @SuppressWarnings("unchecked")
    private static void assertRetryAfterRateLimit(Map<String, Object> operation, String label) {
        Map<String, Object> responses = map(operation.get("responses"));
        Map<String, Object> tooMany = map(responses.get("429"));
        assertThat(tooMany).as("%s documents 429", label).isNotNull();
        Map<String, Object> headers = map(tooMany.get("headers"));
        assertThat(headers).as("%s documents Retry-After header", label).containsKey("Retry-After");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> content(Map<String, Object> operation) {
        Map<String, Object> responses = map(operation.get("responses"));
        Map<String, Object> ok = map(responses.get("200"));
        assertThat(ok).isNotNull();
        return map(ok.get("content"));
    }

    private static String headerExample(Map<String, Object> headers, String headerName) {
        Map<String, Object> header = map(headers != null ? headers.get(headerName) : null);
        Map<String, Object> schema = map(header != null ? header.get("schema") : null);
        return schema != null ? String.valueOf(schema.get("example")) : null;
    }

    private static String nameOf(Object parameter) {
        return String.valueOf(map(parameter).get("name"));
    }

    @SuppressWarnings("unchecked")
    private static List<String> securitySchemeNames(Map<String, Object> operation) {
        List<Object> security = list(operation.get("security"));
        return security.stream()
                .map(SseOpenApiContractTest::map)
                .flatMap(requirement -> requirement.keySet().stream())
                .toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> operation(Map<String, Object> paths, String route, String method) {
        Map<String, Object> pathItem = map(paths.get(route));
        assertThat(pathItem).as("path %s", route).isNotNull();
        return map(pathItem.get(method));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> paths() {
        return map(document.get("paths"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value instanceof List<?> l ? (List<Object>) l : List.of();
    }

    private static Path locateSpec() {
        Path direct = Path.of("openapi.yml");
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path workingDir = Path.of(System.getProperty("user.dir", "."));
        Path candidate = workingDir.resolve("openapi.yml");
        if (Files.isRegularFile(candidate)) {
            return candidate;
        }
        Path parent = workingDir.getParent();
        while (parent != null) {
            candidate = parent.resolve("openapi.yml");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            parent = parent.getParent();
        }
        throw new IllegalStateException("openapi.yml not found from working directory " + workingDir.toAbsolutePath());
    }
}
