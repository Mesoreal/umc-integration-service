package ru.provless.integration.education;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import ru.provless.integration.chat.ChatConversations;
import ru.provless.integration.chatwoot.ChatwootClient;
import ru.provless.integration.profile.ContactInfo;
import ru.provless.integration.profile.ProfileServiceClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The exchange between the site and education-service (education/task-site.md §4): the schedule every 5 minutes, registrations every
 * minute — ours to the site, the changes of all of them back, deleted accounts to anonymize. education-service keeps what is sent and
 * how far the changes are read, so a failure on either side only waits for the next round. Both answers go through as they are.
 */
@Slf4j
@Component
public class EducationSiteSync {

    /** The site will never take it; any other answer (its method is not there yet, a failure) is tried again. */
    private static final Set<String> REFUSALS = Set.of("event_not_found", "invalid_body");
    private static final int NAME_MAX = 100;
    private static final int PAYER_MAX = 500;
    private static final int PAGE = 200;
    private static final int MAX_PAGES = 50;

    private final EducationClient education;
    private final ProfileServiceClient profiles;
    private final ChatConversations conversations;
    private final ChatwootClient chatwoot;
    private final boolean chatwootEnabled;
    private final boolean enabled;
    private final RestClient site;
    private final ObjectMapper json = new ObjectMapper();

    /** Of the schedule education-service took; in memory: after a restart it is sent once more. */
    private String etag;

    public EducationSiteSync(EducationClient education, ProfileServiceClient profiles, ChatConversations conversations, ChatwootClient chatwoot,
                             @Value("${site.url:}") String url, @Value("${site.token:}") String token,
                             @Value("${site.education:false}") boolean on, @Value("${chatwoot.enabled:false}") boolean chatwootEnabled) {
        this.education = education;
        this.profiles = profiles;
        this.conversations = conversations;
        this.chatwoot = chatwoot;
        this.chatwootEnabled = chatwootEnabled;
        this.enabled = on && !url.isBlank() && !token.isBlank();
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(20));
        this.site = RestClient.builder().baseUrl(url.isBlank() ? "http://localhost" : url.replaceAll("/+$", "")).requestFactory(factory)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .defaultHeader(HttpHeaders.USER_AGENT, "integration-service").build();
        log.info("Education exchange with the site: enabled={}", enabled);
    }

    @Scheduled(initialDelayString = "${education-service.initial-delay}", fixedDelayString = "${education-service.schedule-interval}")
    public void schedule() {
        step("schedule", () -> {
            ResponseEntity<byte[]> answer = site.get().uri("/api/app/education/").headers(h -> {
                if (etag != null) {
                    h.set(HttpHeaders.IF_NONE_MATCH, etag);
                }
            }).retrieve().toEntity(byte[].class);
            if (answer.getStatusCode().isSameCodeAs(HttpStatus.NOT_MODIFIED)) {
                return;
            }
            education.replaceSchedule(answer.getBody());
            etag = answer.getHeaders().getFirst(HttpHeaders.ETAG);
            log.debug("Schedule of the site handed to education-service: {} bytes", answer.getBody() == null ? 0 : answer.getBody().length);
        });
    }

    @Scheduled(initialDelayString = "${education-service.initial-delay}", fixedDelayString = "${education-service.registrations-interval}")
    public void registrations() {
        step("registrations to the site", this::send);
        step("registrations from the site", this::receive);
        step("anonymization", this::anonymize);
    }

    private void send() {
        for (JsonNode registration : education.unsent()) {
            UUID id = UUID.fromString(registration.path("id").asText());
            UUID userId = UUID.fromString(registration.path("user_id").asText());
            Optional<ContactInfo> contact = profiles.findContactInfo(userId);
            if (contact.isEmpty() || contact.get().phone() == null) {
                log.warn("Registration {} of userId={} waits: no phone in the profile", id, userId);
                continue;
            }
            String refusal = post(body(registration, contact.get()));
            education.siteAnswer(id, refusal);
            if (refusal == null) {
                log.info("Registration {} handed to the site", id);
            } else {
                log.error("The site refused registration {}: {}", id, refusal);
                noteRefusal(userId, registration);
            }
        }
    }

    private Map<String, Object> body(JsonNode registration, ContactInfo contact) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uid", registration.path("id").asText());
        body.put("event_id", registration.path("event_id").asLong());
        body.put("created_at", registration.path("created_at").asText());
        body.put("name", contact.fullName() == null || contact.fullName().isBlank() ? "Имя не указано" : cut(contact.fullName(), NAME_MAX));
        body.put("phone", contact.phone());
        body.put("email", null);
        body.put("payer", registration.hasNonNull("payer") ? cut(registration.path("payer").asText(), PAYER_MAX) : null);
        body.put("waitlist", registration.path("waitlist").asBoolean());
        return body;
    }

    /** @return the site's code of a final refusal, null when it has the registration (201, or 200 — had it already) */
    private String post(Map<String, Object> body) {
        try {
            postBytes("/api/app/event-registrations/", body);
            return null;
        } catch (RestClientResponseException e) {
            String code = code(e);
            if (e.getStatusCode().is4xxClientError() && code != null && REFUSALS.contains(code)) {
                return code;
            }
            throw e;
        }
    }

    private void receive() {
        String cursor = education.cursor();
        for (int page = 0; page < MAX_PAGES; page++) {
            String from = cursor;
            byte[] answer = site.get().uri(b -> {
                b.path("/api/app/event-registrations/").queryParam("limit", PAGE);
                return from == null ? b.build() : b.queryParam("after", "{after}").build(from);
            }).retrieve().body(byte[].class);
            JsonNode changes = read(answer);
            if (changes.path("items").isEmpty()) {
                return;
            }
            education.applyChanges(answer);
            cursor = changes.path("cursor").asText(null);
            if (!changes.path("has_more").asBoolean() || cursor == null || cursor.equals(from)) {
                return;
            }
        }
    }

    private void anonymize() {
        List<UUID> uids = education.toAnonymize();
        if (!uids.isEmpty()) {
            postBytes("/api/app/event-registrations/anonymize/", Map.of("uids", uids));
            education.anonymized(uids);
            log.info("The site anonymized registrations of deleted accounts: {}", uids.size());
        }
    }

    /** No deal in amoCRM comes of it: the manager has to make one. */
    private void noteRefusal(UUID userId, JsonNode registration) {
        if (!chatwootEnabled) {
            return;
        }
        try {
            conversations.existing(userId).ifPresent(request -> chatwoot.createPrivateNote(request.getConversationId(),
                    "⚠️ Сайт не принял заявку на «" + registration.path("title").asText() + "», "
                            + RegistrationRouting.day(registration.path("start_date").asText())
                            + ": сделки в amoCRM нет. Заведите её через «Новую запись» на сайте.", null));
        } catch (RuntimeException e) {
            log.warn("The refusal of registration {} is not noted: {}", registration.path("id").asText(), e.getMessage());
        }
    }

    private void step(String what, Runnable work) {
        if (!enabled) {
            return;
        }
        try {
            work.run();
        } catch (RestClientResponseException e) {
            // an error page is not worth the log: the code is
            log.warn("Education, {}: answered {}, next round", what, e.getStatusCode().value());
        } catch (RuntimeException e) {
            log.warn("Education, {}: {}, next round", what, e.getMessage());
        }
    }

    /** As bytes: an object is sent chunked, without Content-Length, and the site (Django behind uWSGI) sees an empty body. */
    private void postBytes(String uri, Map<String, Object> body) {
        try {
            site.post().uri(uri).contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsBytes(body)).retrieve().toBodilessEntity();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String code(RestClientResponseException e) {
        try {
            return json.readTree(e.getResponseBodyAsByteArray()).path("error").asText(null);
        } catch (IOException notJson) {
            return null;
        }
    }

    private JsonNode read(byte[] body) {
        try {
            return json.readTree(body == null ? new byte[0] : body);
        } catch (IOException e) {
            throw new UncheckedIOException("Unreadable answer of the site", e);
        }
    }

    private static String cut(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
