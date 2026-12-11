package dev.escalated.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.config.EscalatedProperties;
import dev.escalated.mcp.McpSettings;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.ApiToken;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.ApiTokenRepository;
import dev.escalated.services.ApiTokenService;
import dev.escalated.services.SettingsService;
import hostapp.HostApplication;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Agent, Connect an AI assistant and Admin, Settings, MCP server (docs/mcp.md), escalated-laravel's
 * McpConnectPageTest.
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
class McpConnectPageTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> KEYS =
            List.of(McpSettings.ENABLED, McpSettings.ALLOW_CUSTOMER_REPLIES, McpSettings.ALLOW_TICKET_UPDATES);
    private static final String PAGE = "/escalated/agent/ai-assistants";
    private static final String TOKENS = PAGE + "/tokens";
    private static final String SETTINGS = "/escalated/admin/settings/mcp";

    @Autowired private MockMvc mvc;
    @Autowired private AgentProfileRepository agents;
    @Autowired private ApiTokenRepository tokens;
    @Autowired private ApiTokenService apiTokens;
    @Autowired private SettingsService settingsStore;
    @Autowired private McpSettings settings;
    @Autowired private EscalatedProperties properties;

    private String unique;
    private AgentProfile agent;
    private AgentProfile admin;

    @BeforeEach
    void seed() {
        KEYS.forEach(settingsStore::delete);
        unique = UUID.randomUUID().toString().substring(0, 8);
        agent = staff("agent", false);
        admin = staff("admin", true);
    }

    @AfterEach
    void reset() {
        KEYS.forEach(settingsStore::delete);
        properties.setMcp(new EscalatedProperties.McpProperties());
    }

    // ---- The agent's page -------------------------------------------------------------------------

    @Test
    void answers404OnEveryAgentRouteWhileMcpIsOff() throws Exception {
        mvc.perform(get(PAGE).with(user(agent.getEmail()))).andExpect(status().isNotFound());
        mvc.perform(post(TOKENS).with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Laptop\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete(TOKENS + "/1").with(user(agent.getEmail())).with(UiTestSupport.xsrf()))
                .andExpect(status().isNotFound());
    }

    @Test
    void sharesTheConnectPageLinkWithAgentsOnlyWhileMcpIsOn() throws Exception {
        assertThat(shared("/escalated/agent", agent).has("mcp_connect_url")).isFalse();

        settings.save(McpSettings.ENABLED, true);
        assertThat(shared("/escalated/agent", agent).get("mcp_connect_url").asText()).isEqualTo(PAGE);
        AgentProfile customer = staff("customer", false);
        customer.setAgent(false);
        agents.save(customer);
        assertThat(shared("/escalated", customer).has("mcp_connect_url")).isFalse();
    }

    @Test
    void rendersTheConnectPageWithTheEndpointTheAgentsMcpTokensAndWhatAssistantsMayDo() throws Exception {
        settings.save(McpSettings.ENABLED, true);
        apiTokens.createToken(McpSettings.TOKEN_NAME_PREFIX + "Laptop", agent.getId(), "[\"agent\"]", null,
                McpSettings.TOKEN_KIND);
        apiTokens.createToken("Staff script", agent.getId(), "*", null);
        AgentProfile other = staff("other", false);
        apiTokens.createToken(McpSettings.TOKEN_NAME_PREFIX + "Theirs", other.getId(), "[\"agent\"]", null,
                McpSettings.TOKEN_KIND);

        JsonNode props = page(PAGE, agent).get("props");
        assertThat(props.get("mcp_url").asText()).isEqualTo("http://localhost/escalated/api/v1/mcp");
        assertThat(props.get("create_url").asText()).isEqualTo(TOKENS);
        assertThat(props.get("revoke_url_template").asText()).isEqualTo(TOKENS + "/__ID__");
        assertThat(props.get("settings").toString())
                .isEqualTo("{\"allow_customer_replies\":false,\"allow_ticket_updates\":true}");
        assertThat(props.get("tokens")).hasSize(1);
        JsonNode row = props.get("tokens").get(0);
        assertThat(row.get("name").asText()).isEqualTo("Laptop");
        assertThat(AgentInertiaPagesTest.fieldNames(row))
                .containsExactly("id", "name", "created_at", "last_used_at", "expires_at");
    }

    @Test
    void createsATokenOnceAnAgentMcpTokenShownInTheAnswerAndNeverAgain() throws Exception {
        settings.save(McpSettings.ENABLED, true);
        ResultActions created = mvc.perform(post(TOKENS).with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  Work laptop \"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"));
        JsonNode body = JSON.readTree(created.andReturn().getResponse().getContentAsString());
        String plain = body.get("plain_text_token").asText();
        assertThat(plain).isNotBlank();
        assertThat(body.get("mcp_url").asText()).endsWith("/escalated/api/v1/mcp");
        assertThat(body.get("token").get("name").asText()).isEqualTo("Work laptop");

        ApiToken saved = tokens.findById(body.get("token").get("id").asLong()).orElseThrow();
        assertThat(saved.getName()).isEqualTo("MCP: Work laptop");
        assertThat(saved.getKind()).isEqualTo("mcp");
        assertThat(saved.getAbilities()).isEqualTo("[\"agent\"]");
        assertThat(saved.getExpiresAt()).isNull();

        String page = mvc.perform(get(PAGE).with(user(agent.getEmail())).header("X-Inertia", "true")
                .header("X-Inertia-Version", "build-1")).andReturn().getResponse().getContentAsString();
        assertThat(page).doesNotContain(plain);

        mvc.perform(post("/escalated/api/v1/mcp").header("Authorization", "Bearer " + plain)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void needsANameForANewToken() throws Exception {
        settings.save(McpSettings.ENABLED, true);
        for (String name : List.of("{}", "{\"name\":\"   \"}", "{\"name\":\"" + "x".repeat(65) + "\"}")) {
            JsonNode body = JSON.readTree(mvc.perform(post(TOKENS).with(user(agent.getEmail()))
                            .with(UiTestSupport.xsrf()).contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.APPLICATION_JSON).content(name))
                    .andExpect(status().isUnprocessableEntity()).andReturn().getResponse().getContentAsString());
            assertThat(body.get("errors").get("name").get(0).asText()).as(name).startsWith("The name field");
        }
        assertThat(tokens.findByAgentIdOrderByCreatedAtDesc(agent.getId())).isEmpty();
    }

    @Test
    void revokesTheAgentsOwnMcpTokenAndNoOther() throws Exception {
        settings.save(McpSettings.ENABLED, true);
        Long own = id(apiTokens.createToken("MCP: Mine", agent.getId(), "[\"agent\"]", null, McpSettings.TOKEN_KIND));
        Long staffToken = id(apiTokens.createToken("Script", agent.getId(), "*", null));
        AgentProfile other = staff("other", false);
        Long theirs = id(apiTokens.createToken("MCP: Theirs", other.getId(), "[\"agent\"]", null,
                McpSettings.TOKEN_KIND));

        mvc.perform(delete(TOKENS + "/" + theirs).with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                .accept(MediaType.APPLICATION_JSON)).andExpect(status().isNotFound());
        mvc.perform(delete(TOKENS + "/" + staffToken).with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                .accept(MediaType.APPLICATION_JSON)).andExpect(status().isNotFound());
        JsonNode revoked = JSON.readTree(mvc.perform(delete(TOKENS + "/" + own).with(user(agent.getEmail()))
                        .with(UiTestSupport.xsrf()).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(revoked.get("message").asText()).isEqualTo("Token revoked.");

        assertThat(tokens.findById(own)).isEmpty();
        assertThat(tokens.findById(staffToken)).isPresent();
        assertThat(tokens.findById(theirs)).isPresent();

        Long another = id(apiTokens.createToken("MCP: Phone", agent.getId(), "[\"agent\"]", null,
                McpSettings.TOKEN_KIND));
        mvc.perform(delete(TOKENS + "/" + another).with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                        .header("X-Inertia", "true"))
                .andExpect(status().isSeeOther());
        assertThat(tokens.findById(another)).isEmpty();
    }

    @Test
    void refusesTheConnectPageToAUserWithoutAgentAccess() throws Exception {
        settings.save(McpSettings.ENABLED, true);
        mvc.perform(get(PAGE).with(user("nobody-" + unique + "@example.com"))).andExpect(status().isForbidden());
    }

    // ---- The admin settings -----------------------------------------------------------------------

    @Test
    void showsTheMcpSettingsWithTheirDefaults() throws Exception {
        JsonNode page = page(SETTINGS, admin);
        assertThat(page.get("component").asText()).isEqualTo("Escalated/Admin/Settings/Mcp");
        JsonNode props = page.get("props");
        assertThat(props.get("settings").toString()).isEqualTo(
                "{\"mcp_enabled\":false,\"mcp_allow_customer_replies\":false,\"mcp_allow_ticket_updates\":true}");
        assertThat(props.get("mcp_url").asText()).isEqualTo("http://localhost/escalated/api/v1/mcp");
        assertThat(props.get("connect_url").asText()).isEqualTo(PAGE);
        assertThat(props.get("update_url").asText()).isEqualTo(SETTINGS);

        properties.getMcp().setEnabled(true);
        properties.getMcp().setAllowTicketUpdates(false);
        assertThat(page(SETTINGS, admin).get("props").get("settings").toString()).isEqualTo(
                "{\"mcp_enabled\":true,\"mcp_allow_customer_replies\":false,\"mcp_allow_ticket_updates\":false}");
    }

    @Test
    void savesTheMcpSettingsToTheSettingsStore() throws Exception {
        mvc.perform(post(SETTINGS).with(user(admin.getEmail())).with(UiTestSupport.xsrf())
                        .header("X-Inertia", "true").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mcp_enabled\":true,\"mcp_allow_customer_replies\":true,"
                                + "\"mcp_allow_ticket_updates\":false}"))
                .andExpect(status().isSeeOther());
        assertThat(settingsStore.get(McpSettings.ENABLED)).contains("1");
        assertThat(settingsStore.get(McpSettings.ALLOW_CUSTOMER_REPLIES)).contains("1");
        assertThat(settingsStore.get(McpSettings.ALLOW_TICKET_UPDATES)).contains("0");
        assertThat(settings.enabled()).isTrue();
        assertThat(settings.allowTicketUpdates()).isFalse();
    }

    @Test
    void validatesTheMcpSettings() throws Exception {
        mvc.perform(post(SETTINGS).with(user(admin.getEmail())).with(UiTestSupport.xsrf())
                        .header("X-Inertia", "true").header("Referer", SETTINGS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mcp_enabled\":\"maybe\",\"mcp_allow_customer_replies\":false}"))
                .andExpect(status().isSeeOther());
        assertThat(settingsStore.get(McpSettings.ENABLED)).isEmpty();
        assertThat(settingsStore.get(McpSettings.ALLOW_CUSTOMER_REPLIES)).isEmpty();
    }

    @Test
    void keepsTheMcpSettingsFromAgents() throws Exception {
        mvc.perform(get(SETTINGS).with(user(agent.getEmail()))).andExpect(status().isForbidden());
        mvc.perform(post(SETTINGS).with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mcp_enabled\":true,\"mcp_allow_customer_replies\":true,"
                                + "\"mcp_allow_ticket_updates\":true}"))
                .andExpect(status().isForbidden());
        assertThat(settingsStore.get(McpSettings.ENABLED)).isEmpty();
    }

    @Test
    void linksTheMcpSettingsPageFromTheMainSettingsPage() throws Exception {
        JsonNode pages = page("/escalated/admin/settings", admin).get("props").get("setting_pages");
        assertThat(pages).hasSize(1);
        assertThat(pages.get(0).get("key").asText()).isEqualTo("mcp");
        assertThat(pages.get(0).get("label").asText()).isEqualTo("MCP server");
        assertThat(pages.get(0).get("url").asText()).isEqualTo(SETTINGS);
    }

    @Test
    void sendsBothPagesExactlyThePropsTheirComponentsDeclare() throws Exception {
        settings.save(McpSettings.ENABLED, true);
        JsonNode manifest = JSON.readTree(getClass().getResourceAsStream("/escalated-pages.json"));
        List<String> shared = List.of("errors", "auth", "flash", "escalated", "ziggy");
        for (Map.Entry<String, Object[]> page : Map.of(
                "Escalated/Agent/ConnectAiAssistant", new Object[] {PAGE, agent},
                "Escalated/Admin/Settings/Mcp", new Object[] {SETTINGS, admin}).entrySet()) {
            List<String> declared = new ArrayList<>();
            manifest.get("props").get(page.getKey()).get("props").forEach(p -> declared.add(p.asText()));
            JsonNode rendered = page((String) page.getValue()[0], (AgentProfile) page.getValue()[1]);
            assertThat(rendered.get("component").asText()).isEqualTo(page.getKey());
            List<String> sent = new ArrayList<>(AgentInertiaPagesTest.fieldNames(rendered.get("props")));
            sent.removeAll(shared);
            assertThat(sent).as(page.getKey()).containsExactlyInAnyOrderElementsOf(declared);
        }
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private AgentProfile staff(String kind, boolean isAdmin) {
        AgentProfile profile = new AgentProfile();
        profile.setName(kind + " " + unique);
        profile.setEmail(kind + "-" + unique + "@example.com");
        profile.setAgent(true);
        profile.setAdmin(isAdmin);
        return agents.save(profile);
    }

    private static Long id(Map<String, Object> created) {
        return ((ApiToken) created.get("token")).getId();
    }

    private JsonNode page(String url, AgentProfile who) throws Exception {
        String body = mvc.perform(get(url).with(user(who.getEmail())).header("X-Inertia", "true")
                        .header("X-Inertia-Version", "build-1"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body);
    }

    private JsonNode shared(String url, AgentProfile who) throws Exception {
        String body = mvc.perform(get(url).with(user(who.getEmail())).header("X-Inertia", "true")
                        .header("X-Inertia-Version", "build-1"))
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).get("props").get("escalated");
    }
}
