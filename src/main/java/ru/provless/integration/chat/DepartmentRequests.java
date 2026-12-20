package ru.provless.integration.chat;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.provless.integration.chatwoot.ChatwootClient;
import ru.provless.integration.chatwoot.ChatwootInboxMember;
import ru.provless.integration.manager.PersonalManager;
import ru.provless.integration.manager.PersonalManagerRepository;

import java.util.Objects;
import java.util.UUID;

/**
 * The user's request goes to a department because of what they did in the app (an order, a registration for a course): moved there when
 * it is elsewhere, given to the personal manager when they work in that department.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DepartmentRequests {

    private final ChatConversations conversations;
    private final ChatTransfers transfers;
    private final ChatInboxes inboxes;
    private final ChatDepartments departments;
    private final ChatwootClient chatwoot;
    private final PersonalManagerRepository personalManagers;

    /** @return the conversation of the request in the department; safe to repeat */
    public long moveTo(String departmentKey, UUID userId) {
        ChatDepartments.Department department = departments.byKey(departmentKey)
                .orElseThrow(() -> new IllegalStateException("No department «" + departmentKey + "» in chatwoot.chat.departments"));
        long inbox = inboxes.departmentInboxId(department);
        ChatConversation request = conversations.existing(userId)
                .orElseThrow(() -> new IllegalStateException("No request of userId=" + userId));
        if (request.getInboxId() != inbox) {
            transfers.transfer(request, department);
            request = conversations.existing(userId).orElseThrow();
        }
        assignPersonalManager(userId, request, inbox, departmentKey);
        return request.getConversationId();
    }

    /** Not in the department's inbox — it stays as it is (the queue, or who has it). */
    private void assignPersonalManager(UUID userId, ChatConversation request, long inbox, String departmentKey) {
        Long agent = personalManagers.findByUserId(userId).map(PersonalManager::getAgentId).orElse(null);
        if (agent == null || Objects.equals(agent, request.getAssigneeId())) {
            return;
        }
        if (chatwoot.inboxMembers(inbox).stream().map(ChatwootInboxMember::id).noneMatch(agent::equals)) {
            log.info("Personal manager {} of userId={} is not in {}: the request stays in the queue", agent, userId, departmentKey);
            return;
        }
        chatwoot.assign(request.getConversationId(), agent);
    }
}
