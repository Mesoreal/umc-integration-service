package ru.provless.integration.order;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.provless.integration.chat.DepartmentRequests;
import ru.provless.integration.chat.OutboundEvent;
import ru.provless.integration.chatwoot.ChatwootClient;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/**
 * A placed order reached the managers' side as the user's message (orders/plan-manager.md §2.1): the request goes to sales, to the
 * client's personal manager when they work there, and gets a note with the whole order. Once per order. Runs on the connector's
 * thread, in order with the user's messages.
 */
@Slf4j
@Service
public class OrderRouting {

    static final String SALES = "sales";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Moscow"));

    private final DepartmentRequests requests;
    private final ChatwootClient chatwoot;
    private final CatalogOrdersClient catalog;
    private final ChatOrderRepository routed;

    public OrderRouting(DepartmentRequests requests, ChatwootClient chatwoot, CatalogOrdersClient catalog, ChatOrderRepository routed) {
        this.requests = requests;
        this.chatwoot = chatwoot;
        this.catalog = catalog;
        this.routed = routed;
    }

    public void placed(UUID userId, OutboundEvent.Order order) {
        if (order.id() == null || routed.existsById(order.id())) {
            return;
        }
        long conversationId = requests.moveTo(SALES, userId);
        chatwoot.createPrivateNote(conversationId, note(order), null);
        routed.save(new ChatOrder(order.id(), userId, order.number(), conversationId));
        log.info("Order {} of userId={} is in conversation {} of sales", order.number(), userId, conversationId);
    }

    /** The whole order from catalog-service; it does not answer — what the card has, the rest is in the order panel. */
    String note(OutboundEvent.Order order) {
        StringBuilder note = new StringBuilder("🛒 Заказ № ").append(order.number()).append(" · ")
                .append(STAMP.format(Instant.now())).append('\n');
        try {
            JsonNode whole = catalog.order(order.id());
            JsonNode buyer = whole.path("buyer");
            JsonNode o = whole.path("order");
            line(note, "Покупатель", join(text(buyer, "full_name"), text(buyer, "phone")));
            JsonNode org = o.path("organization");
            if (org.isObject()) {
                line(note, "Организация", join(text(org, "name"), text(org, "inn") == null ? null : "ИНН " + text(org, "inn")));
            }
            line(note, "Адрес", text(o, "delivery_address"));
            JsonNode recipient = o.path("delivery_recipient");
            if (recipient.isObject()) {
                line(note, "Получатель", join(text(recipient, "name"), text(recipient, "phone")));
            }
            line(note, "Комментарий", text(o, "comment"));
            note.append('\n');
            int i = 1;
            for (JsonNode item : o.path("items")) {
                note.append(i++).append(". ").append(text(item, "name"));
                if (text(item, "article") != null) {
                    note.append(" (").append(text(item, "article")).append(')');
                }
                note.append(" — ").append(item.path("quantity").asInt()).append(' ')
                        .append(text(item, "unit") == null ? "шт" : text(item, "unit")).append(" × ")
                        .append(money(item.path("price").path("amount").asText())).append(" = ")
                        .append(money(item.path("line_total").path("amount").asText())).append(" ₽\n");
            }
            // a blank line: Chatwoot renders notes as Markdown, without it the total joins the numbered list
            note.append("\nИтого: ").append(money(o.path("total").path("amount").asText())).append(" ₽ (")
                    .append(o.path("items_count").asInt()).append(" шт.)\n");
        } catch (RuntimeException e) {
            log.warn("Order {} not read from catalog-service, the note is short: {}", order.number(), e.getMessage());
            note.append(order.positionsCount()).append(" поз. на ").append(money(order.total().amount())).append(" ₽\n");
        }
        return note.append("Статус и доставка — в панели «Заказы клиента».").toString();
    }

    public static String money(String amount) {
        DecimalFormatSymbols symbols = DecimalFormatSymbols.getInstance(Locale.forLanguageTag("ru"));
        symbols.setGroupingSeparator(' ');
        return new DecimalFormat("#,##0.00", symbols).format(new BigDecimal(amount));
    }

    private static void line(StringBuilder note, String label, String value) {
        if (value != null && !value.isBlank()) {
            note.append(label).append(": ").append(value).append('\n');
        }
    }

    static String join(String a, String b) {
        return a == null ? b : b == null ? a : a + ", " + b;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNull() || value.isMissingNode() || value.asText().isBlank() ? null : value.asText();
    }
}
