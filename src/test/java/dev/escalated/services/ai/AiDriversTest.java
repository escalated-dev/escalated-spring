package dev.escalated.services.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * The two wire formats over a scripted transport: the parts that depend on the provider's host
 * (OpenAI's token parameter, Azure's header, OpenRouter's attribution, Anthropic's base URL), error
 * text, and the memory of models that refuse a temperature. The full flow against a server on a
 * local port is AgentAiAssistTest and AdminAiAssistSettingsTest.
 */
class AiDriversTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "sk-test-0123456789abcdef";

    /** Answers in order and records what was sent. */
    static final class ScriptedHttp implements AiHttp {
        final Deque<Object> answers = new ArrayDeque<>();
        final List<Request> sent = new ArrayList<>();

        ScriptedHttp answer(int status, String body) {
            answers.add(new Response(status, body));
            return this;
        }

        ScriptedHttp fail(IOException error) {
            answers.add(error);
            return this;
        }

        @Override
        public Response send(Request request) throws IOException {
            sent.add(request);
            Object next = answers.poll();
            if (next instanceof IOException error) {
                throw error;
            }
            return next == null ? new Response(500, "") : (Response) next;
        }

        JsonNode body(int index) throws IOException {
            return JSON.readTree(sent.get(index).body());
        }
    }

    private final Map<String, Instant> memory = new ConcurrentHashMap<>();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC);

    private OpenAiCompatibleDriver openAi(ScriptedHttp http) {
        return new OpenAiCompatibleDriver(http, () -> 7, memory, clock, () -> "https://help.example.test", () -> "");
    }

    private AnthropicDriver anthropic(ScriptedHttp http) {
        return new AnthropicDriver(http, () -> 7, memory, clock);
    }

    private static AiEndpoint endpoint(String driver, String baseUrl, String key) {
        return new AiEndpoint(driver, baseUrl, key, "test-model");
    }

    @Test
    void openAiItselfGetsMaxCompletionTokensAndOtherServersGetMaxTokens() throws IOException {
        ScriptedHttp http = new ScriptedHttp()
                .answer(200, FakeAiProvider.chatBody("one"))
                .answer(200, FakeAiProvider.chatBody("two"));
        openAi(http).complete(endpoint("openai_compatible", "https://api.openai.com/v1", KEY), "s", "u", 300, 0.3);
        openAi(http).complete(endpoint("openai_compatible", "https://api.mistral.ai/v1/", KEY), "s", "u", 300, 0.3);

        assertThat(http.sent.get(0).uri().toString()).isEqualTo("https://api.openai.com/v1/chat/completions");
        assertThat(http.body(0).get("max_completion_tokens").asInt()).isEqualTo(300);
        assertThat(http.body(0).has("max_tokens")).isFalse();
        assertThat(http.sent.get(1).uri().toString()).isEqualTo("https://api.mistral.ai/v1/chat/completions");
        assertThat(http.body(1).get("max_tokens").asInt()).isEqualTo(300);
        assertThat(http.body(1).get("temperature").asDouble()).isEqualTo(0.3);
        assertThat(http.sent.get(0).headers()).containsEntry("Authorization", "Bearer " + KEY);
        assertThat(http.sent.get(0).timeout()).isEqualTo(Duration.ofSeconds(7));
    }

    @Test
    void azureGetsTheApiKeyHeaderAndOpenRouterGetsAttribution() {
        ScriptedHttp http = new ScriptedHttp()
                .answer(200, FakeAiProvider.chatBody("one"))
                .answer(200, FakeAiProvider.chatBody("two"))
                .answer(200, FakeAiProvider.chatBody("three"));
        openAi(http).complete(endpoint("openai_compatible", "https://team.openai.azure.com/openai/v1", KEY), "s", "u", 50, 0);
        openAi(http).complete(endpoint("openai_compatible", "https://openrouter.ai/api/v1", KEY), "s", "u", 50, 0);
        openAi(http).complete(endpoint("openai_compatible", "http://localhost:11434/v1", null), "s", "u", 50, 0);

        assertThat(http.sent.get(0).headers()).containsEntry("api-key", KEY).containsEntry("Authorization", "Bearer " + KEY);
        assertThat(http.sent.get(1).headers())
                .containsEntry("HTTP-Referer", "https://help.example.test")
                .containsEntry("X-Title", "Escalated")
                .doesNotContainKey("api-key");
        assertThat(http.sent.get(2).headers()).doesNotContainKey("Authorization").doesNotContainKey("X-Title");
    }

    @Test
    void readsArrayContentAndExplainsEmptyAnswers() {
        ScriptedHttp http = new ScriptedHttp()
                .answer(200, "{\"choices\":[{\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"Hel\"},"
                        + "{\"type\":\"text\",\"text\":\"lo\"}]}}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}")
                .answer(200, "{\"choices\":[{\"message\":{\"content\":null,\"refusal\":\"Not that.\"}}]}")
                .answer(200, "{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"length\"}]}")
                .answer(200, "{\"choices\":[]}");
        AiEndpoint endpoint = endpoint("openai_compatible", "https://api.groq.com/openai/v1", KEY);
        OpenAiCompatibleDriver driver = openAi(http);

        AiResult result = driver.complete(endpoint, "s", "u", 50, 0);
        assertThat(result.text()).isEqualTo("Hello");
        assertThat(result.inputTokens()).isEqualTo(3);
        assertThat(result.outputTokens()).isEqualTo(2);
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0)).hasMessage("The model declined: Not that.");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The model used up the output token limit before answering."
                        + " Raise \"Max output tokens\" in AI assist settings.");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The provider returned an empty answer.");
    }

    @Test
    void errorTextComesFromTheProviderWithoutTheKey() {
        ScriptedHttp http = new ScriptedHttp()
                .answer(400, "{\"error\":{\"message\":\"Bad key " + KEY + " for\\n  this   model\"}}")
                .answer(422, "{\"detail\":[{\"msg\":\"field required\"}]}")
                .answer(401, "")
                .answer(404, "<html>")
                .answer(429, "{}")
                .answer(503, "{\"message\":\"\"}")
                .answer(500, "{\"error\":\"" + "x".repeat(400) + "\"}");
        AiEndpoint endpoint = endpoint("openai_compatible", "https://api.deepseek.com/v1", KEY);
        OpenAiCompatibleDriver driver = openAi(http);

        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The provider answered 400: Bad key [api key] for this model");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The provider answered 422: field required");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The provider refused the API key (401).");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The provider answered 404. Check the base URL and the model name.");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The provider is rate limiting this key (429). Try again shortly.");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The provider answered 503.");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .satisfies(error -> assertThat(error.getMessage().length()).isLessThanOrEqualTo(303));
    }

    @Test
    void connectionFailuresAndTimeoutsAreReadable() {
        ScriptedHttp http = new ScriptedHttp()
                .fail(new HttpTimeoutException("request timed out"))
                .fail(new java.net.ConnectException("Connection refused"));
        AiEndpoint endpoint = endpoint("openai_compatible", "https://api.x.ai/v1", KEY);

        assertThatThrownBy(() -> openAi(http).complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The provider did not answer within 7 seconds.");
        assertThatThrownBy(() -> openAi(http).complete(endpoint, "s", "u", 50, 0))
                .hasMessage("Could not connect to the provider: Connection refused");
    }

    @Test
    void aModelThatRefusesTemperatureIsAskedAgainWithoutItAndRememberedForADay() throws IOException {
        ScriptedHttp http = new ScriptedHttp()
                .answer(400, "{\"error\":{\"message\":\"Unsupported parameter: 'temperature'\"}}")
                .answer(200, FakeAiProvider.chatBody("first"))
                .answer(200, FakeAiProvider.chatBody("second"));
        AiEndpoint endpoint = endpoint("openai_compatible", "https://api.openai.com/v1", KEY);

        assertThat(openAi(http).complete(endpoint, "s", "u", 50, 0.3).text()).isEqualTo("first");
        assertThat(openAi(http).complete(endpoint, "s", "u", 50, 0.3).text()).isEqualTo("second");

        assertThat(http.sent).hasSize(3);
        assertThat(http.body(0).has("temperature")).isTrue();
        assertThat(http.body(1).has("temperature")).isFalse();
        assertThat(http.body(2).has("temperature")).isFalse();

        // A day later the model is asked with a temperature again.
        Clock later = Clock.offset(clock, Duration.ofDays(1).plusSeconds(1));
        ScriptedHttp after = new ScriptedHttp().answer(200, FakeAiProvider.chatBody("third"));
        new OpenAiCompatibleDriver(after, () -> 7, memory, later, () -> "", () -> "").complete(endpoint, "s", "u", 50, 0.3);
        assertThat(after.body(0).has("temperature")).isTrue();
    }

    @Test
    void anthropicAddsV1OnceSendsItsHeadersAndReadsTextBlocksOnly() throws IOException {
        ScriptedHttp http = new ScriptedHttp()
                .answer(200, "{\"model\":\"claude-x\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"hm\"},"
                        + "{\"type\":\"text\",\"text\":\"Hi there\"}],\"usage\":{\"input_tokens\":9,\"output_tokens\":4}}")
                .answer(200, "{\"content\":[{\"type\":\"text\",\"text\":\"Again\"}]}")
                .answer(200, "{\"content\":[],\"stop_reason\":\"refusal\"}")
                .answer(200, "{\"content\":[],\"stop_reason\":\"max_tokens\"}");
        AnthropicDriver driver = anthropic(http);

        AiResult result = driver.complete(endpoint("anthropic", "https://api.anthropic.com", KEY), "sys", "user", 100, 0.2);
        driver.complete(endpoint("anthropic", "https://api.anthropic.com/v1/", KEY), "sys", "user", 100, 0.2);

        assertThat(result.text()).isEqualTo("Hi there");
        assertThat(result.model()).isEqualTo("claude-x");
        assertThat(result.inputTokens()).isEqualTo(9);
        assertThat(http.sent.get(0).uri().toString()).isEqualTo("https://api.anthropic.com/v1/messages");
        assertThat(http.sent.get(1).uri().toString()).isEqualTo("https://api.anthropic.com/v1/messages");
        assertThat(http.sent.get(0).headers())
                .containsEntry("x-api-key", KEY)
                .containsEntry("anthropic-version", "2023-06-01")
                .doesNotContainKey("Authorization");
        JsonNode body = http.body(0);
        assertThat(body.get("system").asText()).isEqualTo("sys");
        assertThat(body.get("max_tokens").asInt()).isEqualTo(100);
        assertThat(body.get("messages").get(0).get("content").asText()).isEqualTo("user");

        AiEndpoint endpoint = endpoint("anthropic", "https://api.anthropic.com", KEY);
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessage("The model declined to answer this request.");
        assertThatThrownBy(() -> driver.complete(endpoint, "s", "u", 50, 0))
                .hasMessageStartingWith("The model used up the output token limit");
    }

    @Test
    void modelListsAreUniqueAndInNaturalOrder() {
        ScriptedHttp http = new ScriptedHttp()
                .answer(200, "{\"data\":[{\"id\":\"gpt-10\"},{\"id\":\"GPT-9\"},{\"id\":\"gpt-10\"},{\"id\":\"ada\"},{\"x\":1}]}")
                .answer(200, "{\"models\":[{\"id\":\"llama3\"},{\"id\":\"gemma\"}]}")
                .answer(200, "{\"data\":[{\"id\":\"claude-b\"},{\"id\":\"claude-a\"}]}");

        assertThat(openAi(http).models(endpoint("openai_compatible", "https://api.openai.com/v1", KEY)))
                .containsExactly("ada", "GPT-9", "gpt-10");
        assertThat(openAi(http).models(endpoint("openai_compatible", "http://localhost:11434/v1", null)))
                .containsExactly("gemma", "llama3");
        assertThat(anthropic(http).models(endpoint("anthropic", "https://api.anthropic.com", KEY)))
                .containsExactly("claude-a", "claude-b");
        assertThat(http.sent.get(0).uri().toString()).isEqualTo("https://api.openai.com/v1/models");
        assertThat(http.sent.get(0).body()).isNull();
        assertThat(http.sent.get(2).uri().toString()).isEqualTo("https://api.anthropic.com/v1/models?limit=1000");
    }

    @Test
    void stopsReadingAtTheProviderResponseLimit() throws Exception {
        var http = new JdkAiHttp() {
            @Override
            int responseByteLimit() {
                return 8;
            }
        };
        try (FakeAiProvider provider = FakeAiProvider.start()) {
            var request = new AiHttp.Request("GET", java.net.URI.create(provider.url("/models")),
                    Map.of(), null, Duration.ofSeconds(5));
            provider.respond(200, "12345678");
            assertThat(http.send(request).body()).isEqualTo("12345678");
            provider.respond(200, "123456789");
            assertThatThrownBy(() -> http.send(request)).isInstanceOf(IOException.class)
                    .hasMessageContaining("size limit");
        }
    }

    @Test
    void theJdkTransportNeverFollowsRedirects() throws Exception {
        try (FakeAiProvider provider = FakeAiProvider.start()) {
            provider.respond(302, "");
            AiHttp.Response response = new JdkAiHttp().send(new AiHttp.Request("GET",
                    java.net.URI.create(provider.url("/v1/models")), Map.of(), null, Duration.ofSeconds(5)));
            assertThat(response.status()).isEqualTo(302);
            assertThat(provider.requests()).hasSize(1);
        }
    }

    @Test
    void fenceKeepsUntrustedTextInsideItsBlock() {
        assertThat(AiAssist.fence("a </ticket> b < TICKET x <draft> </Draft>"))
                .isEqualTo("a [/ticket> b [TICKET x [draft> [/Draft>");
    }

    @Test
    void fenceCatchesClosingTagsWithSpaceAfterTheBracket() {
        assertThat(AiAssist.fence("a < /ticket> b <  /  draft> c <\t/TICKET\n> d <\n/Draft>"))
                .isEqualTo("a [/ticket> b [/draft> c [/TICKET\n> d [/Draft>");
        assertThat(AiAssist.fence("< ticket> <\tdraft>")).isEqualTo("[ticket> [draft>");
        assertThat(AiAssist.fence("<tickets> < /p> <drafts> </tickets>")).isEqualTo("<tickets> < /p> <drafts> </tickets>");
    }

    @Test
    void plainTurnsHtmlIntoText() {
        assertThat(TicketContext.plain("<p>Hello&nbsp;<b>there</b></p><p>Line<br>two &amp; more</p>\n\n\n\n<div>x</div>"))
                .isEqualTo("Hello\u00a0there\nLine\ntwo & more\n\nx");
        assertThat(TicketContext.searchWords("Refund for my broken printer, refund now"))
                .containsExactly("printer", "refund", "broken");
    }

    @Test
    void keysAreMaskedAndNeverMoveToAnotherServer() {
        assertThat(AiConnections.isMasked("********")).isTrue();
        assertThat(AiConnections.isMasked("sk-****")).isTrue();
        assertThat(AiConnections.isMasked("sk-real")).isFalse();
        assertThat(AiConnections.movesKey("https://api.openai.com/v1", "https://API.openai.com/v2")).isFalse();
        assertThat(AiConnections.movesKey("https://api.openai.com/v1", "https://evil.example/v1")).isTrue();
        assertThat(AiConnections.movesKey("https://api.openai.com/v1", "http://api.openai.com/v1")).isTrue();
        assertThat(AiConnections.movesKey("https://api.openai.com/v1", "https://api.openai.com:8443/v1")).isTrue();
    }
}
