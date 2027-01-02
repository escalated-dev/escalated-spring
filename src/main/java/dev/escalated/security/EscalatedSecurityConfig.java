package dev.escalated.security;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.ui.EscalatedEmbed;
import dev.escalated.services.TicketStatuses;
import dev.escalated.services.TwoFactorService;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

import dev.escalated.mcp.McpEndpointGuard;
import dev.escalated.mcp.McpSettings;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@Configuration
@EnableWebSecurity
public class EscalatedSecurityConfig {

    /** The mapping of the application's controllers, by its name in Spring MVC. */
    private static final String ROUTER = "requestMappingHandlerMapping";

    private final ApiTokenAuthenticationFilter apiTokenFilter;
    private final EscalatedAuthorization authorization;
    private final TicketVisibilityFilter ticketVisibilityFilter;
    private final EscalatedProperties properties;
    private final EnsureAccessFeaturesFilter accessFeaturesFilter;
    private final EnforceRoutePermissionsFilter routePermissionsFilter;
    private final RequireTwoFactorFilter twoFactorFilter;
    private final ObjectProvider<EscalatedEmbed> embed;
    private final CustomerRouteGuard customerGuard;

    /** The customer pages (CustomerUiController): the ticket list, the form and a ticket by reference. */
    private static final String[] CUSTOMER_PAGES = {
        "/escalated", "/escalated/", "/escalated/create",
        "/escalated/{ticket:[A-Za-z0-9]+-[0-9]+}", "/escalated/{ticket:[A-Za-z0-9]+-[0-9]+}/*",
    };

    public EscalatedSecurityConfig(
            ApiTokenAuthenticationFilter apiTokenFilter,
            EscalatedAuthorization authorization,
            TicketAccess ticketAccess,
            EscalatedProperties properties,
            AccessFeatures accessFeatures,
            AccessControl accessControl,
            ObjectProvider<TicketStatuses> ticketStatuses,
            TwoFactorService twoFactor,
            AttachmentAccess attachments,
            ObjectProvider<EscalatedEmbed> embed,
            ListableBeanFactory beans) {
        this.embed = embed;
        this.customerGuard = new CustomerRouteGuard(properties, authorization, beans);
        this.ticketVisibilityFilter = new TicketVisibilityFilter(ticketAccess);
        this.apiTokenFilter = apiTokenFilter;
        this.authorization = authorization;
        this.properties = properties;
        // Looked up when a request comes in: the controllers are not registered yet.
        MatchedRoute routes = new MatchedRoute(() -> beans.containsBean(ROUTER)
                ? beans.getBean(ROUTER, RequestMappingHandlerMapping.class) : null);
        this.accessFeaturesFilter = new EnsureAccessFeaturesFilter(accessFeatures, properties, routes);
        this.routePermissionsFilter = new EnforceRoutePermissionsFilter(accessControl, ticketStatuses, routes);
        this.twoFactorFilter = new RequireTwoFactorFilter(twoFactor, routes, authorization, attachments);
    }

    /**
     * The access-feature filters (ADR 2026-10-29-configurable-access-features): a switched-off
     * feature's routes answer 404 before any gate; after the gates, the two-factor challenge (admin
     * and agent pages and plugin endpoints), then, while roles and permissions is on, each staff route's permission.
     */
    private HttpSecurity access(HttpSecurity http) {
        return http.addFilterBefore(accessFeaturesFilter, AuthorizationFilter.class)
                .addFilterAfter(twoFactorFilter, AuthorizationFilter.class)
                .addFilterAfter(routePermissionsFilter, AuthorizationFilter.class);
    }

    /**
     * The admin pages' gate: Escalated's admin gate, except on an embedded admin request whose host
     * replaces it (ADR 2026-11-05-embeddable-admin, {@code escalated.ui.embed.replace-admin-gate}).
     * The host's own security chain and middleware have then already decided; a signed-in user is
     * still required, and two-factor and route permissions still apply.
     */
    private AuthorizationManager<RequestAuthorizationContext> adminPages() {
        AuthorizationManager<RequestAuthorizationContext> admin = authorization.admin();
        return (authentication, context) -> {
            EscalatedEmbed embed = this.embed.getIfAvailable();
            if (embed != null && embed.replacesAdminGate() && EscalatedEmbed.isEmbedded(context.getRequest())) {
                Authentication user = authentication.get();
                return new AuthorizationDecision(user != null && user.isAuthenticated()
                        && !(user instanceof AnonymousAuthenticationToken));
            }
            return admin.authorize(authentication, context);
        };
    }

    /**
     * The {@code XSRF-TOKEN} cookie. While the admin is embedded in iframe mode (ADR
     * 2026-11-05-embeddable-admin) it goes out {@code SameSite=None; Secure}, so a frame on another
     * site still sends it back; otherwise exactly as before.
     */
    private CookieCsrfTokenRepository csrfCookies() {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieCustomizer(cookie -> {
            EscalatedEmbed current = embed.getIfAvailable();
            if (current != null && current.iframe()) {
                cookie.sameSite("None").secure(true);
            }
        });
        return repository;
    }

    /**
     * Keeps the token filter out of the servlet container's filter chain.
     *
     * <p>Boot registers every {@code Filter} bean on {@code /*} unless told
     * otherwise. This one belongs inside the API security chain below and
     * nowhere else; registered globally it ran on every request the host
     * served and answered the host's own {@code Bearer} routes with 401.
     */
    @Bean
    public FilterRegistrationBean<ApiTokenAuthenticationFilter> escalatedApiTokenFilterRegistration() {
        FilterRegistrationBean<ApiTokenAuthenticationFilter> registration = new FilterRegistrationBean<>(apiTokenFilter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<TicketVisibilityFilter> escalatedVisibilityFilterRegistration() {
        FilterRegistrationBean<TicketVisibilityFilter> registration =
                new FilterRegistrationBean<>(ticketVisibilityFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * Plugin webhooks (the plugin contract): open, because the plugin authenticates the sender, and
     * without CSRF or the API token filter, which would turn away a sender's own {@code Bearer}.
     */
    @Bean
    @Order(-1)
    public SecurityFilterChain escalatedPluginWebhookSecurityFilterChain(HttpSecurity http) throws Exception {
        http.securityMatcher("/escalated/webhooks/plugins/**")
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }

    /**
     * Plugin endpoints (the plugin contract).
     *
     * <p>They are called by plugin page scripts in the admin's browser, so they take the session as
     * well as an API token, behind the admin gate; the endpoint's capability is checked by
     * {@code PluginEndpointController}. In place of a CSRF token, a call that changes state must carry
     * {@code X-Requested-With} or {@code X-Inertia}, which another site cannot send without a CORS
     * preflight.
     */
    @Bean
    @Order(0)
    public SecurityFilterChain escalatedPluginEndpointSecurityFilterChain(HttpSecurity http) throws Exception {
        access(http).securityMatcher("/escalated/api/plugins/**")
                .csrf(csrf -> csrf.disable())
                .addFilterBefore(apiTokenFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.anyRequest().access(authorization.admin()));
        return http.build();
    }

    /**
     * The MCP endpoint (docs/mcp.md). Its own chain so that its guard runs first: 404 until an admin
     * turns MCP on, the Origin check, and a Bearer challenge on 401. Then the token, which must belong
     * to an agent, and the agent's ticket visibility for everything the tools read and write.
     */
    @Bean
    @Order(0)
    public SecurityFilterChain escalatedMcpSecurityFilterChain(HttpSecurity http, McpSettings mcpSettings)
            throws Exception {
        access(http).securityMatcher(McpSettings.PATH)
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterAfter(new McpEndpointGuard(mcpSettings),
                        org.springframework.security.web.context.SecurityContextHolderFilter.class)
                .addFilterBefore(apiTokenFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(ticketVisibilityFilter,
                        org.springframework.security.web.access.intercept.AuthorizationFilter.class)
                .exceptionHandling(exceptions -> exceptions.authenticationEntryPoint((request, response, failure) -> {
                    response.setStatus(jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType(org.springframework.http.MediaType.APPLICATION_JSON_VALUE);
                    response.getWriter().write("{\"message\":\"Unauthenticated.\"}");
                }))
                .authorizeHttpRequests(auth -> auth.anyRequest().access(authorization.agent()));
        return http.build();
    }

    @Bean
    @Order(1)
    public SecurityFilterChain escalatedApiSecurityFilterChain(HttpSecurity http) throws Exception {
        access(http).securityMatcher("/escalated/api/**")
                .exceptionHandling(errors -> errors.defaultAccessDeniedHandlerFor((request, response, error) -> {
                    response.setStatus(403);
                    response.setContentType("application/json");
                    response.getWriter().write("{\"message\":\"This action is unauthorized.\"}");
                }, request -> RoutePermissions.isStaffPath(MatchedRoute.decoded(request))
                        && MatchedRoute.decoded(request).startsWith("/escalated/api/v1/")))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(
                        session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(apiTokenFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(
                        ticketVisibilityFilter,
                        org.springframework.security.web.access.intercept.AuthorizationFilter.class)
                .authorizeHttpRequests(
                        auth -> {
                            auth.requestMatchers("/escalated/api/widget/**")
                                    .permitAll()
                                    .requestMatchers("/escalated/api/csat/**")
                                    .permitAll()
                                    .requestMatchers("/escalated/api/guest/**")
                                    .permitAll()
                                    // The JSON auth endpoints carry tokens the host issued
                                    // and check them through the host's
                                    // EscalatedApiAuthenticator, answering 401 themselves.
                                    .requestMatchers("/escalated/api/v1/auth/**", "/escalated/api/v1/meta")
                                    .permitAll()
                                    // Mobile guests hold a grant or an emailed code, never a principal.
                                    .requestMatchers("/escalated/api/v1/mobile/guest/**")
                                    .permitAll()
                                    // Being logged in is not being staff. The same two
                                    // gates as every other Escalated host: admin, and
                                    // agent-or-admin.
                                    .requestMatchers(org.springframework.http.HttpMethod.DELETE, "/escalated/api/v1/tickets/**")
                                    .access(authorization.admin())
                                    .requestMatchers("/escalated/api/v1/tickets/**", "/escalated/api/v1/agents",
                                            "/escalated/api/v1/departments", "/escalated/api/v1/macros",
                                            "/escalated/api/v1/canned-responses")
                                    .access(authorization.agent())
                                    .requestMatchers("/escalated/api/admin/**")
                                    .access(authorization.admin())
                                    .requestMatchers("/escalated/api/agent/**")
                                    .access(authorization.agent());
                            // escalated.routes.customer-middleware: the customer ticket API
                            // takes the host's extra guards (none by default).
                            if (customerGuard.configured()) {
                                auth.requestMatchers("/escalated/api/customer", "/escalated/api/customer/**")
                                        .access(customerGuard.manager());
                            }
                            auth.anyRequest().authenticated();
                        });
        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain escalatedWebSecurityFilterChain(HttpSecurity http) throws Exception {
        boolean ui = properties.getUi().isEnabled();
        access(http).securityMatcher("/escalated/**")
                .csrf(
                        csrf -> {
                            csrf.ignoringRequestMatchers(
                                    "/escalated/api/**",
                                    "/escalated/n/**",
                                    "/escalated/webhook/**",
                                    "/escalated/webhooks/newsletter/**",
                                    // The IdP's cross-site POST to the SAML ACS and the JWT hand-off
                                    // carry no CSRF token; each is checked by its own signature.
                                    "/escalated/sso/**");
                            if (ui) {
                                // Inertia's client (axios) echoes the XSRF-TOKEN cookie back as
                                // X-XSRF-TOKEN, unmasked, as on Laravel; the pages' fetch calls
                                // send the csrf-token meta tag as X-CSRF-TOKEN.
                                csrf.csrfTokenRepository(csrfCookies())
                                        .csrfTokenRequestHandler(new InertiaCsrfTokenRequestHandler());
                            }
                        })
                .addFilterBefore(
                        ticketVisibilityFilter,
                        org.springframework.security.web.access.intercept.AuthorizationFilter.class)
                .authorizeHttpRequests(
                        auth -> {
                            if (ui) {
                                // The pages behind escalated.ui.enabled: the same two gates as
                                // the admin and agent APIs.
                                // Every staff user's own two-factor enrolment and the challenge.
                                auth.requestMatchers("/escalated/admin/settings/two-factor",
                                                "/escalated/admin/settings/two-factor/**", "/escalated/two-factor/**")
                                        .access(authorization.agent())
                                        .requestMatchers("/escalated/admin", "/escalated/admin/**")
                                        .access(adminPages())
                                        // The guest pages: no sign-in, a verified email or a grant instead.
                                        .requestMatchers("/escalated/guest", "/escalated/guest/**")
                                        .permitAll()
                                        .requestMatchers("/escalated/agent", "/escalated/agent/**")
                                        .access(authorization.agent());
                                if (customerGuard.configured()) {
                                    // escalated.routes.customer-middleware: the customer pages.
                                    auth.requestMatchers(CUSTOMER_PAGES).access(customerGuard.manager());
                                }
                            }
                            if (customerGuard.configured()) {
                                // ... and the customer knowledge base, otherwise public below.
                                auth.requestMatchers("/escalated/kb", "/escalated/kb/**").access(customerGuard.manager());
                            }
                            // Single sign-on: guests sign in here (404 while ESCALATED_SSO is off).
                            auth.requestMatchers("/escalated/sso/**")
                                    .permitAll()
                                    .requestMatchers("/escalated/ws/**")
                                    .permitAll()
                                    .requestMatchers("/escalated/kb/**")
                                    .permitAll()
                                    .requestMatchers("/escalated/n/**")
                                    .permitAll()
                                    // Mail providers have no session and no CSRF token.
                                    // InboundEmailController authenticates them by the
                                    // shared-secret header, and refuses everything while
                                    // no secret is configured.
                                    .requestMatchers("/escalated/webhook/**")
                                    .permitAll()
                                    .requestMatchers("/escalated/webhooks/newsletter/**")
                                    .permitAll()
                                    .anyRequest()
                                    .authenticated();
                        });
        return http.build();
    }
}
