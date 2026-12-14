package dev.escalated.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/** Validate the raw callback before any login redirect. */
final class ExtensionConsent {
    private static final Pattern CALLBACK = Pattern.compile("https://[a-p]{32}\\.chromiumapp\\.org/");
    private ExtensionConsent() {}

    static boolean allow(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Content-Security-Policy", "frame-ancestors 'none'");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        if ("GET".equals(request.getMethod())) {
            String[] values = request.getParameterValues("redirect_uri");
            if (values == null || values.length != 1 || !CALLBACK.matcher(values[0]).matches()) {
                response.setStatus(400);
                response.setContentType("text/plain");
                response.getWriter().write("Invalid extension callback.");
                return false;
            }
            var auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
                String path = request.getRequestURI();
                if (request.getQueryString() != null) {
                    path += "?" + request.getQueryString();
                }
                response.sendRedirect(request.getContextPath() + "/login?return_to="
                        + URLEncoder.encode(path, StandardCharsets.UTF_8));
                return false;
            }
        }
        return true;
    }
}
