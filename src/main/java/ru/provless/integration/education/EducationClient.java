package ru.provless.integration.education;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;

/** education-service's internal API: the schedule and the registrations, both ways (education/task-site.md §4). */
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
