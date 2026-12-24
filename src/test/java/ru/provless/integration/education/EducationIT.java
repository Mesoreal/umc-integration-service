package ru.provless.integration.education;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import ru.provless.integration.chat.ChatConnectorTestBase;
import ru.provless.integration.chat.ChatOutboundHandler;
import ru.provless.integration.chat.OutboundEvent;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;

/**
 * Registrations for course dates: the request in the training centre («Приложение — УМЦ» = inbox 7 in the tests) and the exchange with
 * the site. The site, education-service, profile-service and Chatwoot are one WireMock.
 */
@TestPropertySource(properties = {"site.token=site-token", "site.education=true", "education-service.initial-delay=PT1H"})
class EducationIT extends ChatConnectorTestBase {

    private static final String UNSENT = "/internal/education/registrations/unsent";
    private static final String CHANGES = "/internal/education/registrations/changes";
    private static final String SITE = "/api/app/event-registrations/";

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        // catalog-service too: this context may take an order message of OrderRoutingIT from the shared queue
        for (String service : new String[]{"site.url", "education-service.base-url", "profile-service.base-url", "catalog-service.base-url"}) {
            registry.add(service, chatwoot::baseUrl);
        }
    }

    @Autowired
    ChatOutboundHandler handler;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    EducationSiteSync sync;
    @Autowired
    EducationNotes notes;

    private final UUID user = UUID.randomUUID();
    private final UUID registration = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        jdbc.update("TRUNCATE chatwoot.chat_registration, chatwoot.personal_manager");
        jdbc.update("INSERT INTO chatwoot.chat_conversation (conversation_id, user_id, contact_id, inbox_id, status, current) "
                + "VALUES (30, ?, 42, 7, 'open', true)", user);
        chatwoot.stubFor(get(ACCOUNT + "/conversations/30").willReturn(okJson(
                "{\"id\":30,\"inbox_id\":7,\"status\":\"open\",\"meta\":{},\"contact_inbox\":{\"source_id\":\"" + user + "\"}}")));
        chatwoot.stubFor(post(ACCOUNT + "/conversations/30/messages").willReturn(okJson("{\"id\":500,\"created_at\":1793490000}")));
        chatwoot.stubFor(post(ACCOUNT + "/conversations/30/assignments").willReturn(okJson("{}")));
        chatwoot.stubFor(get("/internal/profiles/" + user + "/contact-info")
                .willReturn(okJson("{\"phone\":\"+79990000001\",\"fullName\":\"Иванова Анна\"}")));
    }

    // ─── the managers ───────────────────────────────────────────────────────

    @Test
    void registration_inTheTrainingCentre_personalManager_note_once() throws Exception {
        jdbc.update("INSERT INTO chatwoot.personal_manager (directus_id, user_id, agent_id, agent_name, notified) VALUES (?, ?, 7, 'Ольга', true)",
                UUID.randomUUID(), user);
        chatwoot.stubFor(get(ACCOUNT + "/inbox_members/7").willReturn(okJson("{\"payload\":[{\"id\":7,\"name\":\"Ольга\"}]}")));
        chatwoot.stubFor(get("/internal/education/registrations/" + registration).willReturn(okJson("""
                {"registration":{"place":"Мещанская ул., 1","teacher":"Бугрова С. В.","payer":"ООО «Клиника», ИНН 7700000000","price_type":
                 "paid_with_purchase","price":25000.00,"purchase_amount":5000.00},"diploma_confirmed":true}""")));
        UUID message = UUID.randomUUID();
        // not through the queue: the other tests' contexts listen to it too and do not know these services
        handler.handle(message(message), false);
        handler.handle(message(message), true);

        String messages = ACCOUNT + "/conversations/30/messages";
        chatwoot.verify(1, postRequestedFor(urlEqualTo(messages)).withRequestBody(
                matchingJsonPath("$.content", equalTo("🎓 Заявка на обучение: «Мезотерапия», 20–22 января"))));
        chatwoot.verify(postRequestedFor(urlEqualTo(ACCOUNT + "/conversations/30/assignments")).withRequestBody(equalToJson("{\"assignee_id\":7}")));
        chatwoot.verify(1, postRequestedFor(urlEqualTo(messages)).withRequestBody(matchingJsonPath("$.private", equalTo("true")))
                .withRequestBody(containing("Даты: 20.01.2027 – 22.01.2027")).withRequestBody(containing("Мест нет"))
                .withRequestBody(containing("Клиент: Иванова Анна, +79990000001")).withRequestBody(containing("Диплом: проверен"))
                .withRequestBody(containing("Плательщик: ООО «Клиника», ИНН 7700000000"))
                .withRequestBody(containing("Стоимость: 25 000,00 ₽, закупка на 5 000,00 ₽, оплата и закупка")));
    }

    @Test
    void servicesDown_shortNote() throws Exception {
        chatwoot.stubFor(get("/internal/education/registrations/" + registration).willReturn(aResponse().withStatus(503)));
        chatwoot.stubFor(get("/internal/profiles/" + user + "/contact-info").willReturn(aResponse().withStatus(503)));
        handler.handle(message(UUID.randomUUID()), false);
        chatwoot.verify(postRequestedFor(urlEqualTo(ACCOUNT + "/conversations/30/messages"))
                .withRequestBody(matchingJsonPath("$.private", equalTo("true"))).withRequestBody(containing("Курс: Мезотерапия")));
    }

    @Test
    void dateTakenOffTheSite_noted_otherCancellations_not() {
        notes.onEvent(event("cancelled", "\"event_removed\""));
        notes.onEvent(event("cancelled", "null"));
        notes.onEvent(event("confirmed", "null"));
        chatwoot.verify(1, postRequestedFor(urlEqualTo(ACCOUNT + "/conversations/30/messages"))
                .withRequestBody(containing("Занятие «Мезотерапия», 20.01.2027, снято с сайта")));
    }

    @Test
    void videoCourseRequest_noteWithPriceClientAndProfile_repeatNotedFromTheEvent() throws Exception {
        chatwoot.stubFor(get("/internal/profiles/" + user + "/access").willReturn(okJson("{\"access_level\":\"VERIFIED\",\"profile_type\":\"PHYSICAL\"}")));
        UUID access = UUID.randomUUID();
        handler.handle(mapper.readValue("""
                {"type":"message.created","event_id":"%s","user_id":"%s","message_id":"%s","seq":1,
                 "text":"Заявка на онлайн-курс: «Ботулинотерапия»","attachments":[],"created_at":"2026-12-24T10:00:00Z","order":null,
                 "registration":{"id":"%s","kind":"online","title":"Ботулинотерапия","price":{"amount":"12000.00","currency":"RUB"}}}"""
                .formatted(UUID.randomUUID(), user, UUID.randomUUID(), access), OutboundEvent.class), false);

        String messages = ACCOUNT + "/conversations/30/messages";
        chatwoot.verify(1, postRequestedFor(urlEqualTo(messages)).withRequestBody(
                matchingJsonPath("$.content", equalTo("🎓 Заявка на онлайн-курс: «Ботулинотерапия»"))));
        chatwoot.verify(1, postRequestedFor(urlEqualTo(messages)).withRequestBody(matchingJsonPath("$.private", equalTo("true")))
                .withRequestBody(containing("💻 Заявка на видеокурс из приложения")).withRequestBody(containing("Курс: Ботулинотерапия"))
                .withRequestBody(containing("Стоимость: 12 000,00 ₽")).withRequestBody(containing("Клиент: Иванова Анна, +79990000001"))
                .withRequestBody(containing("Профиль: подтверждён")).withRequestBody(containing("«Открыть доступ» во вкладке «Обучение»")));

        // the same access asked again after a closing: the card is the same, the event brings the note; an unknown access — nothing yet
        String event = """
                {"type":"access.requested","event_id":"%s","access_id":"%s","user_id":"%s","course_id":"c-1","title":"Ботулинотерапия",
                 "is_free":false,"price":"12000.00","status":"requested","source":"app"}""";
        notes.onEvent(new Message(event.formatted(UUID.randomUUID(), UUID.randomUUID(), user).getBytes(StandardCharsets.UTF_8), new MessageProperties()));
        notes.onEvent(new Message(event.formatted(UUID.randomUUID(), access, user).getBytes(StandardCharsets.UTF_8), new MessageProperties()));
        chatwoot.verify(1, postRequestedFor(urlEqualTo(messages)).withRequestBody(containing("Повторная заявка на видеокурс «Ботулинотерапия»")));
    }

    // ─── the site ───────────────────────────────────────────────────────────

    @Test
    void schedule_asItIs_onceUntilItChanges() {
        chatwoot.stubFor(get("/api/app/education/").willReturn(okJson("{\"courses\":[{\"title\":\"Нити\"}]}").withHeader("ETag", "\"v1\"")));
        chatwoot.stubFor(get("/api/app/education/").withHeader("If-None-Match", equalTo("\"v1\"")).willReturn(aResponse().withStatus(304)));
        // not taken — asked again in full
        chatwoot.stubFor(put("/internal/education/schedule").willReturn(aResponse().withStatus(422)));
        sync.schedule();
        chatwoot.stubFor(put("/internal/education/schedule").willReturn(okJson("{}")));
        sync.schedule();
        sync.schedule();
        chatwoot.verify(2, putRequestedFor(urlEqualTo("/internal/education/schedule")).withRequestBody(equalToJson("{\"courses\":[{\"title\":\"Нити\"}]}")));
        chatwoot.verify(2, getRequestedFor(urlEqualTo("/api/app/education/")).withHeader("If-None-Match", absent())
                .withHeader("Authorization", equalTo("Bearer site-token")));
    }

    @Test
    void registrationToTheSite_takenRefusedOrLater() {
        nothingFromTheSite();
        chatwoot.stubFor(get(UNSENT).willReturn(okJson("{\"items\":[" + """
                {"id":"%s","user_id":"%s","event_id":1676,"title":"Мезотерапия","start_date":"2027-01-20","payer":null,"waitlist":true,
                 "created_at":"2026-12-20T10:15:00Z"}""".formatted(registration, user) + "]}")));
        String answer = "/internal/education/registrations/" + registration + "/site-answer";
        chatwoot.stubFor(post(answer).willReturn(aResponse().withStatus(204)));

        // the method is not on the site yet: an HTML 404 is not a refusal
        chatwoot.stubFor(post(SITE).willReturn(aResponse().withStatus(404).withBody("<h1>Not Found</h1>")));
        sync.registrations();
        chatwoot.stubFor(post(SITE).willReturn(aResponse().withStatus(503)));
        sync.registrations();
        chatwoot.verify(0, postRequestedFor(urlEqualTo(answer)));

        chatwoot.stubFor(post(SITE).willReturn(aResponse().withStatus(201)));
        sync.registrations();
        chatwoot.verify(postRequestedFor(urlEqualTo(SITE)).withHeader("Authorization", equalTo("Bearer site-token"))
                .withHeader("Content-Length", matching("[1-9]\\d*")).withRequestBody(equalToJson("""
                        {"uid":"%s","event_id":1676,"created_at":"2026-12-20T10:15:00Z","name":"Иванова Анна","phone":"+79990000001",
                         "email":null,"payer":null,"waitlist":true}""".formatted(registration))));
        chatwoot.verify(1, postRequestedFor(urlEqualTo(answer)).withRequestBody(equalToJson("{\"refusal\":null}")));

        chatwoot.stubFor(post(SITE).willReturn(aResponse().withStatus(404).withBody("{\"error\":\"event_not_found\"}")));
        sync.registrations();
        chatwoot.verify(1, postRequestedFor(urlEqualTo(answer)).withRequestBody(equalToJson("{\"refusal\":\"event_not_found\"}")));
        chatwoot.verify(1, postRequestedFor(urlEqualTo(ACCOUNT + "/conversations/30/messages")).withRequestBody(containing("Сайт не принял заявку")));
    }

    @Test
    void changesFromTheSite_pageByPage_andAnonymization() {
        nothingFromTheSite();
        chatwoot.stubFor(get(UNSENT).willReturn(okJson("{\"items\":[]}")));
        chatwoot.stubFor(get("/internal/education/registrations/cursor").willReturn(okJson("{\"cursor\":\"a+b/=\"}")));
        chatwoot.stubFor(get(urlPathEqualTo(SITE)).withQueryParam("after", equalTo("a+b/="))
                .willReturn(okJson("{\"items\":[{\"uid\":\"1\"}],\"cursor\":\"c2\",\"has_more\":true}")));
        chatwoot.stubFor(get(urlPathEqualTo(SITE)).withQueryParam("after", equalTo("c2"))
                .willReturn(okJson("{\"items\":[{\"uid\":\"2\"}],\"cursor\":\"c3\",\"has_more\":false}")));
        chatwoot.stubFor(put(CHANGES).willReturn(okJson("{\"changed\":1}")));
        chatwoot.stubFor(get("/internal/education/anonymize").willReturn(okJson("{\"uids\":[\"" + registration + "\"]}")));
        chatwoot.stubFor(post(SITE + "anonymize/").willReturn(okJson("{}")));
        chatwoot.stubFor(post("/internal/education/anonymized").willReturn(aResponse().withStatus(204)));

        sync.registrations();

        chatwoot.verify(1, putRequestedFor(urlEqualTo(CHANGES)).withRequestBody(matchingJsonPath("$.cursor", equalTo("c2"))));
        chatwoot.verify(1, putRequestedFor(urlEqualTo(CHANGES)).withRequestBody(matchingJsonPath("$.cursor", equalTo("c3"))));
        String uids = "{\"uids\":[\"" + registration + "\"]}";
        chatwoot.verify(postRequestedFor(urlEqualTo(SITE + "anonymize/")).withRequestBody(equalToJson(uids)));
        chatwoot.verify(postRequestedFor(urlEqualTo("/internal/education/anonymized")).withRequestBody(equalToJson(uids)));
    }

    private void nothingFromTheSite() {
        chatwoot.stubFor(get("/internal/education/registrations/cursor").willReturn(okJson("{\"cursor\":null}")));
        chatwoot.stubFor(get(urlPathEqualTo(SITE)).willReturn(okJson("{\"items\":[],\"cursor\":null,\"has_more\":false}")));
        chatwoot.stubFor(get("/internal/education/anonymize").willReturn(okJson("{\"uids\":[]}")));
    }

    private OutboundEvent message(UUID messageId) throws Exception {
        return mapper.readValue("""
                {"type":"message.created","event_id":"%s","user_id":"%s","message_id":"%s","seq":1,
                 "text":"Заявка на обучение: «Мезотерапия», 20–22 января","attachments":[],"created_at":"2026-12-20T10:00:00Z","order":null,
                 "registration":{"id":"%s","title":"Мезотерапия","date_from":"2027-01-20","date_to":"2027-01-22","waitlist":true}}"""
                .formatted(UUID.randomUUID(), user, messageId, registration), OutboundEvent.class);
    }

    private Message event(String status, String reason) {
        return new Message("""
                {"type":"registration.status_changed","registration_id":"%s","user_id":"%s","status":"%s","reason":%s,"title":"Мезотерапия",
                 "date_from":"2027-01-20"}""".formatted(registration, user, status, reason).getBytes(StandardCharsets.UTF_8), new MessageProperties());
    }
}
