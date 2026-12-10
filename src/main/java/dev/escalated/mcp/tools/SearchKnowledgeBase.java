package dev.escalated.mcp.tools;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.mcp.McpCaller;
import dev.escalated.mcp.McpTool;
import dev.escalated.mcp.TicketPresenter;
import dev.escalated.mcp.ToolException;
import dev.escalated.models.KnowledgeBaseArticle;
import dev.escalated.repositories.KnowledgeBaseArticleRepository;
import dev.escalated.services.AgentPanelService;
import dev.escalated.services.SettingsService;
import dev.escalated.ui.UiRoutes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.Order;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

@Component
@Order(3)
public class SearchKnowledgeBase extends McpTool {

    public static final int DEFAULT_LIMIT = 5;
    public static final int MAX_LIMIT = 10;
    private static final int EXCERPT = 300;

    private final KnowledgeBaseArticleRepository articles;
    private final EscalatedProperties properties;
    private final SettingsService settings;
    private final ObjectProvider<UiRoutes> routes;

    public SearchKnowledgeBase(KnowledgeBaseArticleRepository articles, EscalatedProperties properties,
                               SettingsService settings, ObjectProvider<UiRoutes> routes) {
        this.articles = articles;
        this.properties = properties;
        this.settings = settings;
        this.routes = routes;
    }

    @Override
    public String name() {
        return "search_knowledge_base";
    }

    @Override
    public String title() {
        return "Search the knowledge base";
    }

    @Override
    public String description() {
        return "Search published knowledge base articles. Returns each match's title, public URL (when the help center "
                + "is public) and a short excerpt.";
    }

    @Override
    protected Map<String, Object> properties() {
        Map<String, Object> schema = new LinkedHashMap<>();
        Map<String, Object> query = property("string", "Words to search for.");
        query.put("minLength", 2);
        schema.put("query", query);
        Map<String, Object> limit = property("integer",
                "How many articles to return (default " + DEFAULT_LIMIT + ", at most " + MAX_LIMIT + ").");
        limit.put("minimum", 1);
        limit.put("maximum", MAX_LIMIT);
        schema.put("limit", limit);
        return schema;
    }

    @Override
    protected List<String> required() {
        return List.of("query");
    }

    @Override
    public List<String> permissionsFor(Map<String, Object> arguments) {
        return List.of("kb.view");
    }

    @Override
    public Map<String, Object> validate(Map<String, Object> arguments, List<String> errors) {
        Map<String, Object> valid = new LinkedHashMap<>();
        put(valid, "query", string(arguments, "query", true, 2, 200, null, errors));
        put(valid, "limit", integer(arguments, "limit", 1, MAX_LIMIT, errors));
        return valid;
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> arguments, McpCaller caller) {
        if (!properties.getKnowledgeBase().isEnabled()) {
            throw new ToolException("The knowledge base is turned off on this help desk.");
        }
        String query = ((String) arguments.get("query")).trim();
        int limit = (Integer) arguments.getOrDefault("limit", DEFAULT_LIMIT);
        boolean linkable = linkable();
        List<Map<String, Object>> results = articles
                .searchForAgents(AgentPanelService.likePattern(query), PageRequest.of(0, limit))
                .stream()
                .map(article -> row(article, linkable))
                .toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("articles", results);
        result.put("count", results.size());
        return result;
    }

    private Map<String, Object> row(KnowledgeBaseArticle article, boolean linkable) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", article.getId());
        row.put("title", article.getTitle());
        row.put("url", linkable ? url(article.getSlug()) : null);
        String text = TicketPresenter.text(article.getContent()).replaceAll("\\s+", " ");
        row.put("excerpt", text.codePointCount(0, text.length()) > EXCERPT
                ? text.substring(0, text.offsetByCodePoints(0, EXCERPT)).stripTrailing() + "..."
                : text);
        return row;
    }

    /** Articles have a public URL when the pages are served and the help center is public. */
    private boolean linkable() {
        UiRoutes table = routes.getIfAvailable();
        if (table == null || !table.all().containsKey("escalated.customer.kb.show")) {
            return false;
        }
        return settings.get("knowledge_base_public").map(v -> "1".equals(v) || "true".equalsIgnoreCase(v)).orElse(true);
    }

    private String url(String slug) {
        String path = routes.getObject().url("escalated.customer.kb.show", slug);
        try {
            return ServletUriComponentsBuilder.fromCurrentContextPath().path(path).toUriString();
        } catch (IllegalStateException outsideARequest) {
            return path;
        }
    }
}
