package dev.escalated.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPatternParser;

/** The route as the router reads it, also with the matching a host has configured. */
class MatchedRouteTest {

    private final RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
    private final MatchedRoute routes = new MatchedRoute(() -> mapping);

    public void handle() {
    }

    @BeforeEach
    void register() throws Exception {
        PathPatternParser parser = new PathPatternParser();
        parser.setCaseSensitive(false);
        mapping.setPatternParser(parser);
        RequestMappingInfo.BuilderConfiguration options = new RequestMappingInfo.BuilderConfiguration();
        options.setPatternParser(parser);
        Method handle = MatchedRouteTest.class.getMethod("handle");
        mapping.registerMapping(RequestMappingInfo.paths("/escalated/admin/users/{id}/roles", "/escalated/admin/plugins/**")
                .options(options).build(), this, handle);
    }

    private static MockHttpServletRequest request(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setContextPath("/app");
        return request;
    }

    @Test
    void fixedPartsAreTheDeclaredOnesAndVariablePartsAreDecoded() {
        MockHttpServletRequest request = request("/app/escalated/Admin/USERS/%41b/roles");

        assertThat(routes.of(request)).isEqualTo("/escalated/admin/users/Ab/roles");
        assertThat(routes.of(request("/app/escalated/ADMIN/plugins/Demo/Page")))
                .isEqualTo("/escalated/admin/plugins/Demo/Page");
        assertThat(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)).isNull();
    }

    @Test
    void aRequestWithoutAControllerIsReadByItsDecodedPath() {
        assertThat(routes.of(request("/app/escalated/%61dmin/unknown"))).isEqualTo("/escalated/admin/unknown");
        assertThat(new MatchedRoute(() -> null).of(request("/app/escalated/%61gent"))).isEqualTo("/escalated/agent");
    }
}
