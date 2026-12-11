package dev.escalated.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The MCP endpoint's own checks, before the token: 404 until an admin turns MCP on, and 403 for a
 * browser {@code Origin} that is neither this server nor in {@code escalated.mcp.allowed-origins}
 * (the transport's DNS rebinding defence; desktop and command-line clients send no Origin). A 401
 * carries {@code WWW-Authenticate: Bearer realm="escalated"}.
 */
public class McpEndpointGuard extends OncePerRequestFilter {

    static final String CHALLENGE = "Bearer realm=\"escalated\"";

    private final McpSettings settings;

    public McpEndpointGuard(McpSettings settings) {
        this.settings = settings;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!settings.enabled()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"message\":\"Not Found\"}");
            return;
        }
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && !originAllowed(origin, request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"message\":\"This origin may not use the MCP endpoint.\"}");
            return;
        }
        chain.doFilter(request, new ChallengingResponse(response));
    }

    boolean originAllowed(String origin, HttpServletRequest request) {
        String given = origin.trim().toLowerCase(Locale.ROOT);
        while (given.endsWith("/")) {
            given = given.substring(0, given.length() - 1);
        }
        List<String> allowed = new ArrayList<>();
        allowed.add(requestOrigin(request));
        allowed.addAll(settings.config().getAllowedOrigins());
        for (String candidate : allowed) {
            String normalised = normalise(candidate);
            if (normalised != null && normalised.equals(given)) {
                return true;
            }
        }
        return false;
    }

    private static String requestOrigin(HttpServletRequest request) {
        String scheme = request.getScheme();
        int port = request.getServerPort();
        boolean standard = port < 0 || ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        return scheme + "://" + request.getServerName() + (standard ? "" : ":" + port);
    }

    /** scheme://host[:port] in lower case, or null for anything that is not an absolute URL. */
    static String normalise(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(candidate.trim());
            if (uri.getScheme() == null || uri.getHost() == null) {
                return null;
            }
            return (uri.getScheme() + "://" + uri.getHost() + (uri.getPort() >= 0 ? ":" + uri.getPort() : ""))
                    .toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** Adds the Bearer challenge to any 401, however it is answered. */
    private static final class ChallengingResponse extends HttpServletResponseWrapper {

        ChallengingResponse(HttpServletResponse response) {
            super(response);
        }

        private void challenge(int status) {
            if (status == SC_UNAUTHORIZED && !containsHeader(HttpHeaders.WWW_AUTHENTICATE)) {
                setHeader(HttpHeaders.WWW_AUTHENTICATE, CHALLENGE);
            }
        }

        @Override
        public void setStatus(int status) {
            challenge(status);
            super.setStatus(status);
        }

        @Override
        public void sendError(int status) throws IOException {
            challenge(status);
            super.sendError(status);
        }

        @Override
        public void sendError(int status, String message) throws IOException {
            challenge(status);
            super.sendError(status, message);
        }
    }
}
