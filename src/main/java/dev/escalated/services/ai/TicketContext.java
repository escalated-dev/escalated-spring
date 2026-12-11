package dev.escalated.services.ai;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.KnowledgeBaseArticle;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.repositories.KnowledgeBaseArticleRepository;
import dev.escalated.repositories.ReplyRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.AgentPanelService;
import dev.escalated.ui.UiRoutes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.HtmlUtils;

/**
 * The ticket text an AI assist prompt carries (docs/ai-assist.md).
 *
 * <p>Subject, status, priority, department, requester name (email only when the admin allows it),
 * the public conversation oldest first, internal notes only when the admin allows them, and for
 * suggest-reply up to three matching published knowledge-base articles. The oldest messages are
 * dropped first to stay under {@code escalated.ai.max-context-characters}.
 */
@Component
public class TicketContext {

    public static final int MAX_ARTICLES = 3;
    public static final int ARTICLE_CHARACTERS = 1500;

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);
    private static final Set<String> CUSTOMER_TYPES = Set.of("customer", "guest", "requester", "contact", "user");

    private final AiSettings settings;
    private final ReplyRepository replies;
    private final TicketRepository tickets;
    private final KnowledgeBaseArticleRepository articles;
    private final ObjectProvider<EscalatedProperties> properties;

    public TicketContext(AiSettings settings, ReplyRepository replies, TicketRepository tickets,
                         KnowledgeBaseArticleRepository articles, ObjectProvider<EscalatedProperties> properties) {
        this.settings = settings;
        this.replies = replies;
        this.tickets = tickets;
        this.articles = articles;
        this.properties = properties;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public String build(Ticket loaded, boolean withKnowledgeBase) {
        // Loaded again inside this transaction, so the department and replies can be read.
        Ticket ticket = loaded.getId() == null ? loaded : tickets.findById(loaded.getId()).orElse(loaded);
        int limit = Math.max(2000, settings.maxContextCharacters());

        String header = header(ticket);
        String articleText = withKnowledgeBase ? articles(ticket) : "";
        int budget = limit - length(header) - length(articleText);

        List<String> messages = messages(ticket);
        int dropped = 0;

        // Drop the oldest messages until the rest fit; the newest one always stays, cut down if it
        // alone is too long.
        while (messages.size() > 1 && length(messages) > budget) {
            messages.remove(0);
            dropped++;
        }
        if (!messages.isEmpty() && length(messages) > budget) {
            messages.set(0, limit(messages.get(0), Math.max(500, budget), " [cut]"));
        }

        StringBuilder conversation = new StringBuilder("Conversation, oldest first:\n");
        if (dropped > 0) {
            conversation.append("(").append(dropped).append(" earlier message(s) left out for length.)\n");
        }
        conversation.append(messages.isEmpty() ? "(no messages)\n" : String.join("\n", messages));

        return (header + "\n" + conversation + (articleText.isEmpty() ? "" : "\n" + articleText)).strip();
    }

    private String header(Ticket ticket) {
        List<String> lines = new ArrayList<>();
        lines.add("Subject: " + plain(ticket.getSubject()));
        lines.add("Status: " + value(ticket.getStatus() == null ? null : ticket.getStatus().name()));
        lines.add("Priority: " + value(ticket.getPriority() == null ? null : ticket.getPriority().name()));
        lines.add("Department: " + (ticket.getDepartment() == null ? "none" : ticket.getDepartment().getName()));
        lines.add("Customer: " + plain(ticket.getRequesterName()));
        String email = ticket.getRequesterEmail();
        if (settings.bool("ai_include_customer_email") && email != null && !email.isEmpty()) {
            lines.add("Customer email: " + email);
        }
        return String.join("\n", lines) + "\n";
    }

    private List<String> messages(Ticket ticket) {
        List<String> entries = new ArrayList<>();

        String description = ticket.getBody() == null ? "" : ticket.getBody();
        if (!description.isBlank()) {
            add(entries, ticket.getCreatedAt(), "Customer (" + plain(ticket.getRequesterName()) + ")", description);
        }

        boolean notes = settings.bool("ai_include_internal_notes");
        List<Reply> thread = new ArrayList<>(notes
                ? replies.findByTicketIdOrderByCreatedAtAsc(ticket.getId())
                : replies.findByTicketIdAndInternalFalseOrderByCreatedAtAsc(ticket.getId()));
        thread.sort(Comparator.comparing(Reply::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(Reply::getId, Comparator.nullsFirst(Comparator.naturalOrder())));
        for (Reply reply : thread) {
            add(entries, reply.getCreatedAt(), author(ticket, reply), reply.getBody());
        }
        return entries;
    }

    private static void add(List<String> entries, Instant at, String who, String body) {
        String text = plain(body);
        if (text.isEmpty()) {
            return;
        }
        String when = at == null ? "" : WHEN.format(at);
        entries.add("[" + when + "] " + who + ":\n" + text + "\n");
    }

    private static String author(Ticket ticket, Reply reply) {
        String type = reply.getAuthorType() == null ? "" : reply.getAuthorType().toLowerCase(Locale.ROOT);
        boolean customer = CUSTOMER_TYPES.contains(type);
        String name = reply.getAuthorName();
        if (name == null || name.isBlank()) {
            name = customer ? ticket.getRequesterName() : ("system".equals(type) ? "System" : "Agent");
        }
        if (reply.isInternal()) {
            return "Internal note by agent (" + plain(name) + "), not visible to the customer";
        }
        return (customer ? "Customer" : "Agent") + " (" + plain(name) + ")";
    }

    private String articles(Ticket ticket) {
        boolean kbEnabled = properties.getIfAvailable(EscalatedProperties::new).getKnowledgeBase().isEnabled();
        if (!settings.bool("ai_knowledge_base") || !kbEnabled) {
            return "";
        }

        List<String> words = searchWords(ticket.getSubject());
        if (words.isEmpty()) {
            return "";
        }

        // Each word in turn, longest first, title matches before body matches within each.
        Map<Long, KnowledgeBaseArticle> found = new LinkedHashMap<>();
        for (String word : words) {
            for (KnowledgeBaseArticle article : articles.searchForAgents(
                    AgentPanelService.likePattern(word), PageRequest.of(0, MAX_ARTICLES))) {
                if (found.size() < MAX_ARTICLES) {
                    found.putIfAbsent(article.getId(), article);
                }
            }
            if (found.size() >= MAX_ARTICLES) {
                break;
            }
        }
        if (found.isEmpty()) {
            return "";
        }

        StringBuilder text = new StringBuilder("Knowledge base articles that may help:\n");
        for (KnowledgeBaseArticle article : found.values()) {
            text.append("\nTitle: ").append(plain(article.getTitle())).append("\n");
            if (article.getSlug() != null && !article.getSlug().isEmpty()) {
                text.append("Link: ").append(articleLink(article.getSlug())).append("\n");
            }
            text.append(limit(plain(article.getContent()), ARTICLE_CHARACTERS, " [cut]")).append("\n");
        }
        return text.toString();
    }

    private String articleLink(String slug) {
        String path = UiRoutes.PREFIX + "/kb/" + slug;
        String base = settings.config().getAppUrl();
        if (base != null && !base.isBlank()) {
            return HttpAiDriver.trimSlashes(base) + path;
        }
        try {
            return ServletUriComponentsBuilder.fromCurrentContextPath().path(path).toUriString();
        } catch (IllegalStateException outsideARequest) {
            return path;
        }
    }

    /** Words of 4 or more letters or digits from the subject, longest first, at most 5. */
    static List<String> searchWords(String subject) {
        Set<String> unique = new LinkedHashSet<>();
        for (String word : (subject == null ? "" : subject.toLowerCase(Locale.ROOT)).split("[^\\p{L}\\p{N}]+")) {
            if (word.codePointCount(0, word.length()) >= 4) {
                unique.add(word);
            }
        }
        List<String> words = new ArrayList<>(unique);
        words.sort(Comparator.comparingInt((String word) -> word.codePointCount(0, word.length())).reversed());
        return words.size() > 5 ? new ArrayList<>(words.subList(0, 5)) : words;
    }

    private static int length(List<String> messages) {
        int total = messages.size();
        for (String message : messages) {
            total += length(message);
        }
        return total;
    }

    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    /** At most {@code max} characters, then {@code end} when anything was cut. */
    static String limit(String text, int max, String end) {
        if (length(text) <= max) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, max)).stripTrailing() + end;
    }

    /**
     * HTML to plain text: block ends become line breaks, tags go, entities are decoded, runs of blank
     * lines collapse.
     */
    public static String plain(String html) {
        if (html == null) {
            return "";
        }
        String text = html.replaceAll("(?i)<\\s*br\\s*/?>", "\n");
        text = text.replaceAll("(?i)</\\s*(p|div|li|h[1-6]|blockquote|tr)\\s*>", "\n");
        text = text.replaceAll("<[^>]*>", "");
        text = HtmlUtils.htmlUnescape(text);
        text = text.replaceAll("[ \\t]+", " ");
        text = text.replaceAll(" *\\n *", "\n");
        text = text.replaceAll("\\n{3,}", "\n\n");
        return text.strip();
    }

    private static String value(String value) {
        return value == null ? "none" : value.toLowerCase(Locale.ROOT).replace('_', ' ');
    }
}
