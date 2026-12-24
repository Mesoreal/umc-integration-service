package ru.provless.integration.education;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ru.provless.integration.chat.DepartmentRequests;
import ru.provless.integration.chat.OutboundEvent;
import ru.provless.integration.chatwoot.ChatwootClient;
import ru.provless.integration.order.OrderRouting;
import ru.provless.integration.profile.ContactInfo;
import ru.provless.integration.profile.ProfileServiceClient;

import java.util.Map;
import java.util.UUID;

/**
 * A registration for a course date (education/plan.md §4) or a request for a video course (plan-online.md §5) reached the managers'
 * side as the user's message: the request goes to the training centre and gets a note with what the manager needs to confirm it. Once
 * per registration; on the connector's thread. A repeated request for a video course (after a closed access) is the same card and no
 * new message: {@link EducationNotes} notes it from the event.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RegistrationRouting {

    static final String UMC = "umc";
    private static final Map<String, String> PRICE_TYPES = Map.of("paid", "платно", "paid_with_purchase", "оплата и закупка",
            "purchase_only", "за закупку", "free", "бесплатно");

    private final DepartmentRequests requests;
    private final ChatwootClient chatwoot;
    private final EducationClient education;
    private final ProfileServiceClient profiles;
    private final JdbcTemplate jdbc;

    public void created(UUID userId, OutboundEvent.Registration registration) {
        if (registration.id() == null || Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM chatwoot.chat_registration WHERE registration_id = ?)", Boolean.class, registration.id()))) {
            return;
        }
        long conversationId = requests.moveTo(UMC, userId);
        chatwoot.createPrivateNote(conversationId, note(userId, registration), null);
        jdbc.update("INSERT INTO chatwoot.chat_registration (registration_id, user_id, conversation_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                registration.id(), userId, conversationId);
        log.info("Registration {} of userId={} is in conversation {} of the training centre", registration.id(), userId, conversationId);
    }

    /** What does not answer is left out: the manager still has the course and the dates. */
    String note(UUID userId, OutboundEvent.Registration registration) {
        if (registration.online()) {
            return onlineNote(userId, registration);
        }
        StringBuilder note = new StringBuilder("🎓 Заявка на обучение из приложения\n");
        line(note, "Курс", registration.title());
        line(note, "Даты", registration.dateFrom().equals(registration.dateTo()) ? day(registration.dateFrom())
                : day(registration.dateFrom()) + " – " + day(registration.dateTo()));
        if (registration.waitlist()) {
            note.append("Мест нет — заявка в лист ожидания\n");
        }
        try {
            profiles.findContactInfo(userId).map(RegistrationRouting::contact).ifPresent(c -> line(note, "Клиент", c));
        } catch (RuntimeException e) {
            log.warn("Registration {}: no contact in the note: {}", registration.id(), e.getMessage());
        }
        try {
            JsonNode whole = education.registration(registration.id());
            JsonNode r = whole.path("registration");
            line(note, "Место", text(r, "place"));
            line(note, "Преподаватель", text(r, "teacher"));
            line(note, "Диплом", whole.path("diploma_confirmed").asBoolean() ? "проверен" : "не проверен");
            line(note, "Плательщик", text(r, "payer") == null ? "физлицо или не выбран" : text(r, "payer"));
            line(note, "Стоимость", price(r));
        } catch (RuntimeException e) {
            log.warn("Registration {} not read from education-service, the note is short: {}", registration.id(), e.getMessage());
        }
        return note.append("Статус для клиента меняет сделка в amoCRM: «Успешно реализовано» — «Вы записаны», отказ — запись снята.").toString();
    }

    /** The video course: the price for the invoice, the client, their profile; the access is opened in the panel «Обучение». */
    private String onlineNote(UUID userId, OutboundEvent.Registration registration) {
        StringBuilder note = new StringBuilder("💻 Заявка на видеокурс из приложения\n");
        line(note, "Курс", registration.title());
        line(note, "Стоимость", registration.price() == null ? "в карточке курса не указана" : OrderRouting.money(registration.price().amount()) + " ₽");
        try {
            profiles.findContactInfo(userId).map(RegistrationRouting::contact).ifPresent(c -> line(note, "Клиент", c));
            line(note, "Профиль", "VERIFIED".equals(profiles.findAccessLevel(userId).orElse(null)) ? "подтверждён" : "не подтверждён");
        } catch (RuntimeException e) {
            log.warn("Access {}: no contact in the note: {}", registration.id(), e.getMessage());
        }
        return note.append("Счёт — клиенту сюда, в чат. После оплаты — «Открыть доступ» во вкладке «Обучение» справа; клиент получит пуш, "
                + "карточка в его чате станет «Оплачено».").toString();
    }

    private static String price(JsonNode r) {
        String type = PRICE_TYPES.get(text(r, "price_type"));
        String amount = text(r, "price") == null ? null : OrderRouting.money(text(r, "price")) + " ₽";
        String purchase = text(r, "purchase_amount") == null ? null : "закупка на " + OrderRouting.money(text(r, "purchase_amount")) + " ₽";
        String result = java.util.stream.Stream.of(amount, purchase, type).filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.joining(", "));
        return result.isEmpty() ? "на сайте не указана" : result;
    }

    private static String contact(ContactInfo contact) {
        return java.util.stream.Stream.of(contact.fullName(), contact.phone()).filter(v -> v != null && !v.isBlank())
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /** {@code 2027-01-20} → {@code 20.01.2027}. */
    static String day(String iso) {
        return iso.substring(8) + "." + iso.substring(5, 7) + "." + iso.substring(0, 4);
    }

    private static void line(StringBuilder note, String label, String value) {
        if (value != null && !value.isBlank()) {
            note.append(label).append(": ").append(value).append('\n');
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNull() || value.isMissingNode() || value.asText().isBlank() ? null : value.asText();
    }
}
