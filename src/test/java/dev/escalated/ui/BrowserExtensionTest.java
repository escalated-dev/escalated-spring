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
import dev.escalated.models.AgentProfile;
import dev.escalated.repositories.AgentProfileRepository;
import hostapp.HostApplication;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.web.util.UriComponentsBuilder;

@SpringBootTest(classes = HostApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "spring.mail.host=localhost",
    "escalated.ui.enabled=true",
    "escalated.ui.version=build-1",
    "escalated.ui.scripts[0]=/build/app.js",
})
class BrowserExtensionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String API = "/escalated/api/v1";
    private static final String PAGE = "/escalated/agent/connect-extension";
    private static final String LIST = "/escalated/agent/browser-extensions";
    private static final String ID = "a".repeat(32);
    private static final String URI = "https://" + ID + ".chromiumapp.org/";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final Map<String, String> PARAMS = Map.of("redirect_uri", URI, "state", "request",
            "client_name", "x".repeat(70), "code_challenge_method", "S256",
            "code_challenge", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");

    @Autowired private MockMvc mvc;
    @Autowired private AgentProfileRepository agents;
    private AgentProfile agent;

    @BeforeEach
    void seed() {
        agent = staff();
    }

    private AgentProfile staff() {
        AgentProfile profile = new AgentProfile();
        profile.setName("Agent");
        profile.setEmail("agent-" + UUID.randomUUID() + "@example.com");
        profile.setAgent(true);
        return agents.save(profile);
    }

    private String decide(String action) throws Exception {
        var page = get(PAGE).with(user(agent.getEmail())).header("X-Inertia", "true")
                .header("X-Inertia-Version", "build-1");
        PARAMS.forEach(page::param);
        var body = mvc.perform(page).andExpect(status().isOk()).andExpect(header().string("X-Frame-Options", "DENY"))
                .andReturn().getResponse().getContentAsString();
        JsonNode result = JSON.readTree(body);
        assertThat(result.path("component").asText()).isEqualTo("Escalated/Agent/ConnectExtension");
        assertThat(result.path("props").path("extension_id").asText()).isEqualTo(ID);
        assertThat(result.path("props").path("client_name").asText()).hasSize(64);
        return mvc.perform(post(PAGE + "/" + action).with(user(agent.getEmail())).with(UiTestSupport.xsrf())
                        .header("X-Inertia", "true").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsBytes(PARAMS)))
                .andExpect(status().isConflict()).andReturn().getResponse().getHeader("X-Inertia-Location");
    }

    private String approve() throws Exception {
        String target = decide("approve");
        assertThat(target).startsWith(URI + "?code=");
        var query = UriComponentsBuilder.fromUriString(target).build().getQueryParams();
        assertThat(query.getFirst("state")).isEqualTo("request");
        return query.getFirst("code");
    }

    private ResultActions exchange(String code, String verifier) throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("code", code);
        fields.put("code_verifier", verifier);
        fields.put("redirect_uri", URI);
        return mvc.perform(post(API + "/auth/exchange").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsBytes(fields)));
    }

    @Test
    void publicDiscoveryAndDeny() throws Exception {
        String body = mvc.perform(get(API + "/meta").header("Authorization", "Bearer unknown"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        JsonNode info = JSON.readTree(body);
        assertThat(info.path("backend").asText()).isEqualTo("spring");
        assertThat(info.path("connect_url").asText()).isEqualTo("http://localhost" + PAGE);
        assertThat(info.has("backend_version")).isFalse();
        assertThat(decide("deny")).isEqualTo(URI + "?error=access_denied&state=request");
    }

    @Test
    void rejectsBadRedirectsBeforeLoginAndRequiresCsrf() throws Exception {
        for (String suffix : new String[] {"\n", "?q", "extra"}) {
            mvc.perform(get(PAGE).param("redirect_uri", URI + suffix))
                    .andExpect(status().isBadRequest()).andExpect(header().doesNotExist("Location"));
        }
        mvc.perform(post(PAGE + "/approve").with(user(agent.getEmail())).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsBytes(PARAMS))).andExpect(status().isForbidden());
    }

    @Test
    void validatesBeforeLookupAndRevokesOnReplay() throws Exception {
        String code = approve();
        exchange(code, null).andExpect(status().isUnprocessableEntity());
        String token = JSON.readTree(exchange(code, VERIFIER).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("token").asText();
        String list = mvc.perform(get(LIST).with(user(agent.getEmail())).header("X-Inertia", "true")
                        .header("X-Inertia-Version", "build-1")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode connection = JSON.readTree(list);
        assertThat(connection.path("component").asText()).isEqualTo("Escalated/Agent/BrowserExtensions");
        assertThat(connection.at("/props/tokens/0/extension_id").asText()).isEqualTo(ID);
        String url = LIST + "/" + connection.at("/props/tokens/0/id").asLong();
        mvc.perform(delete(url).with(user(staff().getEmail())).with(UiTestSupport.xsrf()))
                .andExpect(status().isNotFound());
        String meta = mvc.perform(get(API + "/meta").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(meta).has("backend_version")).isTrue();
        exchange(code, VERIFIER).andExpect(status().isBadRequest());
        mvc.perform(post(API + "/auth/revoke").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void consumesFailedAttemptsAndLetsTheClientRevoke() throws Exception {
        String code = approve();
        exchange(code, "z".repeat(43)).andExpect(status().isBadRequest());
        exchange(code, VERIFIER).andExpect(status().isBadRequest());
        String token = JSON.readTree(exchange(approve(), VERIFIER).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("token").asText();
        mvc.perform(post(API + "/auth/revoke").header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());
        mvc.perform(post(API + "/auth/revoke").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }
}
