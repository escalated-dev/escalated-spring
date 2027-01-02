package dev.escalated.security;

import static dev.escalated.security.AccessTestSupport.staff;
import static dev.escalated.security.AccessTestSupport.xsrf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.AgentProfile;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.services.SettingsService;
import dev.escalated.services.TicketStatuses;
import dev.escalated.services.TwoFactorService;
import hostapp.HostApplication;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletContext;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.firewall.HttpFirewall;
import org.springframework.security.web.firewall.StrictHttpFirewall;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/**
 * Every staff route is guarded for whatever address the router matches to it: by the sign-in rules,
 * two-factor, the permission map and the feature switches. Each test asks whether a controller was
 * reached, through the real security chains and router.
 */
@SpringBootTest(classes = HostApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {"spring.mail.host=localhost", "escalated.ui.enabled=true"})
class StaffRouteGuardTest {

    private static final List<String> VERBS = List.of("GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE");

    /** Routes that are not for staff. Anything else Escalated registers has to be guarded. */
    private static final List<String> OPEN = List.of(
            "/escalated/api/widget", "/escalated/api/csat", "/escalated/api/guest", "/escalated/api/customer",
            "/escalated/api/v1/auth", "/escalated/api/v1/meta", "/escalated/api/v1/mobile/guest",
            "/escalated/guest", "/escalated/kb", "/escalated/n", "/escalated/sso", "/escalated/webhook",
            "/escalated/webhooks",
            // For customers and staff alike; AttachmentAccess decides by the ticket.
            "/escalated/attachments", "/escalated/api/attachments");

    /** The customer's own pages. */
    private static final List<String> CUSTOMER = List.of("/escalated", "/escalated/", "/escalated/create");

    @Autowired private MockMvc mvc;
    @Autowired private ApplicationContext context;
    @Autowired private AgentProfileRepository agents;
    @Autowired private SettingsService settings;
    @Autowired private WebApplicationContext web;
    @Autowired private AccessFeatures accessFeatures;
    @Autowired private AccessControl accessControl;
    @Autowired private ObjectProvider<TicketStatuses> ticketStatuses;
    @Autowired private TwoFactorService twoFactorService;
    @Autowired private EscalatedProperties properties;
    @Autowired private RequestMappingHandlerMapping requestMappingHandlerMapping;

    @BeforeEach
    @AfterEach
    void reset() {
        properties.getAccess().setRolesPermissions(null);
        properties.getAccess().setTwoFactor(null);
        properties.getAccess().setSso(null);
        settings.set("two_factor_required", "0", "general");
    }

    private void requireTwoFactor() {
        properties.getAccess().setTwoFactor(true);
        properties.getTwoFactor().setEncryptionKey("test-two-factor-key");
        settings.set("two_factor_required", "1", "general");
    }

    @Test
    void signInRulesCoverEverySpellingOfAStaffRoute() throws Exception {
        assertGuarded("customer@example.com", List.of("/escalated/admin/tickets", "/escalated/agent/tickets",
                "/escalated/admin/settings/two-factor", "/escalated/api/admin/tickets",
                "/escalated/api/agent/tickets", "/escalated/api/v1/tickets", "/escalated/api/plugins/demo/run"));
        assertGuarded(staff(agents, "agent", false, null).getEmail(),
                List.of("/escalated/admin/tickets", "/escalated/api/admin/tickets"));
    }

    @Test
    void permissionsCoverEverySpellingOfAStaffRoute() throws Exception {
        properties.getAccess().setRolesPermissions(true);
        assertGuarded(staff(agents, "admin", true, null).getEmail(), List.of("/escalated/admin/tickets",
                "/escalated/agent/tickets", "/escalated/api/admin/tickets", "/escalated/api/agent/tickets",
                "/escalated/api/v1/tickets"));
    }

    @Test
    void twoFactorCoversEverySpellingOfAStaffRoute() throws Exception {
        requireTwoFactor();
        assertGuarded(staff(agents, "admin", true, null).getEmail(), List.of("/escalated/admin/tickets",
                "/escalated/agent/tickets", "/escalated/api/plugins/demo/run", "/escalated/attachments/1/download",
                "/escalated/attachments/0x1/download"));
    }

    @Test
    void featureSwitchesCoverEverySpellingOfTheirRoutes() throws Exception {
        assertGuarded(staff(agents, "admin", true, null).getEmail(), List.of("/escalated/admin/roles",
                "/escalated/api/admin/roles", "/escalated/admin/settings/two-factor",
                "/escalated/two-factor/challenge", "/escalated/admin/settings/sso"));
    }

    /** Goes through the whole route table, so a new staff route cannot be left out. */
    @Test
    void everyRegisteredStaffEndpointIsGuarded() throws Exception {
        List<Endpoint> staff = endpoints();
        assertThat(staff).hasSizeGreaterThan(200);
        List<String> open = new ArrayList<>();
        String admin = staff(agents, "admin", true, null).getEmail();

        reached(open, "sign-in", "customer@example.com", staff, endpoint -> true);
        properties.getAccess().setRolesPermissions(true);
        reached(open, "permissions", admin, staff, endpoint -> {
            List<String> slugs = RoutePermissions.mapped(endpoint.verb(), endpoint.path());
            return slugs == null || !slugs.isEmpty();
        });
        properties.getAccess().setRolesPermissions(null);
        requireTwoFactor();
        reached(open, "two-factor", admin, staff, endpoint -> !endpoint.path().startsWith("/escalated/two-factor/")
                && !endpoint.path().startsWith("/escalated/admin/settings/two-factor")
                && (!endpoint.path().startsWith("/escalated/api/")
                        || endpoint.path().startsWith("/escalated/api/plugins/")));
        assertThat(open).as("staff endpoints reached").isEmpty();
    }

    /** As a host builds them for a security chain of its own, in the application and without a router. */
    @Test
    void filtersBuiltByTheHostGuardTheSameAddresses() throws Exception {
        List<String> open = new ArrayList<>();
        String admin = staff(agents, "admin", true, null).getEmail();
        for (ServletContext application : List.of(web.getServletContext(), new MockServletContext())) {
            Filter features = new EnsureAccessFeaturesFilter(accessFeatures);
            for (String path : List.of("/escalated/admin/roles", "/escalated/two-factor/challenge")) {
                passed(open, features, application, admin, path);
            }
            properties.getAccess().setRolesPermissions(true);
            Filter permissions = new EnforceRoutePermissionsFilter(accessControl, ticketStatuses);
            for (String path : List.of("/escalated/admin/tickets", "/escalated/agent/tickets",
                    "/escalated/api/v1/tickets", "/escalated/admin/not-in-the-map")) {
                passed(open, permissions, application, admin, path);
            }
            properties.getAccess().setRolesPermissions(null);
            requireTwoFactor();
            Filter twoFactor = new RequireTwoFactorFilter(twoFactorService);
            for (String path : List.of("/escalated/admin/tickets", "/escalated/agent/tickets",
                    "/escalated/api/plugins/demo/run", "/escalated/attachments/1/download")) {
                passed(open, twoFactor, application, admin, path);
            }
            reset();
        }
        assertThat(open).as("addresses a filter let through").isEmpty();

        requireTwoFactor();
        Filter twoFactor = new RequireTwoFactorFilter(twoFactorService);
        passed(open, twoFactor, web.getServletContext(), "customer@example.com", "/escalated/attachments/1/download");
        assertThat(open).as("a customer's download").isNotEmpty();
    }

    private void passed(List<String> open, Filter filter, ServletContext application, String who, String path)
            throws Exception {
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated(who, null, List.of()));
            for (String address : List.of(path, encoded(path, 1), encoded(path, 2), path + "/", "/" + path)) {
                MockHttpServletRequest request = new MockHttpServletRequest(application, "GET", address);
                MockFilterChain chain = new MockFilterChain();
                filter.doFilter(request, new MockHttpServletResponse(), chain);
                if (chain.getRequest() != null) {
                    open.add(filter.getClass().getSimpleName() + ": " + address);
                }
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private record Endpoint(String verb, String path) {
    }

    private List<Endpoint> endpoints() throws Exception {
        List<Endpoint> found = new ArrayList<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> mapping
                : requestMappingHandlerMapping.getHandlerMethods().entrySet()) {
            if (!mapping.getValue().getBeanType().getName().startsWith("dev.escalated.")) {
                continue;
            }
            List<String> verbs = new ArrayList<>();
            mapping.getKey().getMethodsCondition().getMethods().forEach(method -> verbs.add(method.name()));
            for (String pattern : mapping.getKey().getPatternValues()) {
                if (CUSTOMER.contains(pattern) || pattern.startsWith("/escalated/{")
                        || OPEN.stream().anyMatch(open -> pattern.equals(open) || pattern.startsWith(open + "/"))) {
                    continue;
                }
                String path = RolesPermissionsEnforcementTest.concrete(pattern);
                for (String verb : verbs.isEmpty() ? List.of("GET", "POST", "PUT", "PATCH", "DELETE") : verbs) {
                    assertThat(routed(verb, path)).as("%s %s is an address of %s", verb, path, pattern).isTrue();
                    found.add(new Endpoint(verb, path));
                }
            }
        }
        return found;
    }

    private boolean routed(String verb, String path) throws Exception {
        MockHttpServletRequest probe = new MockHttpServletRequest(verb, path);
        probe.setContentType("application/json");
        ServletRequestPathUtils.parseAndCache(probe);
        HandlerExecutionChain chain = requestMappingHandlerMapping.getHandler(probe);
        return chain != null && chain.getHandler() instanceof HandlerMethod;
    }

    private void reached(List<String> open, String guard, String who, List<Endpoint> endpoints,
                         Predicate<Endpoint> covered) throws Exception {
        for (Endpoint endpoint : endpoints) {
            if (!covered.test(endpoint)) {
                continue;
            }
            for (String address : List.of(endpoint.path(), encoded(endpoint.path(), 1))) {
                if (reaches(endpoint.verb(), address, who)) {
                    open.add(guard + ": " + endpoint.verb() + " " + address);
                }
            }
        }
    }

    private void assertGuarded(String who, List<String> paths) throws Exception {
        List<String> open = new ArrayList<>();
        FilterChainProxy proxy = proxy();
        HttpFirewall installed = (HttpFirewall) ReflectionTestUtils.getField(proxy, "firewall");
        try {
            // As installed, then with the most a host may allow in its own firewall bean.
            for (HttpFirewall firewall : List.of(installed, permissive())) {
                proxy.setFirewall(firewall);
                for (String path : paths) {
                    for (String address : spellings(path)) {
                        for (String verb : VERBS) {
                            if (reaches(verb, address, who)) {
                                open.add(verb + " " + address);
                            }
                        }
                    }
                }
            }
        } finally {
            proxy.setFirewall(installed);
        }
        assertThat(open).as("addresses that reached a controller").isEmpty();
    }

    private boolean reaches(String verb, String address, String who) throws Exception {
        MockHttpServletRequestBuilder call = request(HttpMethod.valueOf(verb), URI.create(address))
                .with(user(who)).with(xsrf()).header("X-Requested-With", "XMLHttpRequest")
                .contentType("application/json").content("{}");
        MvcResult result;
        try {
            result = mvc.perform(call).andReturn();
        } catch (Exception thrown) {
            return true;
        }
        return result.getHandler() instanceof HandlerMethod;
    }

    private FilterChainProxy proxy() {
        Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
        if (filter instanceof FilterChainProxy direct) {
            return direct;
        }
        return (FilterChainProxy) ReflectionTestUtils.getField(filter, "springSecurityFilterChain");
    }

    private static HttpFirewall permissive() {
        StrictHttpFirewall firewall = new StrictHttpFirewall();
        firewall.setAllowSemicolon(true);
        firewall.setAllowUrlEncodedSlash(true);
        firewall.setAllowUrlEncodedDoubleSlash(true);
        firewall.setAllowUrlEncodedPercent(true);
        firewall.setAllowUrlEncodedPeriod(true);
        firewall.setAllowBackSlash(true);
        return firewall;
    }

    private static List<String> spellings(String path) {
        int last = path.lastIndexOf('/');
        List<String> all = new ArrayList<>(List.of(path, path + "/", "/" + path,
                path.substring(0, last) + "/" + path.substring(last), path.substring(0, last) + "/." + path.substring(last),
                path.substring(0, last) + "/x/.." + path.substring(last), path.substring(0, last) + "%2F" + path.substring(last + 1),
                path.substring(0, last) + "/%2e" + path.substring(last), path + ";x=y", path.replace("/", ";x=y/").substring(4),
                path.substring(0, last).toUpperCase(java.util.Locale.ROOT) + path.substring(last),
                path.substring(0, last) + path.substring(last).toUpperCase(java.util.Locale.ROOT),
                path.replace("t", "%2574")));
        for (int segment = 0; segment < path.split("/").length - 1; segment++) {
            all.add(encoded(path, segment));
        }
        return all;
    }

    /** The path with the first letter of one segment percent-encoded. */
    private static String encoded(String path, int segment) {
        String[] parts = path.substring(1).split("/");
        int at = Math.min(segment, parts.length - 1);
        parts[at] = "%" + Integer.toHexString(parts[at].charAt(0)) + parts[at].substring(1);
        return "/" + String.join("/", parts);
    }
}
