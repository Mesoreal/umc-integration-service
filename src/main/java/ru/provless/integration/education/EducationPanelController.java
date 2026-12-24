package ru.provless.integration.education;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.provless.integration.chatwoot.ChatwootClient;

import java.util.UUID;

/**
 * The managers' panel «Обучение» (plan-online.md §5), a tab of the Chatwoot conversation like «Заказы клиента»: the client's video
 * courses with their accesses and the buttons «Открыть доступ» / «Закрыть», below — the registrations for course dates, read only. The
 * API passes the manager's command to education-service and notes it in the conversation; who did it — the agent's name Chatwoot gave
 * the page. The key of the API is {@code X-Panel-Key} (ManagerPanelKeyFilter).
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class EducationPanelController {

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record AccessRequest(UUID userId, UUID courseId, String status, String agentName, Long conversationId) {
    }

    private static final ClassPathResource PAGE = new ClassPathResource("manager-panel/education.html");

    private final EducationClient education;
    private final ChatwootClient chatwoot;
    private final ObjectMapper json = new ObjectMapper();

    /** The page itself; its key stays in the address. Not cached: a new version shows on the next opening. */
    @GetMapping("/manager-panel/education")
    public ResponseEntity<Resource> page() {
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).cacheControl(CacheControl.noStore()).body(PAGE);
    }

    /** {@code {courses: [...], registrations: [...] | null}} — the registrations are the lesser part, their failure does not hide the accesses. */
    @GetMapping("/manager-panel/api/education")
    public JsonNode client(@RequestParam("user_id") UUID userId) {
        ObjectNode answer = json.createObjectNode();
        answer.set("courses", education.accessPanel(userId).path("courses"));
        try {
            answer.set("registrations", education.registrationsOf(userId).path("items"));
        } catch (RuntimeException e) {
            log.warn("Registrations of userId={} not read for the panel: {}", userId, e.getMessage());
            answer.putNull("registrations");
        }
        return answer;
    }

    @PutMapping("/manager-panel/api/education/access")
    public JsonNode access(@RequestBody AccessRequest body) {
        String agent = body.agentName() == null || body.agentName().isBlank() ? "Менеджер" : body.agentName().trim();
        JsonNode course = education.setAccess(body.userId(), body.courseId(), body.status(), agent);
        note(body.conversationId(), agent + ": доступ к видеокурсу «" + course.path("title").asText() + "» "
                + ("open".equals(course.path("access").asText()) ? "открыт" : "закрыт"));
        return course;
    }

    @ExceptionHandler(EducationClient.Refused.class)
    public ResponseEntity<String> refused(EducationClient.Refused e) {
        return ResponseEntity.status(e.status()).contentType(MediaType.APPLICATION_JSON).body(e.body());
    }

    /** For the history of the conversation; the change is made already, a failed note only logged. */
    private void note(Long conversationId, String text) {
        if (conversationId == null) {
            return;
        }
        try {
            chatwoot.createPrivateNote(conversationId, text, null);
        } catch (RuntimeException e) {
            log.warn("Panel note not posted to conversation {}: {}", conversationId, e.getMessage());
        }
    }
}
