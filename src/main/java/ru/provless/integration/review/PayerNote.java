package ru.provless.integration.review;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The note of a payer request: what the client typed, the DaData suggestion they picked and where the two differ. The suggestion came
 * from the client's app, so it is a hint for the manager, not a proof.
 */
final class PayerNote {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private PayerNote() {
    }

    static String of(JsonNode payer, String client) {
        return of(payer, client, false);
    }

    /** {@code repeat} — the request was reopened: the payer is sent again after a rejection, or with a new licence (§17.2). */
    static String of(JsonNode payer, String client, boolean repeat) {
        String type = payer.path("payer_type").asText();
        boolean legal = "LEGAL".equals(type);
        boolean selfEmployed = "SELF_EMPLOYED".equals(type);
        StringBuilder text = new StringBuilder("Плательщик на проверку: ")
                .append(legal ? "организация" : selfEmployed ? "самозанятый" : "ИП").append('\n')
                .append(client).append("\n\n");
        line(text, "Название", text(payer, "name"));
        line(text, "ИНН", text(payer, "inn"));
        if (legal) {
            line(text, "КПП", text(payer, "kpp"));
        }
        line(text, "Адрес", text(payer, "address"));
        String until = text(payer, "license_valid_until");
        line(text, "Лицензия", text(payer, "license_number") == null ? null
                : text(payer, "license_number") + (until == null ? "" : ", до " + LocalDate.parse(until).format(DAY)));
        JsonNode review = payer.path("license_review");
        if ("PENDING".equals(review.path("status").asText(null))) {
            String newUntil = text(review, "license_valid_until");
            text.append("\n⚠ Новая лицензия взамен истёкшей: ").append(orDash(text(review, "license_number")))
                    .append(newUntil == null ? ", бессрочная" : ", до " + LocalDate.parse(newUntil).format(DAY))
                    .append(". Плательщик проверен ранее и остаётся проверенным; решение — только о новой лицензии.\n");
        } else if (repeat) {
            text.append("\n⚠ Повторная отправка после отказа: реквизиты и лицензия заменены клиентом.\n");
        }

        if (selfEmployed) {
            // a self-employed reaches the manager only when the app could not check the INN at the FNS (24.11.2026)
            text.append('\n').append(npd(text(payer, "npd_check")))
                    .append("\nПроверьте статус: https://npd.nalog.ru/check-status/ (ИНН и дату).")
                    .append("\n\nРешение — во вкладке «Проверка документов».");
            return text.toString();
        }
        JsonNode d = payer.path("dadata");
        text.append('\n');
        if (!d.isObject()) {
            return text.append("DaData: нет — клиент ввёл реквизиты вручную, сверьте по ЕГРЮЛ / ЕГРИП.")
                    .append("\n\nРешение — во вкладке «Проверка документов».").toString();
        }
        text.append("DaData (выбрал клиент в подсказке):\n");
        line(text, "Статус", status(d.path("state").path("status").asText(null)));
        line(text, "Название", first(text(d.path("name"), "short_with_opf"), text(d.path("name"), "full_with_opf")));
        line(text, "ИНН", text(d, "inn"));
        line(text, "КПП", text(d, "kpp"));
        line(text, "ОГРН", text(d, "ogrn"));
        line(text, "Адрес", first(text(d.path("address"), "unrestricted_value"), text(d.path("address"), "value")));
        JsonNode management = d.path("management");
        line(text, "Руководитель", text(management, "name") == null ? null
                : text(management, "name") + (text(management, "post") == null ? "" : ", " + text(management, "post")));
        line(text, "ОКВЭД", text(d, "okved"));

        List<String> differs = differences(payer, d, legal);
        text.append('\n').append(differs.isEmpty() ? "Расхождений с введённым нет."
                : "Отличается от введённого: " + String.join(", ", differs) + ".");
        return text.append("\n\nРешение — во вкладке «Проверка документов».").toString();
    }

    static List<String> differences(JsonNode payer, JsonNode d, boolean legal) {
        List<String> differs = new ArrayList<>();
        String name = norm(text(payer, "name"));
        if (name != null && !name.equals(norm(text(d.path("name"), "short_with_opf")))
                && !name.equals(norm(text(d.path("name"), "full_with_opf"))) && !name.equals(norm(text(d.path("name"), "full")))
                && !name.equals(norm(text(d.path("name"), "short")))) {
            differs.add("название");
        }
        if (legal && text(payer, "kpp") != null && text(d, "kpp") != null && !text(payer, "kpp").equals(text(d, "kpp"))) {
            differs.add("КПП");
        }
        String address = norm(text(payer, "address"));
        if (address != null && !address.equals(norm(text(d.path("address"), "value")))
                && !address.equals(norm(text(d.path("address"), "unrestricted_value")))) {
            differs.add("адрес");
        }
        return differs;
    }

    private static String npd(String check) {
        if ("FNS_UNAVAILABLE".equals(check)) {
            return "ФНС (проверка в приложении): сервис ФНС не ответил — статус самозанятого не проверен.";
        }
        return "ФНС: приложение статус самозанятого не проверяло.";
    }

    private static String status(String s) {
        if (s == null) {
            return null;
        }
        return switch (s) {
            case "ACTIVE" -> "действует";
            case "LIQUIDATING" -> "ликвидируется";
            case "LIQUIDATED" -> "ликвидирована";
            case "BANKRUPT" -> "банкротство";
            case "REORGANIZING" -> "в процессе присоединения к другой организации";
            default -> s;
        };
    }

    /** Lower case, letters and digits only: «ООО "Клиника"» equals «ооо «клиника»». */
    static String norm(String s) {
        if (s == null) {
            return null;
        }
        String n = s.toLowerCase(Locale.ROOT).replace('ё', 'е').replaceAll("[^\\p{L}\\p{N}]", "");
        return n.isEmpty() ? null : n;
    }

    private static void line(StringBuilder text, String label, String value) {
        if (value != null) {
            text.append(label).append(": ").append(value).append('\n');
        }
    }

    private static String first(String a, String b) {
        return a != null ? a : b;
    }

    static String text(JsonNode json, String field) {
        JsonNode value = json.path(field);
        return value.isNull() || value.isMissingNode() || value.asText().isBlank() ? null : value.asText();
    }

    private static String orDash(String s) {
        return s == null || s.isBlank() ? "—" : s;
    }
}
