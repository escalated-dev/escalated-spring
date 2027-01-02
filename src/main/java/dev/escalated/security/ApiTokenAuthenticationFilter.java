package dev.escalated.security;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.ApiToken;
import dev.escalated.services.ApiTokenService;
import dev.escalated.services.ratelimit.GuestRateLimitStore;
import dev.escalated.services.ratelimit.InMemoryGuestRateLimitStore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates Escalated API tokens on {@code /escalated/api/**}.
 *
 * <p>Runs only inside Escalated's API filter chain. It is a bean so that chain
 * can be given it, but its servlet registration is switched off in
 * {@link EscalatedSecurityConfig}: a filter bean Boot registers on its own runs
 * on every request, and would answer the host's own {@code Bearer} routes with
 * 401 because their tokens are not Escalated's.
 */
@Component
public class ApiTokenAuthenticationFilter extends OncePerRequestFilter {

    /**
     * The JSON auth endpoints receive tokens the <em>host</em> issued, and pass
     * them to the host's {@link EscalatedApiAuthenticator}. They are not
     * Escalated API tokens, so this filter leaves them alone.
     */
    static final String HOST_AUTH_PATH = "/escalated/api/v1/auth/";

    /** The request attribute holding the id of the token that signed the request in. */
    public static final String TOKEN_ID_ATTRIBUTE = ApiTokenAuthenticationFilter.class.getName() + ".TOKEN_ID";

    private final ApiTokenService apiTokenService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GuestRateLimitStore limits = new InMemoryGuestRateLimitStore();

    public ApiTokenAuthenticationFilter(ApiTokenService apiTokenService) {
        this.apiTokenService = apiTokenService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return path(request).startsWith(HOST_AUTH_PATH) || path(request).equals("/escalated/api/v1/meta");
    }

    private static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader("Authorization");

        if (authHeader != null && authHeader.startsWith("Bearer ")
                // A guest grant (widget and guest routes) is not an API token.
                && !authHeader.startsWith("Bearer " + dev.escalated.services.GuestAccessGrants.PREFIX)) {
            AgentProfile agent;
            String abilities = null;
            ApiToken apiToken = null;
            try {
                apiToken = apiTokenService.validateToken(authHeader.substring(7));
                agent = apiToken.getAgent();
                abilities = apiToken.getAbilities();
            } catch (RuntimeException ex) {
                agent = null;
            }

            if (agent == null || !agent.isActive()) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.getWriter().write("{\"error\": \"Invalid or expired token\"}");
                return;
            }

            UsernamePasswordAuthenticationToken auth = UsernamePasswordAuthenticationToken.authenticated(
                    agent.getEmail(),
                    null,
                    EscalatedAuthorization.authoritiesOf(agent, abilities));
            // A token made on the "Connect an AI assistant" page works only on the MCP endpoint
            // (docs/mcp.md), so pasting it into an assistant never opens the rest of the API.
            if (dev.escalated.mcp.McpSettings.TOKEN_KIND.equals(apiToken.getKind())
                    && !dev.escalated.mcp.McpSettings.PATH.equals(path(request))) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.getWriter().write("{\"message\": \"This token only works with the MCP endpoint.\"}");
                return;
            }

            String route = MatchedRoute.decoded(request);
            if (route.startsWith("/escalated/api/v1/") && RoutePermissions.isStaffPath(route)) {
                var hit = limits.increment("staff:" + apiToken.getId(), java.time.Duration.ofMinutes(1));
                response.setHeader("Cache-Control", "no-store");
                response.setHeader("X-RateLimit-Limit", "60");
                response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, 60 - hit.count())));
                if (hit.count() > 60) {
                    long retry = Math.max(1, (hit.resetsIn().toMillis() + 999) / 1000);
                    response.setStatus(429);
                    response.setHeader("Retry-After", String.valueOf(retry));
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.getWriter().write("{\"message\":\"Too many requests.\",\"retry_after\":" + retry + "}");
                    return;
                }
            }
            SecurityContextHolder.getContext().setAuthentication(auth);
            request.setAttribute(TOKEN_ID_ATTRIBUTE, apiToken.getId());
        }

        filterChain.doFilter(request, response);
    }
}
