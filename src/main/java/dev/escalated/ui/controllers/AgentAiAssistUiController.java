package dev.escalated.ui.controllers;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.Ticket;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.services.ValidationFailedException;
import dev.escalated.services.ai.AiAssist;
import dev.escalated.services.ai.AiProviderException;
import dev.escalated.services.ai.AiSettings;
import dev.escalated.ui.AgentUiPages;
import dev.escalated.ui.UiInput;
import dev.escalated.ui.UiRoutes;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI assist for agents (docs/ai-assist.md), escalated-laravel's {@code AiAssistController}. Each
 * endpoint answers 404 while AI assist or its feature is off, 404 for a ticket the agent cannot
 * see, 429 over the per-agent rate limit and 422 with a readable message when the provider fails.
 * Nothing is sent or saved on the ticket: the answer goes back to the agent's browser only.
 */
@RestController
@ConditionalOnProperty(prefix = "escalated.ui", name = "enabled", havingValue = "true")
@RequestMapping(UiRoutes.PREFIX + "/agent")
public class AgentAiAssistUiController {

    static final String TOO_MANY = "Too many AI requests. Try again in a minute.";

    private final AiSettings settings;
    private final AiAssist assist;
    private final AgentUiPages pages;
    private final AgentProfileRepository agents;

    public AgentAiAssistUiController(AiSettings settings, AiAssist assist, AgentUiPages pages,
                                     AgentProfileRepository agents) {
        this.settings = settings;
        this.assist = assist;
        this.pages = pages;
        this.agents = agents;
    }

    /** {@code escalated.agent.tickets.ai.suggest-reply}: {@code {draft}}. */
    @PostMapping("/tickets/{ticket}/ai/suggest-reply")
    public ResponseEntity<?> suggestReply(@PathVariable("ticket") String reference, Authentication authentication) {
        if (!settings.featureEnabled("suggest_reply")) {
            return notFound();
        }
        // Visibility applies to the lookup: a ticket this agent cannot see is a 404.
        Ticket ticket = pages.resolve(reference);
        AgentProfile agent = agent(authentication);
        return answer(agent, () -> Map.of("draft", assist.suggestReply(ticket, agent)));
    }

    /** {@code escalated.agent.tickets.ai.summarize}: {@code {summary}}. */
    @PostMapping("/tickets/{ticket}/ai/summarize")
    public ResponseEntity<?> summarize(@PathVariable("ticket") String reference, Authentication authentication) {
        if (!settings.featureEnabled("summarize")) {
            return notFound();
        }
        Ticket ticket = pages.resolve(reference);
        AgentProfile agent = agent(authentication);
        return answer(agent, () -> Map.of("summary", assist.summarize(ticket, agent)));
    }

    /**
     * {@code escalated.agent.ai.rewrite}: {@code text} (up to 10,000 characters), {@code action}
     * (improve, shorten, formal, friendly, proofread or translate) and, to translate,
     * {@code language}. Answers {@code {text}}.
     */
    @PostMapping("/ai/rewrite")
    public ResponseEntity<?> rewrite(HttpServletRequest request, Authentication authentication) {
        if (!settings.featureEnabled("rewrite")) {
            return notFound();
        }
        UiInput input;
        try {
            input = UiInput.of(request);
        } catch (ValidationFailedException malformed) {
            return invalid(malformed.getErrors());
        }
        Map<String, List<String>> errors = new LinkedHashMap<>();
        Object rawText = input.raw("text");
        String text = rawText instanceof String given ? given : null;
        if (text == null || text.isBlank()) {
            errors.put("text", List.of("The text field is required."));
        } else if (text.codePointCount(0, text.length()) > AiAssist.MAX_REWRITE_CHARACTERS) {
            errors.put("text", List.of("The text field must not be greater than " + AiAssist.MAX_REWRITE_CHARACTERS
                    + " characters."));
        }
        String action = input.string("action");
        if (action == null) {
            errors.put("action", List.of("The action field is required."));
        } else if (!AiAssist.REWRITE_ACTIONS.contains(action)) {
            errors.put("action", List.of("The selected action is invalid."));
        }
        String language = input.string("language");
        if ("translate".equals(action) && language == null) {
            errors.put("language", List.of("The language field is required when action is translate."));
        } else if (language != null && language.codePointCount(0, language.length()) > 60) {
            errors.put("language", List.of("The language field must not be greater than 60 characters."));
        }
        if (!errors.isEmpty()) {
            return invalid(errors);
        }
        AgentProfile agent = agent(authentication);
        return answer(agent, () -> Map.of("text", assist.rewrite(text, action, language, agent)));
    }

    private ResponseEntity<?> answer(AgentProfile agent, Supplier<Map<String, String>> call) {
        if (agent == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "This action is unauthorized."));
        }
        Long retryAfter = assist.attempt(agent);
        if (retryAfter != null) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", String.valueOf(retryAfter))
                    .body(Map.of("message", TOO_MANY));
        }
        try {
            return ResponseEntity.ok(call.get());
        } catch (AiProviderException e) {
            return ResponseEntity.unprocessableEntity().body(Map.of("message", e.getMessage()));
        }
    }

    private AgentProfile agent(Authentication authentication) {
        return authentication == null ? null : agents.findByEmail(authentication.getName()).orElse(null);
    }

    private static ResponseEntity<?> notFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Not found."));
    }

    static ResponseEntity<?> invalid(Map<String, List<String>> errors) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", errors.values().iterator().next().get(0));
        body.put("errors", errors);
        return ResponseEntity.unprocessableEntity().body(body);
    }
}
