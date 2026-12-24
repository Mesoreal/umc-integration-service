package ru.provless.integration.education;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;
import ru.provless.integration.chat.ChatConversations;
import ru.provless.integration.chatwoot.ChatwootClient;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.util.UUID;

/**
 * What the managers learn from education-service's events, as a note in the client's current request. A date was taken off the site
 * and the client's registration went with it: the app told the client. A request for a video course asked again after a closed access
 * (plan-online.md §5): the card in the chat is the same, so no new message reaches them — the note does. Every other status the
 * managers set themselves; the first request for a video course is noted with its message ({@link RegistrationRouting}).
 */
@Slf4j
@Component
public class EducationNotes {

    static final String EXCHANGE = "education";
    static final String QUEUE = "integration.education-notes";

    private final ChatConversations conversations;
    private final ChatwootClient chatwoot;
    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final ObjectMapper json = new ObjectMapper();

    public EducationNotes(ChatConversations conversations, ChatwootClient chatwoot, JdbcTemplate jdbc,
                          @Value("${chatwoot.enabled:false}") boolean enabled) {
        this.conversations = conversations;
        this.chatwoot = chatwoot;
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    @RabbitListener(queues = QUEUE)
    public void onEvent(Message message) {
        JsonNode event;
        try {
            event = json.readTree(message.getBody());
        } catch (IOException e) {
            throw new AmqpRejectAndDontRequeueException("Unreadable education event", e);
        }
        if (!enabled) {
            return;
        }
        String type = event.path("type").asText();
        if ("access.requested".equals(type)) {
            requestedAgain(event);
            return;
        }
        if (!"registration.status_changed".equals(type)
                || !"cancelled".equals(event.path("status").asText()) || !"event_removed".equals(event.path("reason").asText())) {
            return;
        }
        UUID userId = UUID.fromString(event.path("user_id").asText());
        conversations.existing(userId).ifPresentOrElse(
                request -> chatwoot.createPrivateNote(request.getConversationId(), "❌ Занятие «" + event.path("title").asText() + "», "
                        + RegistrationRouting.day(event.path("date_from").asText()) + ", снято с сайта. Запись клиента отменена, приложение "
                        + "сообщило ему об этом.", null),
                () -> log.info("Registration {} of userId={} cancelled with its date: no request to note it in",
                        event.path("registration_id").asText(), userId));
    }

    /** The first request is noted with its chat message; this event is earlier than that, so only a known access is a repeat. */
    private void requestedAgain(JsonNode event) {
        UUID access = UUID.fromString(event.path("access_id").asText());
        UUID userId = UUID.fromString(event.path("user_id").asText());
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM chatwoot.chat_registration WHERE registration_id = ?)",
                Boolean.class, access))) {
            return;
        }
        conversations.existing(userId).ifPresentOrElse(
                request -> chatwoot.createPrivateNote(request.getConversationId(), "💻 Повторная заявка на видеокурс «"
                        + event.path("title").asText() + "»: доступ был закрыт, клиент просит его снова. Счёт — сюда, в чат; после оплаты — "
                        + "«Открыть доступ» во вкладке «Обучение».", null),
                () -> log.info("Access {} of userId={} requested again: no request to note it in", access, userId));
    }

    @Configuration
    static class Queues {
        @Bean
        FanoutExchange educationExchange() {
            return new FanoutExchange(EXCHANGE, true, false);
        }

        @Bean
        Queue integrationEducationNotes() {
            return QueueBuilder.durable(QUEUE).deadLetterExchange("").deadLetterRoutingKey(QUEUE + ".dlq").build();
        }

        @Bean
        Queue integrationEducationNotesDlq() {
            return QueueBuilder.durable(QUEUE + ".dlq").build();
        }

        @Bean
        Binding integrationEducationNotesBinding(FanoutExchange educationExchange) {
            return BindingBuilder.bind(integrationEducationNotes()).to(educationExchange);
        }
    }
}
