package ru.provless.integration.education;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import ru.provless.integration.chat.ChatConnectorTestBase;

import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The managers' panel «Обучение» (education/plan-online.md §5); education-service is the Chatwoot WireMock too. */
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "manager-panel.key=panel-secret",
        "manager-panel.url=https://app-test.mesoreal.ru/manager-panel/orders"
})
class EducationPanelIT extends ChatConnectorTestBase {

    @DynamicPropertySource
    static void education(DynamicPropertyRegistry registry) {
        registry.add("education-service.base-url", chatwoot::baseUrl);
    }

    @Autowired MockMvc mvc;

    private final UUID user = UUID.randomUUID();
    private final UUID course = UUID.randomUUID();

    @BeforeEach
    void stubs() {
        chatwoot.stubFor(post(ACCOUNT + "/conversations/30/messages").willReturn(okJson("{\"id\":700,\"created_at\":1793490000}")));
    }

    @Test
    void thePage_andTheKey() throws Exception {
        mvc.perform(request(HttpMethod.GET, "/manager-panel/api/education?user_id=" + user)).andExpect(status().isUnauthorized());
        mvc.perform(request(HttpMethod.GET, "/manager-panel/education?key=x")).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/education/access")));
    }

    @Test
    void coursesAndRegistrations_openAccess_notedInTheConversation_refusalPassedOn() throws Exception {
        chatwoot.stubFor(get(urlPathEqualTo("/internal/education/access")).withQueryParam("user_id", equalTo(user.toString()))
                .willReturn(okJson("{\"courses\":[{\"course_id\":\"" + course + "\",\"title\":\"Ботулинотерапия\",\"published\":true,"
                        + "\"is_free\":false,\"price\":{\"amount\":\"12000.00\",\"currency\":\"RUB\"},\"access\":\"requested\",\"source\":\"app\"}]}")));
        chatwoot.stubFor(get(urlPathEqualTo("/internal/education/registrations")).withQueryParam("user_id", equalTo(user.toString()))
                .willReturn(okJson("{\"items\":[{\"id\":\"r1\",\"kind\":\"session\",\"status\":\"confirmed\",\"title\":\"Мезотерапия\"}]}")));
        api("GET", "/education?user_id=" + user, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.courses[0].access").value("requested"))
                .andExpect(jsonPath("$.registrations[0].status").value("confirmed"));

        // the registrations are down: the accesses still come
        chatwoot.stubFor(get(urlPathEqualTo("/internal/education/registrations")).willReturn(aResponse().withStatus(503)));
        api("GET", "/education?user_id=" + user, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.courses[0].title").value("Ботулинотерапия"))
                .andExpect(jsonPath("$.registrations").value(org.hamcrest.Matchers.nullValue()));

        chatwoot.stubFor(put("/internal/education/access").willReturn(okJson("{\"course_id\":\"" + course + "\",\"title\":\"Ботулинотерапия\","
                + "\"access\":\"open\",\"source\":\"app\",\"opened_by\":\"Ольга\"}")));
        api("PUT", "/education/access", "{\"user_id\":\"" + user + "\",\"course_id\":\"" + course + "\",\"status\":\"open\","
                + "\"agent_name\":\"Ольга\",\"conversation_id\":30}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.access").value("open"));
        chatwoot.verify(putRequestedFor(urlEqualTo("/internal/education/access")).withRequestBody(equalToJson(
                "{\"user_id\":\"" + user + "\",\"course_id\":\"" + course + "\",\"status\":\"open\",\"by\":\"Ольга\"}")));
        chatwoot.verify(postRequestedFor(urlEqualTo(ACCOUNT + "/conversations/30/messages"))
                .withRequestBody(matchingJsonPath("$.private", equalTo("true")))
                .withRequestBody(containing("Ольга: доступ к видеокурсу «Ботулинотерапия» открыт")));

        chatwoot.stubFor(put("/internal/education/access").willReturn(aResponse().withStatus(400).withHeader("Content-Type", "application/json")
                .withBody("{\"error_code\":\"VALIDATION_ERROR\",\"message\":\"Nothing to close\"}")));
        api("PUT", "/education/access", "{\"user_id\":\"" + user + "\",\"course_id\":\"" + course + "\",\"status\":\"closed\",\"conversation_id\":30}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error_code").value("VALIDATION_ERROR"));
        chatwoot.verify(1, postRequestedFor(urlEqualTo(ACCOUNT + "/conversations/30/messages")));
    }

    private ResultActions api(String method, String path, String body) throws Exception {
        var request = request(HttpMethod.valueOf(method), "/manager-panel/api" + path).header("X-Panel-Key", "panel-secret");
        if (body != null) {
            request.contentType("application/json").content(body);
        }
        return mvc.perform(request);
    }
}
