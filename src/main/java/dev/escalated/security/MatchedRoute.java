package dev.escalated.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.support.WebApplicationContextUtils;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/**
 * The route a request goes to, as the router sees it. The access filters run before the router, so
 * they ask it which controller route matches and compare that route, not the address as it was sent.
 *
 * <p>The result is written like the paths in {@link RoutePermissions}: the fixed parts as the
 * controller declares them, the variable parts decoded. A request that matches no controller (there
 * is none for its method, for example) is read by its decoded path, so it is still guarded when that
 * lies under a staff prefix.
 */
final class MatchedRoute {

    private static final String CACHE = MatchedRoute.class.getName() + ".ROUTE";

    /** The mapping of the application's controllers, by its name in Spring MVC. */
    static final String ROUTER = "requestMappingHandlerMapping";

    private final Function<HttpServletRequest, RequestMappingHandlerMapping> router;

    /** For a filter the host builds: takes the router from the application the request is for. */
    MatchedRoute() {
        this.router = request -> {
            WebApplicationContext application = application(request);
            return application != null && application.containsBean(ROUTER)
                    ? application.getBean(ROUTER, RequestMappingHandlerMapping.class) : null;
        };
    }

    /** @param router the application's controller mapping, or null while there is none */
    MatchedRoute(Supplier<RequestMappingHandlerMapping> router) {
        this.router = request -> router.get();
    }

    /** The application the request is for, or null outside one. */
    static WebApplicationContext application(HttpServletRequest request) {
        return WebApplicationContextUtils.getWebApplicationContext(request.getServletContext());
    }

    private record Found(String method, String uri, String route) {
    }

    /** The matched route's path, without the context path. */
    String of(HttpServletRequest request) {
        if (request.getAttribute(CACHE) instanceof Found found && found.uri().equals(request.getRequestURI())
                && found.method().equals(request.getMethod())) {
            return found.route();
        }
        String route = find(request);
        request.setAttribute(CACHE, new Found(request.getMethod(), request.getRequestURI(), route));
        return route;
    }

    private String find(HttpServletRequest request) {
        List<String> segments = segments(request);
        RequestMappingHandlerMapping mapping = router.apply(request);
        if (mapping == null) {
            return join(segments);
        }
        Probe probe = new Probe(request);
        try {
            ServletRequestPathUtils.parseAndCache(probe);
            mapping.getHandler(probe);
        } catch (Exception unmatched) {
            // No controller takes this method or content type; the router answers the error.
            return join(segments);
        }
        Object pattern = probe.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern == null ? join(segments) : join(declared(pattern.toString(), segments));
    }

    /** The request's path, decoded as the router decodes it. */
    static String decoded(HttpServletRequest request) {
        return join(segments(request));
    }

    private static List<String> segments(HttpServletRequest request) {
        RequestPath path = ServletRequestPathUtils.parse(request);
        List<String> segments = new ArrayList<>();
        for (PathContainer.Element element : path.pathWithinApplication().elements()) {
            if (element instanceof PathContainer.PathSegment segment) {
                // A slash inside a segment does not separate segments.
                segments.add(segment.valueToMatch().replace("/", "%2F"));
            }
        }
        return segments;
    }

    /** {@code segments} with the fixed segments of {@code pattern} in place of the sent ones. */
    private static List<String> declared(String pattern, List<String> segments) {
        List<String> route = new ArrayList<>(segments);
        int position = 0;
        for (PathContainer.Element element : PathContainer.parsePath(pattern).elements()) {
            if (!(element instanceof PathContainer.PathSegment segment)) {
                continue;
            }
            String part = segment.value();
            if (part.startsWith("**") || part.startsWith("{*") || position >= route.size()) {
                break;
            }
            if (part.chars().noneMatch(c -> c == '{' || c == '}' || c == '*' || c == '?')) {
                route.set(position, part);
            }
            position++;
        }
        return route;
    }

    private static String join(List<String> segments) {
        return "/" + String.join("/", segments);
    }

    /** Lets the router look at the request without leaving its findings on it. */
    private static final class Probe extends HttpServletRequestWrapper {

        private final Map<String, Object> own = new HashMap<>();

        Probe(HttpServletRequest request) {
            super(request);
        }

        @Override
        public Object getAttribute(String name) {
            return own.containsKey(name) ? own.get(name) : super.getAttribute(name);
        }

        @Override
        public void setAttribute(String name, Object value) {
            own.put(name, value);
        }

        @Override
        public void removeAttribute(String name) {
            own.put(name, null);
        }
    }
}
