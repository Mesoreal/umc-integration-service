package ru.provless.integration.chat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * An event of {@code chat.outbound} (formats: plan-chat-service.md §5). One flat shape for every {@code type}; each type
 * fills its own fields. Unknown fields are ignored, so chat-service can add some without breaking the connector.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record OutboundEvent(String type, UUID eventId, UUID userId,
                            // message.created / edited / deleted
                            UUID messageId, Long seq, String text, List<File> attachments, UUID replyToId,
                            String replyToExternalId, String externalId, String previousText,
                            Instant createdAt, Instant editedAt, Instant deletedAt,
                            // client.read / client.delivered
                            Long upToSeq, String upToExternalId, Instant at,
                            // client.typing
                            Boolean isTyping,
                            // message.created of a placed order
                            Order order,
                            // message.created of a registration for a course date
                            Registration registration) {

    /**
     * The registration card of the user's message (education/plan.md §4); dates are {@code YYYY-MM-DD}. {@code kind} — {@code session}
     * (null before 24.12.2026) or {@code online}: a request for a video course (plan-online.md §5) with a {@code price} and no dates.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Registration(UUID id, String kind, String title, String dateFrom, String dateTo, boolean waitlist, Money price) {
        public boolean online() {
            return "online".equals(kind);
        }
    }

    /** The order card of the user's message (orders/plan-manager.md §2.1). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Order(UUID id, long number, String status, int positionsCount, Money total) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Money(String amount, String currency) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    /** {@code link} — chat-service's signed address of the file for the managers; null when it is not configured. */
    public record File(UUID fileId, String name, String mimeType, long size, String bucket, String objectKey, String link) {
    }
}
