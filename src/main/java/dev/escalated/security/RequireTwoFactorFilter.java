package dev.escalated.security;

import dev.escalated.services.TwoFactorService;
import dev.escalated.ui.EscalatedEmbed;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.NumberUtils;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The two-factor challenge between the host's login and the admin and agent pages and the plugin
 * endpoints those pages call with the same session (ADR
 * 2026-10-29-configurable-access-features), Laravel's {@code RequireTwoFactor}. While two-factor is
 * on, after the gates:
 *
 * <ul>
 *   <li>a user with a confirmed enrolment who has not passed the challenge in this session is sent to
 *       {@code /escalated/two-factor/challenge};
 *   <li>while two-factor is required, a staff user without one is sent to enrol and reaches nothing
 *       but the enrolment routes.
 * </ul>
 *
 * <p>A browser or Inertia visit is redirected (and a GET remembered, to return to); a JSON client
 * and every plugin endpoint call gets 403 with {@code two_factor_required: true}. API token requests are not session-based and are
 * not challenged. Runs inside Escalated's web security chain only.
 */
public class RequireTwoFactorFilter extends OncePerRequestFilter {

    public static final String CHALLENGE = "/escalated/two-factor/challenge";
    public static final String ENROLMENT = "/escalated/admin/settings/two-factor";

    /** Called by plugin page scripts, with the session of the admin whose browser runs them. */
    private static final String PLUGIN_ENDPOINTS = "/escalated/api/plugins";

    /** Customers download here too; only what somebody gets as staff needs two-factor. */
    private static final Pattern DOWNLOAD = Pattern.compile("/escalated/attachments/([^/]+)/download");

    private final TwoFactorService twoFactor;
    private final MatchedRoute routes;
    private final EscalatedAuthorization authorization;
    private final AttachmentAccess attachments;

    /** Finds out who may download an attachment without two-factor from the application it runs in. */
    public RequireTwoFactorFilter(TwoFactorService twoFactor) {
        this(twoFactor, new MatchedRoute(), null, null);
    }

    RequireTwoFactorFilter(TwoFactorService twoFactor, MatchedRoute routes, EscalatedAuthorization authorization,
                           AttachmentAccess attachments) {
        this.twoFactor = twoFactor;
        this.routes = routes;
        this.authorization = authorization;
        this.attachments = attachments;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = path(request);
        return !(path.equals("/escalated/admin") || path.startsWith("/escalated/admin/")
                || path.equals("/escalated/agent") || path.startsWith("/escalated/agent/")
                || isPluginEndpoint(path) || DOWNLOAD.matcher(path).matches());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication user = SecurityContextHolder.getContext().getAuthentication();
        if (!twoFactor.enabled() || user == null || !user.isAuthenticated()
                || user instanceof AnonymousAuthenticationToken
                || user.getAuthorities().stream()
                        .anyMatch(a -> EscalatedAuthorization.API_TOKEN_AUTHORITY.equals(a.getAuthority()))) {
            chain.doFilter(request, response);
            return;
        }
        Matcher download = DOWNLOAD.matcher(path(request));
        if (download.matches() && withoutTwoFactor(request, download.group(1), user)) {
            chain.doFilter(request, response);
            return;
        }
        if (twoFactor.confirmedFor(user.getName())) {
            if (TwoFactorSession.passed(request, user.getName())) {
                chain.doFilter(request, response);
                return;
            }
            deny(request, response, CHALLENGE, "Two-factor authentication is required.");
            return;
        }
        String path = path(request);
        boolean enrolment = path.equals(ENROLMENT) || path.startsWith(ENROLMENT + "/");
        if (!enrolment && twoFactor.required()) {
            deny(request, response, ENROLMENT, "Set up two-factor authentication to continue.");
            return;
        }
        chain.doFilter(request, response);
    }

    /** Whether the user downloads as a customer. Nobody does while there is nothing to ask. */
    private boolean withoutTwoFactor(HttpServletRequest request, String id, Authentication user) {
        WebApplicationContext application = authorization == null ? MatchedRoute.application(request) : null;
        EscalatedAuthorization roles = application == null ? authorization
                : application.getBeanProvider(EscalatedAuthorization.class).getIfAvailable();
        AttachmentAccess access = application == null ? attachments
                : application.getBeanProvider(AttachmentAccess.class).getIfAvailable();
        return roles != null && access != null && (!roles.isAgent(user) || requested(access, id, user));
    }

    /** Reads the ID as Spring MVC does for the controller; what it cannot read is nobody's own. */
    private static boolean requested(AttachmentAccess attachments, String id, Authentication user) {
        try {
            return attachments.requestedBy(NumberUtils.parseNumber(id, Long.class), user);
        } catch (IllegalArgumentException notAnId) {
            return false;
        }
    }

    private static boolean isPluginEndpoint(String path) {
        return path.equals(PLUGIN_ENDPOINTS) || path.startsWith(PLUGIN_ENDPOINTS + "/");
    }

    private String path(HttpServletRequest request) {
        return RoutePermissions.normalize(routes.of(request));
    }

    private void deny(HttpServletRequest request, HttpServletResponse response, String location, String message)
            throws IOException {
        String accept = request.getHeader("Accept");
        boolean json = isPluginEndpoint(path(request)) || (request.getHeader("X-Inertia") == null && accept != null
                && accept.toLowerCase(Locale.ROOT).contains("application/json"));
        if (json) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"message\":\"" + message + "\",\"two_factor_required\":true}");
            return;
        }
        boolean get = "GET".equalsIgnoreCase(request.getMethod());
        if (get) {
            String query = request.getQueryString();
            // An embedded admin page is remembered at the URL the browser asked for.
            Object embedded = request.getAttribute(EscalatedEmbed.ORIGINAL_URI_ATTRIBUTE);
            String uri = embedded instanceof String original ? original : request.getRequestURI();
            TwoFactorSession.rememberIntended(request, uri + (query == null || query.isEmpty() ? "" : "?" + query));
        }
        response.setStatus(get ? HttpServletResponse.SC_FOUND : HttpServletResponse.SC_SEE_OTHER);
        response.setHeader("Location", request.getContextPath() + location);
    }
}
