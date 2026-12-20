package dev.escalated;

import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.CannedResponse;
import dev.escalated.models.Department;
import dev.escalated.models.TicketPriority;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.CannedResponseRepository;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.services.ApiTokenService;
import dev.escalated.services.ExtensionService;
import dev.escalated.services.MacroService;
import dev.escalated.services.TicketService;
import hostapp.HostApplication;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(classes = {HostApplication.class, StaffContractTest.Session.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
            "server.address=127.0.0.1", "escalated.ui.enabled=true", "escalated.mcp.enabled=true",
            "spring.mail.host=localhost", "escalated.ui.scripts[0]=/build/app.js"
        })
@ActiveProfiles("test")
class StaffContractTest {
    private static final String SESSION = UUID.randomUUID().toString();
    private static final String INBOUND = UUID.randomUUID().toString();
    private static final String ADMIN = "admin@example.test";
    private static final String CALLBACK = "https://" + "a".repeat(32) + ".chromiumapp.org/";
    private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";

    @DynamicPropertySource
    static void inbound(DynamicPropertyRegistry properties) {
        properties.add("escalated.email.inbound-secret", () -> INBOUND);
    }

    @TestConfiguration
    static class Session {
        @Bean
        FilterRegistrationBean<Filter> staffSession() {
            FilterRegistrationBean<Filter> bean = new FilterRegistrationBean<>();
            bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
            bean.setFilter((request, response, chain) -> {
                var http = (HttpServletRequest) request;
                var cookies = http.getCookies();
                if (cookies != null && Arrays.stream(cookies).anyMatch(cookie ->
                        "staff_test".equals(cookie.getName()) && SESSION.equals(cookie.getValue()))) {
                    var context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(ADMIN, null, List.of()));
                    http.getSession().setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
                }
                chain.doFilter(request, response);
            });
            return bean;
        }
    }

    @LocalServerPort private int port;
    @Autowired private AgentProfileRepository agents;
    @Autowired private DepartmentRepository departments;
    @Autowired private CannedResponseRepository canned;
    @Autowired private MacroService macros;
    @Autowired private ApiTokenService tokens;
    @Autowired private ExtensionService extensions;
    @Autowired private TicketService tickets;

    private AgentProfile staff(String email, boolean admin) {
        AgentProfile profile = new AgentProfile();
        profile.setEmail(email);
        profile.setName(admin ? "Admin" : "Agent");
        profile.setAgent(true);
        profile.setAdmin(admin);
        return agents.save(profile);
    }

    private String token(AgentProfile owner, String kind) {
        return (String) tokens.createToken("Contract", owner.getId(),
                owner.isAdmin() ? "[\"admin\",\"agent\"]" : "[\"agent\"]", null, kind).get("plainTextToken");
    }

    @Test
    void sharedContracts() throws Exception {
        var agent = staff("agent@example.test", false);
        var admin = staff(ADMIN, true);
        var department = new Department();
        department.setName("Support");
        department = departments.save(department);
        var response = new CannedResponse();
        response.setTitle("Greeting");
        response.setContent("Hello!");
        canned.save(response);
        macros.create("Raise priority", "Escalate", "[{\"type\":\"set_priority\",\"value\":\"high\"}]", true, agent.getId());
        for (int i = 1; i <= 4; i++) {
            var ticket = tickets.create("Parcel " + i, "Where is my parcel?", "Pat",
                    "guest@example.test", TicketPriority.MEDIUM, department.getId());
            if (i == 1) {
                tickets.assign(ticket.getId(), agent.getId(), agent.getEmail());
            }
        }
        var vars = Map.ofEntries(
                Map.entry("URL", "http://127.0.0.1:" + port + "/escalated/api/v1"),
                Map.entry("TOKEN", token(agent, null)),
                Map.entry("MAIL_TOKEN", token(agent, null)),
                Map.entry("ADMIN_TOKEN", token(admin, null)),
                Map.entry("REVOCABLE_TOKEN", token(agent, null)),
                Map.entry("MCP_TOKEN", token(agent, "mcp")),
                Map.entry("CONNECT_CODE", extensions.issue(agent, CALLBACK, CHALLENGE, "Contract")),
                Map.entry("CONNECT_CODE_2", extensions.issue(agent, CALLBACK, CHALLENGE, "Contract")),
                Map.entry("CONNECT_REDIRECT_URI", CALLBACK),
                Map.entry("CONNECT_VERIFIER", VERIFIER),
                Map.entry("FORBIDDEN_TRANSITION", "open:live"),
                Map.entry("WEB_PREFIX", "/escalated"),
                Map.entry("WEB_SESSION", "staff_test=" + SESSION),
                Map.entry("PAGES", new File("src/test/resources/escalated-pages.json").getAbsolutePath()),
                Map.entry("POSTMARK_TOKEN", INBOUND),
                Map.entry("POSTMARK_AUTH", "inbound-secret"),
                Map.entry("POSTMARK_PATH", "/escalated/webhook/email/inbound?adapter=postmark"));
        var failures = new ArrayList<String>();
        for (String suite : List.of("staff", "mail", "mcp", "ui")) {
            var builder = new ProcessBuilder("node", "node_modules/vitest/vitest.mjs", "run")
                    .directory(new File(System.getenv("ESCALATED_CONFORMANCE_DIR"))).redirectErrorStream(true);
            if (!"staff".equals(suite)) {
                builder.command().addAll(List.of("--config", "vitest." + suite + ".config.ts"));
            }
            vars.forEach((k, v) -> builder.environment().put("ESCALATED_CONFORMANCE_" + k, v));
            if ("mail".equals(suite)) {
                builder.environment().put("ESCALATED_CONFORMANCE_TOKEN", vars.get("MAIL_TOKEN"));
            }
            var process = builder.start();
            String report = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            for (var secret : vars.values()) {
                report = report.replace(secret, "***");
            }
            System.out.println(report);
            if (process.waitFor() != 0) {
                failures.add(suite);
            }
        }
        assertThat(failures).isEmpty();
    }
}
