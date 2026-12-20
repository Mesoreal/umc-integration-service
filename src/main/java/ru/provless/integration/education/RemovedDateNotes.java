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

import java.io.IOException;
import java.util.UUID;

/**
 * A date was taken off the site and the client's registration went with it: the app told the client, the managers learn it from a note
 * in the client's current request. Every other status the managers set themselves.
 */
@Slf4j
@Component
public class RemovedDateNotes {

    static final String EXCHANGE = "education";
    static final String QUEUE = "integration.education-notes";

    private final ChatConversations conversations;
    private final ChatwootClient chatwoot;
    private final boolean enabled;
    private final ObjectMapper json = new ObjectMapper();

    public RemovedDateNotes(ChatConversations conversations, ChatwootClient chatwoot, @Value("${chatwoot.enabled:false}") boolean enabled) {
        this.conversations = conversations;
        this.chatwoot = chatwoot;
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
        if (!enabled || !"registration.status_changed".equals(event.path("type").asText())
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
