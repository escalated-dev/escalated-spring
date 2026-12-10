package dev.escalated.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.AiConnection;
import dev.escalated.models.AiRequest;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.AiConnectionRepository;
import dev.escalated.repositories.AiRequestRepository;
import dev.escalated.services.SettingsService;
import dev.escalated.services.ai.AiSecrets;
import dev.escalated.services.ai.AiSettings;
import dev.escalated.services.ai.FakeAiProvider;
import hostapp.HostApplication;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Admin, Settings, AI assist (docs/ai-assist.md), escalated-laravel's
 * {@code AdminAiAssistSettingsTest}: the settings, connections with their keys encrypted at rest and
 * never shown, Test connection, Fetch models and the usage log. The provider runs on a local port.
 */
@SpringBootTest(classes = HostApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "spring.mail.host=localhost",
    "escalated.ui.enabled=true",
    "escalated.ui.version=build-1",
    "escalated.ui.scripts[0]=/build/app.js",
})
class AdminAiAssistSettingsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PAGE = "/escalated/admin/settings/ai";
    private static final String KEY = "sk-admin-test-77ab3e";

    @Autowired private MockMvc mvc;
    @Autowired private AgentProfileRepository agents;
    @Autowired private AiConnectionRepository connections;
    @Autowired private AiRequestRepository requests;
    @Autowired private AiSettings settings;
    @Autowired private AiSecrets secrets;
    @Autowired private SettingsService settingsStore;
    @Autowired private EscalatedProperties properties;

    private FakeAiProvider provider;
    private String unique;
    private AgentProfile admin;
    private MockHttpSession session;

    @BeforeEach
    void seed() {
        for (String key : AiSettings.KEYS) {
            settingsStore.delete(key);
        }
        connections.deleteAll();
        provider = FakeAiProvider.start();
        unique = "aiadmin" + UUID.randomUUID().toString().substring(0, 8);
        admin = new AgentProfile();
        admin.setName("Admin " + unique);
        admin.setEmail("admin-" + unique + "@example.com");
        admin.setAgent(true);
        admin.setAdmin(true);
        admin = agents.save(admin);
        session = new MockHttpSession();
    }

    @AfterEach
    void stop() {
        provider.close();
    }

    @Test
    void rendersThePageWithEverySettingAtItsDefaultAndNoKey() throws Exception {
        connection("Main", "openai_compatible", provider.url("/v1"), KEY);

        JsonNode props = page();

        JsonNode values = props.get("settings");
        assertThat(values.get("ai_enabled").asBoolean()).isFalse();
        assertThat(values.get("ai_default_connection_id").isNull()).isTrue();
        assertThat(values.get("ai_feature_suggest_reply").asBoolean()).isTrue();
        assertThat(values.get("ai_feature_summarize").asBoolean()).isTrue();
        assertThat(values.get("ai_feature_rewrite").asBoolean()).isTrue();
        assertThat(values.get("ai_instructions").asText()).isEmpty();
        assertThat(values.get("ai_include_internal_notes").asBoolean()).isFalse();
        assertThat(values.get("ai_include_customer_email").asBoolean()).isFalse();
        assertThat(values.get("ai_knowledge_base").asBoolean()).isTrue();
        assertThat(values.get("ai_max_output_tokens").asInt()).isEqualTo(800);
        assertThat(values.get("ai_temperature").asDouble()).isEqualTo(0.3);
        assertThat(values.get("ai_requests_per_minute").asInt()).isEqualTo(10);
        assertThat(values.get("ai_log_content").asBoolean()).isFalse();
        assertThat(values.size()).isEqualTo(13);
        assertThat(props.get("drivers").toString()).isEqualTo("[\"openai_compatible\",\"anthropic\"]");
        JsonNode row = props.get("connections").get(0);
        assertThat(row.get("name").asText()).isEqualTo("Main");
        assertThat(row.get("api_key_set").asBoolean()).isTrue();
        assertThat(row.has("api_key")).isFalse();
        assertThat(props.get("usage").isArray()).isTrue();
        assertThat(props.toString()).doesNotContain(KEY);
    }

    @Test
    void readsConfigAsTheFallbackUntilASettingIsSaved() throws Exception {
        int tokens = properties.getAi().getMaxOutputTokens();
        properties.getAi().setMaxOutputTokens(1234);
        try {
            assertThat(page().get("settings").get("ai_max_output_tokens").asInt()).isEqualTo(1234);
            settings.save(Map.of("ai_max_output_tokens", 500));
            assertThat(page().get("settings").get("ai_max_output_tokens").asInt()).isEqualTo(500);
        } finally {
            properties.getAi().setMaxOutputTokens(tokens);
        }
    }

    @Test
    void savesSettings() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);

        save(post(PAGE), "{\"ai_enabled\":true,\"ai_default_connection_id\":" + main.getId() + ","
                + "\"ai_feature_rewrite\":false,\"ai_instructions\":\"  Be brief.  \",\"ai_include_internal_notes\":\"1\","
                + "\"ai_max_output_tokens\":\"1200\",\"ai_temperature\":0.7,\"ai_requests_per_minute\":30,"
                + "\"ai_log_content\":true}");

        assertThat(errors()).isNull();
        JsonNode values = page().get("settings");
        assertThat(values.get("ai_enabled").asBoolean()).isTrue();
        assertThat(values.get("ai_default_connection_id").asLong()).isEqualTo(main.getId());
        assertThat(values.get("ai_feature_rewrite").asBoolean()).isFalse();
        assertThat(values.get("ai_instructions").asText()).isEqualTo("Be brief.");
        assertThat(values.get("ai_include_internal_notes").asBoolean()).isTrue();
        assertThat(values.get("ai_max_output_tokens").asInt()).isEqualTo(1200);
        assertThat(values.get("ai_temperature").asDouble()).isEqualTo(0.7);
        assertThat(values.get("ai_requests_per_minute").asInt()).isEqualTo(30);
        assertThat(values.get("ai_log_content").asBoolean()).isTrue();
        assertThat(settingsStore.get("ai_enabled")).contains("1");
        assertThat(settingsStore.get("ai_feature_rewrite")).contains("0");

        save(post(PAGE), "{\"ai_default_connection_id\":null}");
        assertThat(page().get("settings").get("ai_default_connection_id").isNull()).isTrue();

        save(post(PAGE), "{\"ai_max_output_tokens\":10,\"ai_temperature\":3,\"ai_requests_per_minute\":0}");
        assertThat(errors()).containsKeys("ai_max_output_tokens", "ai_temperature", "ai_requests_per_minute");
        assertThat(page().get("settings").get("ai_max_output_tokens").asInt()).isEqualTo(1200);

        save(post(PAGE), "{\"ai_instructions\":\"" + "x".repeat(5001) + "\"}");
        assertThat(errors()).containsKey("ai_instructions");
    }

    @Test
    void refusesToTurnAiAssistOnWithoutAnActiveConnectionOrWithAnUnknownDefault() throws Exception {
        save(post(PAGE), "{\"ai_enabled\":true}");
        assertThat(errors()).containsEntry("ai_enabled", "Add an active connection before turning AI assist on.");
        assertThat(settings.bool("ai_enabled")).isFalse();

        connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        save(post(PAGE), "{\"ai_default_connection_id\":999999}");
        assertThat(errors()).containsEntry("ai_default_connection_id", "Choose one of the connections below.");
    }

    @Test
    void addsAConnectionWithTheKeyEncryptedAtRest() throws Exception {
        save(post(PAGE + "/connections"), "{\"name\":\"OpenAI\",\"driver\":\"openai_compatible\","
                + "\"base_url\":\"https://api.openai.com/v1/\",\"api_key\":\" " + KEY + " \",\"model\":\" gpt-4o-mini \"}");

        assertThat(errors()).isNull();
        AiConnection stored = connections.findAllByOrderByIdAsc().get(0);
        assertThat(stored.getBaseUrl()).isEqualTo("https://api.openai.com/v1");
        assertThat(stored.getModel()).isEqualTo("gpt-4o-mini");
        assertThat(stored.isActive()).isTrue();
        assertThat(stored.getApiKey()).isNotEqualTo(KEY).doesNotContain(KEY);
        assertThat(secrets.open(stored.getApiKey())).isEqualTo(KEY);
        assertThat(flash()).isEqualTo("Connection added.");
        assertThat(page().toString()).doesNotContain(KEY);
    }

    @Test
    void addsALocalConnectionWithoutAKey() throws Exception {
        save(post(PAGE + "/connections"), "{\"name\":\"Ollama\",\"driver\":\"openai_compatible\","
                + "\"base_url\":\"http://localhost:11434/v1\",\"model\":\"llama3.1\",\"is_active\":false}");

        AiConnection stored = connections.findAllByOrderByIdAsc().get(0);
        assertThat(stored.hasApiKey()).isFalse();
        assertThat(stored.isActive()).isFalse();
        assertThat(page().get("connections").get(0).get("api_key_set").asBoolean()).isFalse();
    }

    @Test
    void validatesConnections() throws Exception {
        save(post(PAGE + "/connections"), "{\"driver\":\"gemini\",\"base_url\":\"ftp://example.test\"}");

        assertThat(errors()).containsKeys("name", "driver", "base_url", "model");
        assertThat(connections.count()).isZero();
    }

    @Test
    void keepsTheStoredKeyWhenTheEditLeavesItBlankOrMaskedAndReplacesOrClearsItOnRequest() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        String form = "{\"name\":\"Main\",\"driver\":\"openai_compatible\",\"base_url\":\"" + provider.url("/v1")
                + "\",\"model\":\"m\"";

        save(put(PAGE + "/connections/" + main.getId()), form + ",\"api_key\":\"\"}");
        assertThat(secrets.open(connections.findById(main.getId()).orElseThrow().getApiKey())).isEqualTo(KEY);

        save(put(PAGE + "/connections/" + main.getId()), form + ",\"api_key\":\"********\"}");
        assertThat(secrets.open(connections.findById(main.getId()).orElseThrow().getApiKey())).isEqualTo(KEY);

        save(put(PAGE + "/connections/" + main.getId()), form + ",\"api_key\":\"sk-new\"}");
        assertThat(secrets.open(connections.findById(main.getId()).orElseThrow().getApiKey())).isEqualTo("sk-new");

        save(put(PAGE + "/connections/" + main.getId()), form + ",\"clear_api_key\":true}");
        assertThat(connections.findById(main.getId()).orElseThrow().hasApiKey()).isFalse();
        assertThat(flash()).isEqualTo("Connection updated.");
    }

    @Test
    void deletesAConnectionAndClearsItAsTheDefault() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        settings.save(Map.of("ai_default_connection_id", main.getId()));

        save(delete(PAGE + "/connections/" + main.getId()), "{}");

        assertThat(connections.existsById(main.getId())).isFalse();
        assertThat(settings.get("ai_default_connection_id")).isNull();
        mvc.perform(delete(PAGE + "/connections/" + main.getId()).with(user(admin.getEmail()))
                .with(UiTestSupport.xsrf()).header("X-Inertia", "true")).andExpect(status().isNotFound());
    }

    @Test
    void testsASavedConnectionWithAOneLinePromptAndNeverReturnsTheKey() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        provider.chat("OK");

        String raw = json(post(PAGE + "/test"), "{\"connection_id\":" + main.getId() + "}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        JsonNode body = JSON.readTree(raw);
        assertThat(body.get("ok").asBoolean()).isTrue();
        assertThat(body.get("message").asText()).matches("Connected\\. The model answered in \\d+ ms\\.");
        assertThat(body.get("model").asText()).isEqualTo("gpt-test");
        assertThat(raw).doesNotContain(KEY);
        FakeAiProvider.Recorded sent = provider.last();
        assertThat(sent.header("authorization")).isEqualTo("Bearer " + KEY);
        JsonNode request = sent.json();
        assertThat(request.get("messages").get(0).get("content").asText())
                .isEqualTo("You are checking that an API connection works. Answer with the single word OK.");
        assertThat(request.get("messages").get(1).get("content").asText()).isEqualTo("Reply with OK.");
        assertThat(request.get("max_tokens").asInt()).isEqualTo(200);
        // Tests are not usage.
        assertThat(requests.findTop100ByOrderByIdDesc()).noneMatch(r -> main.getId().equals(r.getConnectionId()));
    }

    @Test
    void testsUnsavedFormValuesUsingTheSavedKeyWhenTheFormLeavesItBlank() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        provider.chat("OK").chat("OK");

        json(post(PAGE + "/test"), "{\"connection_id\":" + main.getId() + ",\"model\":\"other-model\",\"api_key\":\"\"}")
                .andExpect(status().isOk());
        assertThat(provider.last().json().get("model").asText()).isEqualTo("other-model");
        assertThat(provider.last().header("authorization")).isEqualTo("Bearer " + KEY);

        json(post(PAGE + "/test"), "{\"driver\":\"openai_compatible\",\"base_url\":\"" + provider.url("/v1")
                + "\",\"api_key\":\"sk-typed\",\"model\":\"typed-model\"}").andExpect(status().isOk());
        assertThat(provider.last().header("authorization")).isEqualTo("Bearer sk-typed");

        JsonNode noModel = JSON.readTree(json(post(PAGE + "/test"), "{\"driver\":\"openai_compatible\",\"base_url\":\""
                + provider.url("/v1") + "\"}").andExpect(status().isUnprocessableEntity())
                .andReturn().getResponse().getContentAsString());
        assertThat(noModel.get("errors").has("model")).isTrue();
    }

    @Test
    void reportsTheProviderErrorFromATest() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        provider.respond(401, "{\"error\":{\"message\":\"Invalid key\"}}");

        JsonNode body = JSON.readTree(json(post(PAGE + "/test"), "{\"connection_id\":" + main.getId() + "}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

        assertThat(body.get("ok").asBoolean()).isFalse();
        assertThat(body.get("message").asText()).isEqualTo("The provider answered 401: Invalid key");
    }

    @Test
    void fetchesTheModelListFromEitherDriver() throws Exception {
        AiConnection openAi = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        AiConnection anthropic = connection("Claude", "anthropic", provider.url(""), KEY);
        provider.respond(200, "{\"data\":[{\"id\":\"b-model\"},{\"id\":\"a-model\"},{\"id\":\"b-model\"}]}")
                .respond(200, "{\"data\":[{\"id\":\"claude-z\"},{\"id\":\"claude-a\"}]}");

        JsonNode first = JSON.readTree(json(post(PAGE + "/models"), "{\"connection_id\":" + openAi.getId() + "}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(first.get("models").toString()).isEqualTo("[\"a-model\",\"b-model\"]");
        assertThat(provider.last().path()).isEqualTo("/v1/models");

        JsonNode second = JSON.readTree(json(post(PAGE + "/models"), "{\"connection_id\":" + anthropic.getId() + "}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(second.get("models").toString()).isEqualTo("[\"claude-a\",\"claude-z\"]");
        assertThat(provider.last().path()).isEqualTo("/v1/models?limit=1000");
        assertThat(provider.last().header("x-api-key")).isEqualTo(KEY);
    }

    @Test
    void answers422WhenTheModelListCannotBeFetched() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        provider.respond(404, "");

        JsonNode body = JSON.readTree(json(post(PAGE + "/models"), "{\"connection_id\":" + main.getId() + "}")
                .andExpect(status().isUnprocessableEntity()).andReturn().getResponse().getContentAsString());

        assertThat(body.get("message").asText()).isEqualTo("The provider answered 404. Check the base URL and the model name.");
    }

    @Test
    void listsTheLast100RequestsWithoutTheirContent() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        for (int i = 0; i < 101; i++) {
            AiRequest request = new AiRequest();
            request.setAgentId(admin.getId());
            request.setConnectionId(main.getId());
            request.setFeature("summarize");
            request.setModel("m-" + i);
            request.setStatus("success");
            request.setPrompt(secrets.seal("secret prompt " + unique));
            request.setResponse(secrets.seal("secret answer " + unique));
            requests.save(request);
        }

        String raw = mvc.perform(get(PAGE + "/usage").with(user(admin.getEmail())).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        JsonNode data = JSON.readTree(raw).get("data");
        assertThat(data).hasSize(100);
        JsonNode newest = data.get(0);
        assertThat(newest.get("model").asText()).isEqualTo("m-100");
        assertThat(newest.get("agent").asText()).isEqualTo(admin.getName());
        assertThat(newest.get("connection").asText()).isEqualTo("Main");
        assertThat(newest.has("prompt")).isFalse();
        assertThat(newest.has("response")).isFalse();
        assertThat(raw).doesNotContain("secret prompt");
        assertThat(page().get("usage")).hasSize(100);
    }

    @Test
    void keepsAgentsOutOfTheAdminAiRoutes() throws Exception {
        AgentProfile agent = new AgentProfile();
        agent.setName("Agent " + unique);
        agent.setEmail("agent-" + unique + "@example.com");
        agent.setAgent(true);
        agents.save(agent);
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);

        mvc.perform(get(PAGE).with(user(agent.getEmail()))).andExpect(status().isForbidden());
        mvc.perform(post(PAGE + "/test").with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"connection_id\":" + main.getId() + "}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(PAGE + "/connections").with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        assertThat(provider.requests()).isEmpty();
    }

    @Test
    void neverSendsASavedKeyToADifferentServerWithoutTheKeyBeingTypedAgain() throws Exception {
        AiConnection main = connection("Main", "openai_compatible", provider.url("/v1"), KEY);
        try (FakeAiProvider elsewhere = FakeAiProvider.start()) {
            save(put(PAGE + "/connections/" + main.getId()), "{\"name\":\"Main\",\"driver\":\"openai_compatible\","
                    + "\"base_url\":\"" + elsewhere.url("/v1") + "\",\"model\":\"m\"}");
            assertThat(errors()).containsEntry("api_key",
                    "Enter the API key again when you change the server it is sent to.");
            assertThat(connections.findById(main.getId()).orElseThrow().getBaseUrl()).isEqualTo(provider.url("/v1"));

            JsonNode test = JSON.readTree(json(post(PAGE + "/test"), "{\"connection_id\":" + main.getId()
                    + ",\"base_url\":\"" + elsewhere.url("/v1") + "\"}")
                    .andExpect(status().isUnprocessableEntity()).andReturn().getResponse().getContentAsString());
            assertThat(test.get("message").asText())
                    .isEqualTo("Enter the API key again when you change the server it is sent to.");
            json(post(PAGE + "/models"), "{\"connection_id\":" + main.getId() + ",\"base_url\":\""
                    + elsewhere.url("/v1") + "\"}").andExpect(status().isUnprocessableEntity());
            assertThat(elsewhere.requests()).isEmpty();

            // A path change on the same server keeps the key.
            save(put(PAGE + "/connections/" + main.getId()), "{\"name\":\"Main\",\"driver\":\"openai_compatible\","
                    + "\"base_url\":\"" + provider.url("/v2") + "\",\"model\":\"m\"}");
            assertThat(secrets.open(connections.findById(main.getId()).orElseThrow().getApiKey())).isEqualTo(KEY);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------

    private AiConnection connection(String name, String driver, String baseUrl, String key) {
        AiConnection connection = new AiConnection();
        connection.setName(name);
        connection.setDriver(driver);
        connection.setBaseUrl(baseUrl);
        connection.setModel("gpt-test-model");
        connection.setApiKey(key == null ? null : secrets.seal(key));
        return connections.save(connection);
    }

    private JsonNode page() throws Exception {
        String body = mvc.perform(get(PAGE).session(session).with(user(admin.getEmail()))
                        .header("X-Inertia", "true").header("X-Inertia-Version", "build-1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode page = JSON.readTree(body);
        assertThat(page.get("component").asText()).isEqualTo("Escalated/Admin/Settings/AiAssist");
        return page.get("props");
    }

    /** An Inertia form post: always a 303 back to the page, with errors or a flash in the session. */
    private void save(MockHttpServletRequestBuilder request, String json) throws Exception {
        session.removeAttribute(Inertia.ERRORS_SESSION_KEY);
        session.removeAttribute(Inertia.FLASH_SESSION_KEY);
        mvc.perform(request.session(session).with(user(admin.getEmail())).with(UiTestSupport.xsrf())
                        .header("X-Inertia", "true").header("Referer", "http://localhost" + PAGE)
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isSeeOther());
    }

    private ResultActions json(MockHttpServletRequestBuilder request, String json) throws Exception {
        return mvc.perform(request.with(user(admin.getEmail())).with(UiTestSupport.xsrf())
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).content(json));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> errors() {
        return (Map<String, Object>) session.getAttribute(Inertia.ERRORS_SESSION_KEY);
    }

    @SuppressWarnings("unchecked")
    private Object flash() {
        Map<String, Object> flash = (Map<String, Object>) session.getAttribute(Inertia.FLASH_SESSION_KEY);
        return flash == null ? null : flash.get("success");
    }
}
