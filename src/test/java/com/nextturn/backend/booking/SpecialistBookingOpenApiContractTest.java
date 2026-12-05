package com.nextturn.backend.booking;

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
 * Guards the checked-in OpenAPI contract for optional specialist selection on appointment
 * booking: the public specialist directory, the preferred-provider fields, the tenant
 * settings toggle, and the APPT_016/APPT_017 error responses.
 */
class SpecialistBookingOpenApiContractTest {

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
    @DisplayName("GET /api/v1/public/specialists is published with serviceId and date query params")
    void publicSpecialistsRouteIsDocumented() {
        Map<String, Object> get = operation(paths(), "/api/v1/public/specialists", "get");
        assertThat(get).isNotNull();
        List<Object> parameters = list(get.get("parameters"));
        assertThat(parameters).anySatisfy(p -> assertThat(nameOf(p)).isEqualTo("serviceId"));
        assertThat(parameters).anySatisfy(p -> {
            Map<String, Object> param = map(p);
            assertThat(param.get("name")).isEqualTo("date");
            assertThat(param.get("in")).isEqualTo("query");
        });
        assertThat(parameters).anySatisfy(p -> {
            Map<String, Object> param = map(p);
            assertThat(param.get("name")).isEqualTo("serviceId");
            assertThat(param.get("required")).isEqualTo(true);
        });
    }

    @Test
    @DisplayName("PublicSpecialistResponse exposes only id, staffCode, and fullName (no PII)")
    void publicSpecialistSchemaHasNoPii() {
        Map<String, Object> properties = properties("PublicSpecialistResponse");
        assertThat(properties).containsKeys("id", "staffCode", "fullName");
        assertThat(properties).doesNotContainKeys("phone", "phoneNumber", "email");
    }

    @Test
    @DisplayName("Calendar settings request/response document specialistSelectionMode NONE|OPTIONAL")
    void settingsSchemasDocumentSelectionMode() {
        assertSelectionMode(properties("CalendarSettingsRequest"));
        assertSelectionMode(properties("CalendarSettingsResponse"));
    }

    @Test
    @DisplayName("Appointment schemas document the requested provider fields")
    void appointmentSchemasDocumentRequestedProvider() {
        Map<String, Object> createRequest = properties("CreateAppointmentRequest");
        assertThat(createRequest).containsKey("requestedProviderId");

        Map<String, Object> response = properties("AppointmentResponse");
        assertThat(response).containsKeys(
                "requestedProviderId", "requestedProviderCode", "requestedProviderName");
    }

    @Test
    @DisplayName("createAppointment documents APPT_016 and APPT_017 specialist errors")
    void createAppointmentDocumentsSpecialistErrors() {
        Map<String, Object> post = operation(paths(), "/api/v1/public/appointments", "post");
        Map<String, Object> responses = map(post.get("responses"));
        Map<String, Object> badRequest = map(responses.get("400"));
        assertThat(badRequest).as("POST createAppointment documents 400").isNotNull();
        String description = String.valueOf(badRequest.get("description"));
        assertThat(description).contains("APPT_016", "APPT_017");
    }

    private static void assertSelectionMode(Map<String, Object> properties) {
        Map<String, Object> mode = map(properties.get("specialistSelectionMode"));
        assertThat(mode).as("specialistSelectionMode property").isNotNull();
        assertThat(list(mode.get("enum"))).contains("NONE", "OPTIONAL");
    }

    private static String nameOf(Object parameter) {
        return String.valueOf(map(parameter).get("name"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> properties(String schemaName) {
        Map<String, Object> components = map(document.get("components"));
        Map<String, Object> schemas = map(components.get("schemas"));
        Map<String, Object> schema = map(schemas.get(schemaName));
        assertThat(schema).as("schema %s", schemaName).isNotNull();
        return map(schema.get("properties"));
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
