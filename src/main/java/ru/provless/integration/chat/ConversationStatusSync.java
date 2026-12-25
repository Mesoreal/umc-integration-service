package ru.provless.integration.chat;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Once after the start: is the current request of every user open (contract §14.1). Chats older than the event would otherwise
 * never learn that their request is closed. chat-service ignores what it knows already.
 */
@Slf4j
@Component
public class ConversationStatusSync {

    private final ChatConversationRepository conversations;
    private final ChatInboundPublisher inbound;
    private final boolean enabled;

    public ConversationStatusSync(ChatConversationRepository conversations, ChatInboundPublisher inbound,
                                  @Value("${chatwoot.enabled:false}") boolean enabled) {
        this.conversations = conversations;
        this.inbound = inbound;
        this.enabled = enabled;
    }

    @Scheduled(initialDelayString = "${chatwoot.chat.poll-initial-delay}")
    public void sendAll() {
        if (!enabled) {
            return;
        }
        List<Long> ids = conversations.currentIds();
        for (Long id : ids) {
            // read again right before sending: a new request may have started meanwhile
            conversations.findById(id).filter(ChatConversation::isCurrent)
                    .ifPresent(c -> inbound.send(new InboundEvents.ConversationStatus(c.getUserId(), c.isOpen())));
        }
        log.debug("Conversation status of {} current requests sent to chat-service", ids.size());
    }
}
