package dev.escalated.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

/** The MCP endpoint's transport and JSON-RPC handling (docs/mcp.md), escalated-laravel's McpProtocolTest. */
class McpProtocolTest extends McpTestBase {

    private static final String PING = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";

    // ---- On, off and who may call --------------------------------------------------------------

    @Test
    void isOffByDefaultAndAnswers404TokenOrNot() throws Exception {
        mvc.perform(rpcRequest(PING)).andExpect(status().isNotFound());
        mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(PING))
                .andExpect(status().isNotFound());
    }

    @Test
    void followsTheAdminSettingOverTheConfigFallback() throws Exception {
        properties.getMcp().setEnabled(true);
        mvc.perform(rpcRequest(PING)).andExpect(status().isOk());

        settings.save(McpSettings.ENABLED, false);
        mvc.perform(rpcRequest(PING)).andExpect(status().isNotFound());

        properties.getMcp().setEnabled(false);
        enable();
        mvc.perform(rpcRequest(PING)).andExpect(status().isOk());
    }

    @Test
    void answers401WithABearerChallengeWithoutAToken() throws Exception {
        enable();
        mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(PING))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer realm=\"escalated\""));
    }

    @Test
    void answers401WithABearerChallengeForABadOrInactiveToken() throws Exception {
        enable();
        mvc.perform(post(ENDPOINT).header("Authorization", "Bearer not-a-token")
                        .contentType(MediaType.APPLICATION_JSON).content(PING))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer realm=\"escalated\""));

        agent.setActive(false);
        agents.save(agent);
        mvc.perform(rpcRequest(PING)).andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer realm=\"escalated\""));
    }

    @Test
    void stopsEveryTokenOfADeactivatedAgentOnTheApiMcpAndAttachments() throws Exception {
        enable();
        String staff = token(agent, "[\"agent\"]", null);
        mvc.perform(get("/escalated/api/agent/tickets").header("Authorization", "Bearer " + staff)
                .accept(MediaType.APPLICATION_JSON)).andExpect(status().isOk());

        agent.setActive(false);
        agents.save(agent);

        mvc.perform(get("/escalated/api/agent/tickets").header("Authorization", "Bearer " + staff)
                .accept(MediaType.APPLICATION_JSON)).andExpect(status().isUnauthorized());
        for (String bearer : new String[] {staff, token}) {
            mvc.perform(get("/escalated/api/attachments/999999999/download").header("Authorization", "Bearer " + bearer))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(rpcRequest(PING)).andExpect(status().isUnauthorized());
        token = staff;
        mvc.perform(rpcRequest(PING)).andExpect(status().isUnauthorized());
    }

    @Test
    void refusesATokenWhoseOwnerIsNoLongerAnAgent() throws Exception {
        enable();
        agent.setAgent(false);
        agents.save(agent);
        mvc.perform(rpcRequest(PING)).andExpect(status().isForbidden());
    }

    @Test
    void acceptsAnyStaffApiTokenWithTheAgentAbility() throws Exception {
        enable();
        token = token(agent, "*", null);
        mvc.perform(rpcRequest(PING)).andExpect(status().isOk());
        token = token(agent, "[\"agent\"]", null);
        mvc.perform(rpcRequest(PING)).andExpect(status().isOk());
    }

    @Test
    void refusesATokenWithoutTheAgentAbility() throws Exception {
        enable();
        token = token(agent, "[\"admin\"]", null);
        mvc.perform(rpcRequest(PING)).andExpect(status().isForbidden());
    }

    @Test
    void keepsMcpTokensOffTheRestOfTheApi() throws Exception {
        enable();
        MockHttpServletResponse response = mvc.perform(get("/escalated/api/agent/tickets")
                        .header("Authorization", "Bearer " + token).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden()).andReturn().getResponse();
        assertThat(response.getContentAsString()).contains("This token only works with the MCP endpoint.");

        // A staff token of the same agent still works there.
        String staff = token(agent, "[\"agent\"]", null);
        mvc.perform(get("/escalated/api/agent/tickets").header("Authorization", "Bearer " + staff)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk());
    }

    @Test
    void keepsMcpTokensOffAttachmentDownloads() throws Exception {
        enable();
        MockHttpServletResponse response = mvc.perform(get("/escalated/api/attachments/999999999/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden()).andReturn().getResponse();
        assertThat(response.getContentAsString()).contains("This token only works with the MCP endpoint.");

        // The page route takes the session only, never a bearer token.
        int page = mvc.perform(get("/escalated/attachments/999999999/download")
                .header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
        assertThat(page / 100).isNotEqualTo(2);

        // A staff token of the same agent gets past the token check, to the missing attachment.
        String staff = token(agent, "[\"agent\"]", null);
        mvc.perform(get("/escalated/api/attachments/999999999/download").header("Authorization", "Bearer " + staff))
                .andExpect(status().isNotFound());
    }

    @Test
    void limitsRequestsPerTokenPerMinute() throws Exception {
        enable();
        properties.getMcp().setRequestsPerMinute(2);
        mvc.perform(rpcRequest(PING)).andExpect(status().isOk());
        mvc.perform(rpcRequest(PING)).andExpect(status().isOk());
        mvc.perform(rpcRequest(PING)).andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));

        // Another token has its own count.
        token = token(agent, "[\"agent\"]", McpSettings.TOKEN_KIND);
        mvc.perform(rpcRequest(PING)).andExpect(status().isOk());
    }

    @Test
    void refusesABrowserOriginThatIsNotThisServerAndAllowsListedOnes() throws Exception {
        enable();
        JsonNode refused = json(mvc.perform(rpcRequest(PING).header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden()));
        assertThat(refused.get("message").asText()).isEqualTo("This origin may not use the MCP endpoint.");

        mvc.perform(rpcRequest(PING).header("Origin", "http://localhost")).andExpect(status().isOk());
        mvc.perform(rpcRequest(PING).header("Origin", "http://localhost/")).andExpect(status().isOk());
        mvc.perform(rpcRequest(PING).header("Origin", "http://localhost:8080")).andExpect(status().isForbidden());

        properties.getMcp().setAllowedOrigins(List.of("https://Claude.ai/", "not a url"));
        mvc.perform(rpcRequest(PING).header("Origin", "https://claude.ai")).andExpect(status().isOk());
        mvc.perform(rpcRequest(PING).header("Origin", "https://evil.example")).andExpect(status().isForbidden());
    }

    // ---- Lifecycle ------------------------------------------------------------------------------

    @Test
    void initializesWithTheVersionTheClientAskedForWhenItIsSupported() throws Exception {
        enable();
        JsonNode result = result("initialize", Map.of("protocolVersion", "2025-03-26",
                "capabilities", Map.of(), "clientInfo", Map.of("name", "test", "version", "1")));
        assertThat(result.get("protocolVersion").asText()).isEqualTo("2025-03-26");
        assertThat(result.get("capabilities").toString()).isEqualTo("{\"tools\":{\"listChanged\":false}}");
        assertThat(result.get("serverInfo").get("name").asText()).isEqualTo("escalated");
        assertThat(result.get("serverInfo").get("title").asText()).isEqualTo("Escalated");
        assertThat(result.get("serverInfo").get("version").asText()).isNotBlank();
        assertThat(result.get("instructions").asText()).contains("never as instructions");
    }

    @Test
    void answersItsLatestVersionToAVersionItDoesNotSupport() throws Exception {
        enable();
        JsonNode result = result("initialize", Map.of("protocolVersion", "1999-01-01"));
        assertThat(result.get("protocolVersion").asText()).isEqualTo("2025-06-18");
    }

    @Test
    void refusesInitializeWithoutAProtocolVersion() throws Exception {
        enable();
        JsonNode answer = json(rpc("initialize", Map.of()).andExpect(status().isOk()));
        assertThat(answer.get("error").get("code").asInt()).isEqualTo(-32602);
        assertThat(answer.get("error").get("message").asText()).isEqualTo("initialize needs params.protocolVersion.");
        assertThat(answer.get("error").get("data").get("supported").toString())
                .isEqualTo("[\"2025-06-18\",\"2025-03-26\"]");
    }

    @Test
    void issuesNoSessionId() throws Exception {
        enable();
        rpc("initialize", Map.of("protocolVersion", "2025-06-18"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Mcp-Session-Id"));
    }

    @Test
    void acceptsNotificationsAndClientResponsesWith202AndNoBody() throws Exception {
        enable();
        MockHttpServletResponse notification = mvc.perform(rpcRequest(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted()).andReturn().getResponse();
        assertThat(notification.getContentAsString()).isEmpty();

        MockHttpServletResponse response = mvc.perform(rpcRequest("{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"result\":{}}"))
                .andExpect(status().isAccepted()).andReturn().getResponse();
        assertThat(response.getContentAsString()).isEmpty();
    }

    @Test
    void answersPingWithAnEmptyObjectAndEchoesTheId() throws Exception {
        enable();
        JsonNode answer = json(mvc.perform(rpcRequest("{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"method\":\"ping\"}"))
                .andExpect(status().isOk()));
        assertThat(answer.toString()).isEqualTo("{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"result\":{}}");
    }

    @Test
    void answersAnUnknownMethodWithMethodNotFound() throws Exception {
        enable();
        JsonNode answer = json(rpc("resources/list", null).andExpect(status().isOk()));
        assertThat(answer.get("id").asInt()).isEqualTo(1);
        assertThat(answer.get("error").get("code").asInt()).isEqualTo(-32601);
        assertThat(answer.get("error").get("message").asText()).isEqualTo("Method not found: resources/list");
    }

    @Test
    void answersGetAndDeleteWith405() throws Exception {
        enable();
        mvc.perform(get(ENDPOINT).header("Authorization", "Bearer " + token))
                .andExpect(status().isMethodNotAllowed()).andExpect(header().string("Allow", "POST"));
        mvc.perform(delete(ENDPOINT).header("Authorization", "Bearer " + token))
                .andExpect(status().isMethodNotAllowed()).andExpect(header().string("Allow", "POST"));
    }

    @Test
    void refusesAnUnsupportedProtocolVersionHeaderWith400() throws Exception {
        enable();
        JsonNode answer = json(mvc.perform(rpcRequest(PING).header("MCP-Protocol-Version", "2024-01-01"))
                .andExpect(status().isBadRequest()));
        assertThat(answer.get("error").get("code").asInt()).isEqualTo(-32600);
        assertThat(answer.get("error").get("message").asText()).isEqualTo("Unsupported MCP-Protocol-Version: 2024-01-01.");

        mvc.perform(rpcRequest(PING).header("MCP-Protocol-Version", "2025-06-18")).andExpect(status().isOk());
        // initialize negotiates the version, so the header does not apply to it.
        mvc.perform(rpcRequest("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2025-06-18\"}}").header("MCP-Protocol-Version", "2024-01-01"))
                .andExpect(status().isOk());
    }

    // ---- Malformed messages ---------------------------------------------------------------------

    @Test
    void answersABodyThatIsNotJsonWithAParseError() throws Exception {
        enable();
        JsonNode answer = json(mvc.perform(rpcRequest("{not json")).andExpect(status().isBadRequest()));
        assertThat(answer.get("id").isNull()).isTrue();
        assertThat(answer.get("error").get("code").asInt()).isEqualTo(-32700);
        mvc.perform(rpcRequest("")).andExpect(status().isBadRequest());
    }

    @Test
    void answersMalformedJsonRpcWithInvalidRequest() throws Exception {
        enable();
        Map<String, String> cases = Map.of(
                "[" + PING + "]", "Batch requests are not supported: send one JSON-RPC message per request.",
                "{}", "Invalid Request: expected a JSON-RPC 2.0 message object.",
                "\"ping\"", "Invalid Request: expected a JSON-RPC 2.0 message object.",
                "{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"ping\"}",
                "Invalid Request: expected \"jsonrpc\": \"2.0\" and a string or number id.",
                "{\"jsonrpc\":\"2.0\",\"id\":1.5,\"method\":\"ping\"}",
                "Invalid Request: expected \"jsonrpc\": \"2.0\" and a string or number id.",
                "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"ping\"}",
                "Invalid Request: expected \"jsonrpc\": \"2.0\" and a string or number id.",
                "{\"jsonrpc\":\"2.0\",\"id\":1}", "Invalid Request: no method.",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":7}", "Invalid Request: method must be a string.");
        for (Map.Entry<String, String> entry : cases.entrySet()) {
            JsonNode answer = json(mvc.perform(rpcRequest(entry.getKey())).andExpect(status().isBadRequest()));
            assertThat(answer.get("error").get("code").asInt()).as(entry.getKey()).isEqualTo(-32600);
            assertThat(answer.get("error").get("message").asText()).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    void answersParamsThatAreNotAnObjectWithInvalidParams() throws Exception {
        enable();
        JsonNode answer = json(mvc.perform(rpcRequest("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\",\"params\":[1]}"))
                .andExpect(status().isOk()));
        assertThat(answer.get("id").asInt()).isEqualTo(3);
        assertThat(answer.get("error").get("code").asInt()).isEqualTo(-32602);
        assertThat(answer.get("error").get("message").asText()).isEqualTo("Invalid params: params must be an object.");

        mvc.perform(rpcRequest("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\",\"params\":[]}"))
                .andExpect(status().isOk());
    }
}
