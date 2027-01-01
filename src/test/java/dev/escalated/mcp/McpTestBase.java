package dev.escalated.mcp;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.AgentProfile;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.services.ApiTokenService;
import dev.escalated.services.SettingsService;
import hostapp.HostApplication;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The MCP tests' shared setup. The configuration is the UI tests', so the cached context is reused;
 * every switch the tests touch is reset after each test, and each test works on agents of its own.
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
abstract class McpTestBase {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String ENDPOINT = "/escalated/api/v1/mcp";

    @Autowired MockMvc mvc;
    @Autowired AgentProfileRepository agents;
    @Autowired ApiTokenService apiTokens;
    @Autowired SettingsService settingsStore;
    @Autowired McpSettings settings;
    @Autowired EscalatedProperties properties;
    @Autowired McpController controller;

    String unique;
    AgentProfile agent;
    String token;

    @BeforeEach
    void seedMcp() {
        // Requests are counted by token id, and ids start again when another test context rebuilds the tables.
        McpController target = AopTestUtils.getTargetObject(controller);
        Object limits = ReflectionTestUtils.getField(target, "limits");
        ((Map<?, ?>) ReflectionTestUtils.getField(limits, "windows")).clear();
        for (String key : List.of(McpSettings.ENABLED, McpSettings.ALLOW_CUSTOMER_REPLIES,
                McpSettings.ALLOW_TICKET_UPDATES)) {
            settingsStore.delete(key);
        }
        unique = UUID.randomUUID().toString().substring(0, 8);
        agent = agent("agent");
        token = token(agent, "[\"agent\"]", McpSettings.TOKEN_KIND);
    }

    @AfterEach
    void resetMcp() {
        EscalatedProperties.McpProperties defaults = new EscalatedProperties.McpProperties();
        properties.setMcp(defaults);
        properties.getAccess().setRolesPermissions(null);
        for (String key : List.of(McpSettings.ENABLED, McpSettings.ALLOW_CUSTOMER_REPLIES,
                McpSettings.ALLOW_TICKET_UPDATES)) {
            settingsStore.delete(key);
        }
    }

    void enable() {
        settings.save(McpSettings.ENABLED, true);
    }

    AgentProfile agent(String name) {
        AgentProfile profile = new AgentProfile();
        profile.setName(name + " " + unique);
        profile.setEmail(name + "-" + unique + "-" + UUID.randomUUID().toString().substring(0, 4) + "@example.com");
        profile.setAgent(true);
        return agents.save(profile);
    }

    String token(AgentProfile owner, String abilities, String kind) {
        Map<String, Object> created = apiTokens.createToken("Test " + unique, owner.getId(), abilities, null, kind);
        return (String) created.get("plainTextToken");
    }

    MockHttpServletRequestBuilder rpcRequest(String body) {
        return post(ENDPOINT).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).content(body);
    }

    ResultActions rpc(String method, Object params) throws Exception {
        Map<String, Object> message = new java.util.LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", 1);
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        return mvc.perform(rpcRequest(JSON.writeValueAsString(message)));
    }

    /** The JSON-RPC result of a call that must succeed. */
    JsonNode result(String method, Object params) throws Exception {
        JsonNode answer = JSON.readTree(rpc(method, params).andReturn().getResponse().getContentAsString());
        if (answer.has("error")) {
            throw new AssertionError("JSON-RPC error: " + answer);
        }
        return answer.get("result");
    }

    /** A tools/call result: {content, structuredContent?, isError}. */
    JsonNode call(String tool, Map<String, Object> arguments) throws Exception {
        return result("tools/call", Map.of("name", tool, "arguments", arguments));
    }

    /** The structured result of a tool call that must succeed. */
    JsonNode ok(String tool, Map<String, Object> arguments) throws Exception {
        JsonNode result = call(tool, arguments);
        if (result.get("isError").asBoolean()) {
            throw new AssertionError(tool + " failed: " + result.get("content").get(0).get("text").asText());
        }
        return result.get("structuredContent");
    }

    /** The message of a tool call that must fail as a result the model can read. */
    String failure(String tool, Map<String, Object> arguments) throws Exception {
        JsonNode result = call(tool, arguments);
        if (!result.get("isError").asBoolean()) {
            throw new AssertionError(tool + " did not fail: " + result);
        }
        return result.get("content").get(0).get("text").asText();
    }

    static JsonNode json(ResultActions actions) throws Exception {
        return JSON.readTree(actions.andReturn().getResponse().getContentAsString());
    }
}
