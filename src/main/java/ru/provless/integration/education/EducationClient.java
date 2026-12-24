package ru.provless.integration.education;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

/**
 * education-service's internal API: the schedule and the registrations, both ways (education/task-site.md §4); the accesses to the video
 * courses for the panel «Обучение» (plan-online.md §5).
 */
@Component
public class EducationClient {

    private final RestClient client;
    private final ObjectMapper json = new ObjectMapper();

    public EducationClient(@Value("${education-service.base-url}") String baseUrl, @Value("${internal.api-key}") String internalApiKey) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeader("X-Internal-Auth", internalApiKey).defaultHeader("User-Agent", "integration-service").build();
    }

    /** {@code {registration, diploma_confirmed}}. */
    public JsonNode registration(UUID id) {
        return get("/internal/education/registrations/{id}", id);
    }

    // ─── the panel «Обучение» ────────────────────────────────────────────────

    /** {@code {courses: [{course_id, title, published, is_free, price, access, source, requested_at, opened_at, opened_by}]}}. */
    public JsonNode accessPanel(UUID userId) {
        return refusable(() -> get("/internal/education/access?user_id={id}", userId));
    }

    /** «Мои курсы» of the client (§17.8.8): {@code {items: [...]}}. */
    public JsonNode registrationsOf(UUID userId) {
        return refusable(() -> get("/internal/education/registrations?user_id={id}", userId));
    }

    /** @param status {@code open} or {@code closed}; {@code by} — the agent's name for {@code opened_by} */
    public JsonNode setAccess(UUID userId, UUID courseId, String status, String by) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user_id", userId);
        body.put("course_id", courseId);
        body.put("status", status);
        body.put("by", by);
        return refusable(() -> read(client.put().uri("/internal/education/access").contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(byte[].class)));
    }

    /** education-service's refusal (4xx) with its answer ({@code {error_code, message}}), to pass on to the panel as it is. */
    public static class Refused extends RuntimeException {
        private final int status;
        private final String body;

        Refused(int status, String body) {
            super("education-service: " + status);
            this.status = status;
            this.body = body;
        }

        public int status() {
            return status;
        }

        public String body() {
            return body;
        }
    }

    private static JsonNode refusable(java.util.function.Supplier<JsonNode> call) {
        try {
            return call.get();
        } catch (HttpClientErrorException e) {
            throw new Refused(e.getStatusCode().value(), e.getResponseBodyAsString());
        }
    }

    void replaceSchedule(byte[] siteAnswer) {
        put("/internal/education/schedule", siteAnswer);
    }

    /** Registrations from the app the site has not got yet, oldest first. */
    List<JsonNode> unsent() {
        return list(get("/internal/education/registrations/unsent").path("items"));
    }

    /** @param refusal the site's code when it will never take the registration; null — it took it */
    void siteAnswer(UUID id, String refusal) {
        post("/internal/education/registrations/{id}/site-answer", Collections.singletonMap("refusal", refusal), id);
    }

    String cursor() {
        return get("/internal/education/registrations/cursor").path("cursor").asText(null);
    }

    /** A page of the site's changes as it is, with its cursor. */
    void applyChanges(byte[] siteAnswer) {
        put("/internal/education/registrations/changes", siteAnswer);
    }

    List<UUID> toAnonymize() {
        return list(get("/internal/education/anonymize").path("uids")).stream().map(n -> UUID.fromString(n.asText())).toList();
    }

    void anonymized(Collection<UUID> uids) {
        post("/internal/education/anonymized", Collections.singletonMap("uids", uids));
    }

    private JsonNode get(String uri, Object... vars) {
        return read(client.get().uri(uri, vars).retrieve().body(byte[].class));
    }

    private void put(String uri, byte[] body) {
        client.put().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
    }

    private void post(String uri, Object body, Object... vars) {
        client.post().uri(uri, vars).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
    }

    private JsonNode read(byte[] body) {
        try {
            return json.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException("Unreadable answer of education-service", e);
        }
    }

    private static List<JsonNode> list(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).toList();
    }
}
