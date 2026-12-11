package dev.escalated.ui;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The named routes the shared pages ask for with Ziggy's {@code route(name, params)}.
 *
 * <p>Laravel hosts get {@code route()} from Ziggy. Here {@link #script()} defines a compatible
 * {@code window.route} from this table (the built-in root page includes it; a custom root view gets
 * it as {@code routesScript}). A name with no route here answers {@code '#'} and a console
 * warning, so a page whose secondary screens this port does not serve yet still renders.
 *
 * <p>A host adds or moves a route with {@link #register}.
 */
public class UiRoutes {

    /** Where every Escalated page lives. The mappings are fixed at {@code /escalated}. */
    public static final String PREFIX = "/escalated";

    private static final Pattern PARAMETER = Pattern.compile("\\{(\\w+)\\??}");

    private final Map<String, String> routes = new LinkedHashMap<>();

    public UiRoutes() {
        // Agent
        register("escalated.agent.dashboard", "/agent");
        register("escalated.agent.tickets.index", "/agent/tickets");
        register("escalated.agent.tickets.bulk", "/agent/tickets/bulk");
        register("escalated.agent.tickets.show", "/agent/tickets/{ticket}");
        register("escalated.agent.tickets.reply", "/agent/tickets/{ticket}/reply");
        register("escalated.agent.tickets.note", "/agent/tickets/{ticket}/note");
        register("escalated.agent.tickets.assign", "/agent/tickets/{ticket}/assign");
        register("escalated.agent.tickets.status", "/agent/tickets/{ticket}/status");
        register("escalated.agent.tickets.priority", "/agent/tickets/{ticket}/priority");
        register("escalated.agent.tickets.tags", "/agent/tickets/{ticket}/tags");
        register("escalated.agent.tickets.department", "/agent/tickets/{ticket}/department");
        register("escalated.agent.tickets.macro", "/agent/tickets/{ticket}/macro");
        register("escalated.agent.tickets.follow", "/agent/tickets/{ticket}/follow");
        register("escalated.agent.tickets.custom-action", "/agent/tickets/{ticket}/actions/{action}");
        register("escalated.agent.tickets.snooze", "/agent/tickets/{ticket}/snooze");
        register("escalated.agent.tickets.unsnooze", "/agent/tickets/{ticket}/unsnooze");
        // The agent panel's data (ADR 2026-11-05-agent-panel-data).
        register("escalated.agent.tickets.read", "/agent/tickets/{ticket}/read");
        register("escalated.agent.tickets.unread", "/agent/tickets/{ticket}/unread");
        register("escalated.agent.status", "/agent/status");
        register("escalated.agent.kb.search", "/agent/kb/search");
        register("escalated.agent.ai.rewrite", "/agent/ai/rewrite");
        register("escalated.agent.tickets.ai.suggest-reply", "/agent/tickets/{ticket}/ai/suggest-reply");
        register("escalated.agent.tickets.ai.summarize", "/agent/tickets/{ticket}/ai/summarize");
        register("escalated.agent.notifications.index", "/agent/notifications");
        register("escalated.agent.notifications.read", "/agent/notifications/{id}/read");
        register("escalated.agent.notifications.read-all", "/agent/notifications/read-all");
        // Connect an AI assistant over MCP (docs/mcp.md); 404 until an admin turns MCP on.
        register("escalated.agent.mcp.index", "/agent/ai-assistants");
        register("escalated.agent.mcp.tokens.store", "/agent/ai-assistants/tokens");
        register("escalated.agent.mcp.tokens.destroy", "/agent/ai-assistants/tokens/{token}");
        // End Chat on the agent ticket page; Laravel serves it at /admin/chat/{session}/end under this name.
        register("escalated.admin.chat.end", "/agent/chat/{session}/end");
        // Live chat transfer from TicketShow's action bar, from the agent's browser session like End Chat.
        register("escalated.admin.chat.transfer", "/agent/chat/{session}/transfer");
        // Customer
        register("escalated.customer.tickets.index", "");
        register("escalated.customer.tickets.create", "/create");
        register("escalated.customer.tickets.store", "");
        register("escalated.customer.tickets.show", "/{ticket}");
        register("escalated.customer.tickets.reply", "/{ticket}/reply");
        register("escalated.customer.tickets.close", "/{ticket}/close");
        register("escalated.customer.tickets.reopen", "/{ticket}/reopen");
        register("escalated.customer.tickets.rate", "/{ticket}/rate");
        // Admin
        register("escalated.admin.settings", "/admin/settings");
        register("escalated.admin.settings.update", "/admin/settings");
        register("escalated.admin.settings.csat", "/admin/settings/csat");
        register("escalated.admin.settings.csat.update", "/admin/settings/csat");
        register("escalated.admin.settings.data-retention", "/admin/settings/data-retention");
        register("escalated.admin.settings.data-retention.update", "/admin/settings/data-retention");
        register("escalated.admin.settings.database", "/admin/settings/database");
        register("escalated.admin.settings.database.test", "/admin/settings/database/test");
        register("escalated.admin.settings.database.update", "/admin/settings/database");
        register("escalated.admin.settings.email", "/admin/settings/email");
        register("escalated.admin.settings.email.update", "/admin/settings/email");
        // Single sign-on (ADR 2026-10-29-configurable-access-features).
        register("escalated.admin.settings.sso", "/admin/settings/sso");
        register("escalated.admin.settings.sso.update", "/admin/settings/sso");
        register("escalated.admin.settings.ai", "/admin/settings/ai");
        register("escalated.admin.settings.ai.update", "/admin/settings/ai");
        register("escalated.admin.settings.ai.usage", "/admin/settings/ai/usage");
        register("escalated.admin.settings.ai.test", "/admin/settings/ai/test");
        register("escalated.admin.settings.ai.models", "/admin/settings/ai/models");
        register("escalated.admin.settings.ai.connections.store", "/admin/settings/ai/connections");
        register("escalated.admin.settings.ai.connections.update", "/admin/settings/ai/connections/{connection}");
        register("escalated.admin.settings.ai.connections.destroy", "/admin/settings/ai/connections/{connection}");
        register("escalated.admin.settings.mcp", "/admin/settings/mcp");
        register("escalated.admin.settings.mcp.update", "/admin/settings/mcp");
        register("escalated.sso.login", "/sso/login");
        register("escalated.admin.settings.public-tickets", "/admin/settings/public-tickets");
        register("escalated.admin.settings.public-tickets.update", "/admin/settings/public-tickets");
        // Two-factor enrolment and the challenge (ADR 2026-10-29-configurable-access-features).
        register("escalated.admin.two-factor.index", "/admin/settings/two-factor");
        register("escalated.admin.two-factor.setup", "/admin/settings/two-factor/setup");
        register("escalated.admin.two-factor.confirm", "/admin/settings/two-factor/confirm");
        register("escalated.admin.two-factor.disable", "/admin/settings/two-factor/disable");
        register("escalated.two-factor.challenge", "/two-factor/challenge");
        register("escalated.two-factor.verify", "/two-factor/challenge");
        resource("workflows", "workflow", "/admin/workflows/{workflow}");
        register("escalated.admin.workflows.toggle", "/admin/workflows/{workflow}/toggle");
        register("escalated.admin.workflows.reorder", "/admin/workflows/reorder");
        register("escalated.admin.workflows.logs", "/admin/workflows/logs");
        register("escalated.admin.workflows.workflow-logs", "/admin/workflows/{workflow}/logs");
        resource("automations", "automation", "/admin/automations/{automation}/edit");
        resource("departments", "department", "/admin/departments/{department}/edit");
        register("escalated.admin.tags.index", "/admin/tags");
        register("escalated.admin.tags.store", "/admin/tags");
        register("escalated.admin.tags.update", "/admin/tags/{tag}");
        register("escalated.admin.tags.destroy", "/admin/tags/{tag}");
        register("escalated.admin.agents.search", "/admin/agents/search");
        register("escalated.admin.tickets.index", "/admin/tickets");
        register("escalated.admin.tickets.bulk", "/admin/tickets/bulk");
        register("escalated.admin.tickets.show", "/admin/tickets/{ticket}");
        for (String action : new String[] {"reply", "note", "assign", "status", "priority", "tags", "department",
                "macro", "follow", "snooze", "unsnooze"}) {
            register("escalated.admin.tickets." + action, "/admin/tickets/{ticket}/" + action);
        }
        register("escalated.admin.saved-views.index", "/admin/saved-views");
        register("escalated.admin.saved-views.store", "/admin/saved-views");
        register("escalated.admin.saved-views.update", "/admin/saved-views/{savedView}");
        register("escalated.admin.saved-views.destroy", "/admin/saved-views/{savedView}");
        for (String plural : new String[] {"macros", "canned-responses"}) {
            register("escalated.admin." + plural + ".index", "/admin/" + plural);
            register("escalated.admin." + plural + ".store", "/admin/" + plural);
            register("escalated.admin." + plural + ".update", "/admin/" + plural + "/{id}");
            register("escalated.admin." + plural + ".destroy", "/admin/" + plural + "/{id}");
        }
        resource("webhooks", "webhook", "/admin/webhooks/{webhook}/edit");
        resource("sla-policies", "sla_policy", "/admin/sla-policies/{sla_policy}/edit");
        resource("escalation-rules", "escalation_rule", "/admin/escalation-rules/{escalation_rule}/edit");
        resource("statuses", "status", "/admin/statuses/{status}/edit");
        resource("custom-fields", "custom_field", "/admin/custom-fields/{custom_field}/edit");
        register("escalated.admin.custom-fields.reorder", "/admin/custom-fields/reorder");
        resource("custom-objects", "custom_object", "/admin/custom-objects/{custom_object}/edit");
        register("escalated.admin.custom-objects.records", "/admin/custom-objects/{custom_object}/records");
        register("escalated.admin.custom-objects.records.store", "/admin/custom-objects/{custom_object}/records");
        register("escalated.admin.custom-objects.records.update",
                "/admin/custom-objects/{custom_object}/records/{record}");
        register("escalated.admin.custom-objects.records.destroy",
                "/admin/custom-objects/{custom_object}/records/{record}");
        register("escalated.admin.webhooks.deliveries", "/admin/webhooks/{webhook}/deliveries");
        register("escalated.admin.webhooks.retry", "/admin/webhooks/deliveries/{delivery}/retry");
        register("escalated.admin.users.index", "/admin/users");
        register("escalated.admin.users.role", "/admin/users/{user}/role");
        register("escalated.admin.users.roles", "/admin/users/{user}/roles");
        resource("roles", "role", "/admin/roles/{role}/edit");
        resource("skills", "skill", "/admin/skills/{skill}/edit");
        register("escalated.admin.capacity.index", "/admin/capacity");
        register("escalated.admin.capacity.update", "/admin/capacity/{capacity}");
        resource("business-hours", "business_hour", "/admin/business-hours/{business_hour}/edit");
        register("escalated.admin.audit-log", "/admin/audit-log");
        register("escalated.admin.api-tokens.index", "/admin/api-tokens");
        register("escalated.admin.api-tokens.store", "/admin/api-tokens");
        register("escalated.admin.api-tokens.update", "/admin/api-tokens/{id}");
        register("escalated.admin.api-tokens.destroy", "/admin/api-tokens/{id}");
        resource("kb-articles", "kb_article", "/admin/kb-articles/{kb_article}/edit");
        register("escalated.admin.kb-categories.index", "/admin/kb-categories");
        register("escalated.admin.kb-categories.store", "/admin/kb-categories");
        register("escalated.admin.kb-categories.update", "/admin/kb-categories/{kb_category}");
        register("escalated.admin.kb-categories.destroy", "/admin/kb-categories/{kb_category}");
        register("escalated.customer.kb.index", "/kb");
        register("escalated.customer.kb.show", "/kb/{slug}");
        register("escalated.customer.kb.feedback", "/kb/{slug}/feedback");
        register("escalated.guest.tickets.create", "/guest/create");
        register("escalated.guest.tickets.store", "/guest");
        register("escalated.guest.tickets.show", "/guest/{token}");
        register("escalated.guest.tickets.reply", "/guest/{token}/reply");
        register("escalated.guest.tickets.rate", "/guest/{token}/rate");
        register("escalated.guest.verification", "/api/guest/verification");
        register("escalated.guest.lookup", "/api/guest/lookup");
        register("escalated.admin.reports", "/admin/reports");
        for (String report : new String[] {"dashboard", "agents", "sla", "csat", "comparison", "sla-trends",
                "response-times", "frt", "resolution-times", "resolution", "agent-ranking", "cohorts"}) {
            register("escalated.admin.reports." + report, "/admin/reports/" + report);
        }
        register("escalated.admin.reports.agent-detail", "/admin/reports/agent/{id}/detail");
        register("escalated.attachments.download", "/attachments/{attachment}/download");
        // Import wizard (Laravel's escalated.admin.import.*)
        register("escalated.admin.import.index", "/admin/import");
        register("escalated.admin.import.connect", "/admin/import/{platform}/connect");
        register("escalated.admin.import.test-connection", "/admin/import/{platform}/test-connection");
        register("escalated.admin.import.mapping", "/admin/import/{platform}/mapping");
        register("escalated.admin.import.review", "/admin/import/{platform}/review");
        register("escalated.admin.import.start", "/admin/import/{platform}/start");
        register("escalated.admin.import.progress", "/admin/import/progress/{jobId}");
        register("escalated.admin.import.status", "/admin/import/status/{jobId}");
        register("escalated.admin.import.pause", "/admin/import/pause/{jobId}");
        register("escalated.admin.import.resume", "/admin/import/resume/{jobId}");
        register("escalated.admin.import.cancel", "/admin/import/cancel/{jobId}");
        // Plugins (the plugin contract). No upload route: plugins are installed by the deployer.
        register("escalated.admin.plugins.index", "/admin/plugins");
        register("escalated.admin.plugins.activate", "/admin/plugins/{slug}/activate");
        register("escalated.admin.plugins.deactivate", "/admin/plugins/{slug}/deactivate");
        register("escalated.admin.plugins.destroy", "/admin/plugins/{slug}");
    }

    /** Laravel's resource routes (less {@code show}), with the edit page at {@code edit}. */
    private void resource(String plural, String parameter, String edit) {
        String base = "/admin/" + plural;
        String member = base + "/{" + parameter + "}";
        register("escalated.admin." + plural + ".index", base);
        register("escalated.admin." + plural + ".create", base + "/create");
        register("escalated.admin." + plural + ".store", base);
        register("escalated.admin." + plural + ".edit", edit);
        register("escalated.admin." + plural + ".update", member);
        register("escalated.admin." + plural + ".destroy", member);
    }

    /** Adds or replaces a route. {@code uri} is relative to {@link #PREFIX} unless it starts with {@code //}. */
    public final void register(String name, String uri) {
        routes.put(name, uri.startsWith("//") ? uri.substring(1) : PREFIX + uri);
    }

    /**
     * Points every admin page's name at {@code basePath} instead of {@code /escalated/admin}: the
     * embedded admin (ADR 2026-11-05-embeddable-admin). The two-factor enrolment pages stay.
     * Called by {@link EscalatedEmbed} when embedding is on; the names themselves never change.
     */
    public final void mountAdminAt(String basePath) {
        routes.replaceAll((name, uri) -> EscalatedEmbed.moves(uri)
                ? basePath + uri.substring(EscalatedEmbed.ADMIN.length())
                : uri);
    }

    /**
     * The name of the route serving {@code path}, or null: a name whose URI is exactly the path
     * first, then one whose placeholders match its segments, in table order.
     */
    public String nameOf(String path) {
        if (path == null) {
            return null;
        }
        for (Map.Entry<String, String> route : routes.entrySet()) {
            if (route.getValue().equals(path)) {
                return route.getKey();
            }
        }
        for (Map.Entry<String, String> route : routes.entrySet()) {
            String uri = route.getValue();
            if (!uri.contains("{")) {
                continue;
            }
            StringBuilder regex = new StringBuilder();
            Matcher matcher = PARAMETER.matcher(uri);
            int last = 0;
            while (matcher.find()) {
                regex.append(Pattern.quote(uri.substring(last, matcher.start()))).append("[^/]+");
                last = matcher.end();
            }
            regex.append(Pattern.quote(uri.substring(last)));
            if (path.matches(regex.toString())) {
                return route.getKey();
            }
        }
        return null;
    }

    public Map<String, String> all() {
        return Collections.unmodifiableMap(routes);
    }

    /** The URL of {@code name}, its parameters filled in order. */
    public String url(String name, Object... parameters) {
        String uri = routes.get(name);
        if (uri == null) {
            throw new IllegalArgumentException("No Escalated route named " + name);
        }
        Matcher matcher = PARAMETER.matcher(uri);
        StringBuilder url = new StringBuilder();
        int index = 0;
        while (matcher.find()) {
            Object value = index < parameters.length ? parameters[index] : null;
            index++;
            String encoded = value == null ? "" : URLEncoder.encode(String.valueOf(value), StandardCharsets.UTF_8)
                    .replace("+", "%20");
            matcher.appendReplacement(url, Matcher.quoteReplacement(encoded));
        }
        matcher.appendTail(url);
        return url.toString();
    }

    /**
     * JavaScript defining {@code window.route} from this table, unless the host already has a
     * {@code route()} (Ziggy). Parameters work as in Ziggy: one value fills the first placeholder,
     * an array fills them in order, an object fills them by name and its other keys become the
     * query string.
     */
    public String script() {
        String table = Inertia.toJson(routes).replace("<", "\\u003c").replace(">", "\\u003e");
        return "(function(){var R=" + table + ";"
                + "function route(name,params){var uri=R[name];"
                + "if(uri===undefined){if(window.console){console.warn('[escalated] no route named '+name+' on this host');}return '#';}"
                + "var keys=[];uri.replace(/\\{(\\w+)\\??\\}/g,function(m,k){keys.push(k);return m;});"
                + "var values={},rest={};"
                + "if(params!==undefined&&params!==null){"
                + "if(typeof params!=='object'){values[keys[0]]=params;}"
                + "else if(Array.isArray(params)){params.forEach(function(v,i){values[keys[i]]=v;});}"
                + "else{Object.keys(params).forEach(function(k){if(keys.indexOf(k)>=0){values[k]=params[k];}else{rest[k]=params[k];}});}}"
                + "var url=uri.replace(/\\{(\\w+)\\??\\}/g,function(m,k){var v=values[k];"
                + "if(v!==null&&typeof v==='object'){v=v.reference!==undefined?v.reference:v.id;}"
                + "return v===undefined||v===null?'':encodeURIComponent(v);});"
                + "var q=Object.keys(rest).filter(function(k){return rest[k]!==undefined&&rest[k]!==null&&rest[k]!=='';})"
                + ".map(function(k){return encodeURIComponent(k)+'='+encodeURIComponent(rest[k]);}).join('&');"
                + "return q?url+'?'+q:url;}"
                + "route.routes=R;route.has=function(n){return R[n]!==undefined;};"
                + "if(typeof window.route!=='function'||window.route.name==='escalatedRouteShimMissing'){window.route=route;}"
                + "})();";
    }
}
