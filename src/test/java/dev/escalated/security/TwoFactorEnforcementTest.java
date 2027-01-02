package dev.escalated.security;

import static dev.escalated.security.AccessTestSupport.staff;
import static dev.escalated.security.AccessTestSupport.xsrf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.Attachment;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TwoFactor;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.AttachmentRepository;
import dev.escalated.repositories.TwoFactorRepository;
import dev.escalated.services.ApiTokenService;
import dev.escalated.services.SettingsService;
import dev.escalated.services.TicketService;
import dev.escalated.services.TwoFactorService;
import dev.escalated.services.ValidationFailedException;
import dev.escalated.services.ratelimit.GuestRateLimitStore;
import dev.escalated.services.ratelimit.InMemoryGuestRateLimitStore;
import dev.escalated.ui.EscalatedUiRenderer;
import dev.escalated.ui.Inertia;
import dev.escalated.ui.UiRoutes;
import dev.escalated.ui.controllers.TwoFactorUiController;
import hostapp.HostApplication;
import jakarta.servlet.ServletInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.event.InteractiveAuthenticationSuccessEvent;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Two-factor switched on (ADR 2026-10-29-configurable-access-features, port test checklist), through
 * the real security chains and router. The switch is read on every request, so it is turned on at
 * runtime, in the context the other UI tests share.
 */
@SpringBootTest(classes = HostApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "spring.mail.host=localhost",
    "escalated.ui.enabled=true",
    "escalated.ui.version=build-1",
    "escalated.ui.scripts[0]=/build/app.js",
})
class TwoFactorEnforcementTest {

    private static final Pattern SECRET = Pattern.compile("secret=([A-Z2-7]+)");

    @Autowired private MockMvc mvc;
    @Autowired private AgentProfileRepository agents;
    @Autowired private TwoFactorService twoFactor;
    @Autowired private TwoFactorRepository enrolments;
    @Autowired private SettingsService settings;
    @Autowired private ApiTokenService apiTokens;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private DataSource dataSource;
    @Autowired private TwoFactorUiController controller;
    @Autowired private EscalatedUiRenderer renderer;
    @Autowired private Inertia inertia;
    @Autowired private EscalatedAuthorization authorization;
    @Autowired private UiRoutes routes;
    @Autowired private TicketService tickets;
    @Autowired private AttachmentRepository attachments;
    @TempDir private Path files;

    @Autowired private dev.escalated.config.EscalatedProperties properties;

    /** Switched at runtime rather than by a property, so this shares the UI tests' cached context. */
    @org.junit.jupiter.api.BeforeEach
    void switchOn() {
        properties.getAccess().setTwoFactor(true);
        properties.getTwoFactor().setEncryptionKey("test-two-factor-key");
    }

    @AfterEach
    void switchOff() {
        settings.set("two_factor_required", "0", "general");
        properties.getAccess().setTwoFactor(null);
        properties.getTwoFactor().setEncryptionKey(null);
    }

    /** A confirmed enrolment for {@code who}; returns its base32 secret. */
    private String enrol(AgentProfile who) {
        TwoFactorService.Setup setup = twoFactor.setup(who);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(who.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isPresent();
        return secret.group(1);
    }

    /** A code for the next time step: still inside the window, and never used yet. */
    private String nextCode(String secret) {
        return twoFactor.codeAt(secret, Instant.now().plusSeconds(30));
    }

    /** Six digits that are no code of {@code secret} around now. */
    private String wrongCode(String secret) {
        List<String> valid = IntStream.rangeClosed(-2, 2)
                .mapToObj(step -> twoFactor.codeAt(secret, Instant.now().plusSeconds(30L * step))).toList();
        return Stream.of("111111", "222222", "333333", "444444", "555555", "666666")
                .filter(candidate -> !valid.contains(candidate)).findFirst().orElseThrow();
    }

    private ResultActions verify(MockHttpSession session, AgentProfile who, String json) throws Exception {
        return mvc.perform(post("/escalated/two-factor/challenge").session(session).with(user(who.getEmail()))
                .with(xsrf()).header("X-Inertia", "true")
                .header("Referer", "http://localhost/escalated/two-factor/challenge")
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions disable(MockHttpSession session, AgentProfile who, String json) throws Exception {
        return mvc.perform(post("/escalated/admin/settings/two-factor/disable").session(session)
                .with(user(who.getEmail())).with(xsrf()).header("X-Inertia", "true")
                .header("Referer", "http://localhost/escalated/admin/settings/two-factor")
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    /** A session that has passed the challenge, without using a code or an attempt. */
    private MockHttpSession passed(AgentProfile who) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        request.setSession(session);
        TwoFactorSession.markPassed(request, who.getEmail());
        return session;
    }

    /** A confirmed enrolment for {@code who}; returns one of its recovery codes. */
    private String enrolWithRecoveryCode(AgentProfile who) {
        TwoFactorService.Setup setup = twoFactor.setup(who);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(who.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isPresent();
        return setup.recoveryCodes().get(0);
    }

    private JsonNode page(MockHttpSession session, AgentProfile who, String path) throws Exception {
        String body = mvc.perform(get(path).session(session).with(user(who.getEmail())).header("X-Inertia", "true")
                        .header("X-Inertia-Version", "build-1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return AccessTestSupport.JSON.readTree(body);
    }

    @Test
    void anEnrolledUserIsSentToTheChallengeFromAdminAndAgentPages() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        AgentProfile admin = staff(agents, "admin", true, null);
        enrol(agent);
        enrol(admin);
        mvc.perform(get("/escalated/agent").session(new MockHttpSession()).with(user(agent.getEmail())))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/escalated/two-factor/challenge"));
        mvc.perform(get("/escalated/admin/settings").session(new MockHttpSession()).with(user(admin.getEmail())))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/escalated/two-factor/challenge"));
        // A JSON client is told, not redirected.
        mvc.perform(get("/escalated/agent/tickets").with(user(agent.getEmail())).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.two_factor_required").value(true));

        JsonNode challenge = page(new MockHttpSession(), agent, "/escalated/two-factor/challenge");
        assertThat(challenge.get("component").asText()).isEqualTo("Escalated/Auth/TwoFactorChallenge");
        assertThat(challenge.get("props").get("action").asText())
                .isEqualTo("http://localhost/escalated/two-factor/challenge");
        assertThat(challenge.get("props").get("error").asText()).isEmpty();
    }

    @Test
    void staffDownloadAttachmentsOnlyAfterTheChallengeExceptOnTicketsTheyRequested() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        long others = attachment("customer@example.com", false);
        long own = attachment(agent.getEmail(), false);
        long note = attachment(agent.getEmail(), true);
        download(others, agent.getEmail(), new MockHttpSession()).andExpect(status().isOk());

        // Enrolled, but not past the challenge in this session.
        enrol(agent);
        for (long refused : new long[] {others, note, 987654321L}) {
            download(refused, agent.getEmail(), new MockHttpSession()).andExpect(status().isFound())
                    .andExpect(header().string("Location", "/escalated/two-factor/challenge"));
        }
        download(own, agent.getEmail(), new MockHttpSession()).andExpect(status().isOk());
        download(others, agent.getEmail(), passed(agent)).andExpect(status().isOk());
        download(note, agent.getEmail(), passed(agent)).andExpect(status().isOk());

        // Required, but not enrolled; customers are never asked.
        settings.set("two_factor_required", "1", "general");
        AgentProfile unenrolled = staff(agents, "agent", false, null);
        download(others, unenrolled.getEmail(), new MockHttpSession()).andExpect(status().isFound())
                .andExpect(header().string("Location", "/escalated/admin/settings/two-factor"));
        download(others, "customer@example.com", new MockHttpSession()).andExpect(status().isOk());
    }

    private ResultActions download(long id, String who, MockHttpSession session) throws Exception {
        return mvc.perform(get("/escalated/attachments/" + id + "/download").session(session).with(user(who)));
    }

    /** An attachment on a ticket of {@code requester}, or on an internal note of it. */
    private long attachment(String requester, boolean internal) throws Exception {
        Ticket ticket = tickets.create("Request", "body", "Requester", requester, TicketPriority.MEDIUM, null);
        Path file = Files.writeString(files.resolve(UUID.randomUUID() + ".txt"), "text");
        Attachment attachment = new Attachment();
        if (internal) {
            attachment.setReply(tickets.addReply(ticket.getId(), "Note", "Agent", "agent@example.com", "agent", true));
        } else {
            attachment.setTicket(ticket);
        }
        attachment.setFileName("file.txt");
        attachment.setFilePath(file.toString());
        attachment.setFileSize(4L);
        attachment.setMimeType("text/plain");
        return attachments.save(attachment).getId();
    }

    @Test
    void aValidCodeReturnsToTheIntendedPageAndWorksOnce() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        String secret = enrol(agent);
        MockHttpSession session = new MockHttpSession();
        mvc.perform(get("/escalated/agent/tickets").session(session).with(user(agent.getEmail())))
                .andExpect(status().isFound());

        // A wrong code is an error on `code`.
        verify(session, agent, "{\"code\":\"" + wrongCode(secret) + "\"}").andExpect(status().isSeeOther());
        assertThat(page(session, agent, "/escalated/two-factor/challenge").get("props").get("errors").get("code")
                .asText()).isEqualTo("That code is not valid.");

        String code = nextCode(secret);
        verify(session, agent, "{\"code\":\"" + code + "\"}")
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Location", "/escalated/agent/tickets"));
        mvc.perform(get("/escalated/agent/tickets").session(session).with(user(agent.getEmail())))
                .andExpect(status().isOk());

        // The same code (same time step) in another session is refused.
        MockHttpSession other = new MockHttpSession();
        verify(other, agent, "{\"code\":\"" + code + "\"}").andExpect(status().isSeeOther());
        mvc.perform(get("/escalated/agent").session(other).with(user(agent.getEmail())))
                .andExpect(status().isFound());
    }

    @Test
    void aRecoveryCodePassesOnce() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now()));
        String recovery = setup.recoveryCodes().get(0);

        MockHttpSession first = new MockHttpSession();
        verify(first, agent, "{\"recovery_code\":\"" + recovery + "\"}").andExpect(status().isSeeOther());
        mvc.perform(get("/escalated/agent").session(first).with(user(agent.getEmail()))).andExpect(status().isOk());

        MockHttpSession second = new MockHttpSession();
        verify(second, agent, "{\"recovery_code\":\"" + recovery + "\"}").andExpect(status().isSeeOther());
        assertThat(page(second, agent, "/escalated/two-factor/challenge").get("props").get("errors")
                .get("recovery_code").asText()).isEqualTo("That recovery code is not valid.");
        mvc.perform(get("/escalated/agent").session(second).with(user(agent.getEmail()))).andExpect(status().isFound());
    }

    @Test
    void aRecoveryCodeIsRefusedWhenTheEnrolmentReadHasChangedOrGone() {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        TwoFactor first = enrolments.findByAgentId(agent.getId()).orElseThrow();
        TwoFactor second = enrolments.findByAgentId(agent.getId()).orElseThrow();
        String before = second.getRecoveryCodes();

        assertThat(twoFactor.useRecoveryCode(first, recovery)).isTrue();
        assertThat(twoFactor.useRecoveryCode(second, recovery)).isFalse();
        assertThat(second.getRecoveryCodes()).isEqualTo(before);
        assertThat(enrolments.findByAgentId(agent.getId()).orElseThrow().getRecoveryCodes())
                .isNotEqualTo(before);

        AgentProfile other = staff(agents, "other", false, null);
        String unused = enrolWithRecoveryCode(other);
        TwoFactor read = enrolments.findByAgentId(other.getId()).orElseThrow();
        twoFactor.reset(other.getEmail());
        assertThat(twoFactor.useRecoveryCode(read, unused)).isFalse();
    }

    @Test
    void oneOfTwoSignInsAtTheSameMomentPassesWithARecoveryCode() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier start = new CyclicBarrier(2);
            Callable<Boolean> signIn = () -> {
                TwoFactor read = enrolments.findByAgentId(agent.getId()).orElseThrow();
                start.await(20, TimeUnit.SECONDS);
                return twoFactor.useRecoveryCode(read, recovery);
            };
            Future<Boolean> one = pool.submit(signIn);
            Future<Boolean> two = pool.submit(signIn);
            assertThat(List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            pool.shutdownNow();
        }
    }

    /** With one session per request, as Spring Boot's open-in-view keeps, an earlier copy is saved again. */
    @Test
    void aCodeAcceptedOnAnEarlierCopyDoesNotPutUsedRecoveryCodesBack() {
        AgentProfile agent = staff(agents, "agent", false, null);
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isPresent();
        String recovery = setup.recoveryCodes().get(0);

        TransactionTemplate requests = new TransactionTemplate(transactions);
        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        requests.executeWithoutResult(request -> {
            TwoFactor read = enrolments.findByAgentId(agent.getId()).orElseThrow();
            other.executeWithoutResult(signIn -> assertThat(twoFactor.useRecoveryCode(
                    enrolments.findByAgentId(agent.getId()).orElseThrow(), recovery)).isTrue());
            assertThat(twoFactor.verifyAndConsume(read, nextCode(secret.group(1)))).isTrue();
        });

        assertThat(twoFactor.useRecoveryCode(enrolments.findByAgentId(agent.getId()).orElseThrow(), recovery))
                .isFalse();
    }

    @Test
    void aSetupDoesNotReplaceAConfirmedEnrolment() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        String stored = enrolments.findByAgentId(agent.getId()).orElseThrow().getSecret();
        assertThatThrownBy(() -> twoFactor.setup(agent)).isInstanceOf(TwoFactorService.AlreadyEnabledException.class);

        MockHttpSession session = passed(agent);
        mvc.perform(post("/escalated/admin/settings/two-factor/setup").session(session).with(user(agent.getEmail()))
                .with(xsrf()).header("X-Inertia", "true")).andExpect(status().isSeeOther());
        assertThat(page(session, agent, "/escalated/admin/settings/two-factor").get("props").get("flash")
                .get("error").asText()).startsWith("Two-factor authentication is already enabled.");
        TwoFactor kept = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(kept.isConfirmed()).isTrue();
        assertThat(kept.getSecret()).isEqualTo(stored);
    }

    /** Starts {@code request} in the pool, and returns once {@code method} of the service has read the enrolment. */
    private <T> Future<T> startedAndRead(ExecutorService pool, String method, Callable<T> request) {
        return startedAndRead(pool, method, 1, request);
    }

    private <T> Future<T> startedAndRead(ExecutorService pool, String method, int reads, Callable<T> request) {
        CountDownLatch read = new CountDownLatch(reads);
        TwoFactorRepository signalling = (TwoFactorRepository) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {TwoFactorRepository.class}, (proxy, called, args) -> {
                    Object found;
                    try {
                        found = called.invoke(enrolments, args);
                    } catch (InvocationTargetException failed) {
                        throw failed.getCause();
                    }
                    String transaction = TransactionSynchronizationManager.getCurrentTransactionName();
                    if (called.getName().equals("findByAgentId") && transaction != null
                            && transaction.endsWith("TwoFactorService." + method)) {
                        read.countDown();
                    }
                    return found;
                });
        Object target = AopTestUtils.getTargetObject(twoFactor);
        ReflectionTestUtils.setField(target, "enrolments", signalling);
        try {
            Future<T> started = pool.submit(request);
            assertThat(read.await(30, TimeUnit.SECONDS)).isTrue();
            return started;
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        } finally {
            ReflectionTestUtils.setField(target, "enrolments", enrolments);
        }
    }

    @Test
    void aSetupWaitsForAConfirmationInProgress() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        Matcher secret = SECRET.matcher(twoFactor.setup(agent).qrUri());
        assertThat(secret.find()).isTrue();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> setup = new TransactionTemplate(transactions).execute(confirming -> {
                assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now())))
                        .isPresent();
                enrolments.flush();
                return startedAndRead(pool, "setup", () -> twoFactor.setup(agent));
            });
            assertThatThrownBy(() -> setup.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(TwoFactorService.AlreadyEnabledException.class);
        } finally {
            pool.shutdownNow();
        }
        assertThat(twoFactor.confirmedFor(agent.getId())).isPresent();
    }

    @Test
    void aCodeForAReplacedSetupDoesNotConfirmTheNewOne() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        Matcher secret = SECRET.matcher(twoFactor.setup(agent).qrUri());
        assertThat(secret.find()).isTrue();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Optional<List<String>>> confirmation = new TransactionTemplate(transactions).execute(replacing -> {
                twoFactor.setup(agent);
                enrolments.flush();
                return startedAndRead(pool, "confirm", () ->
                        twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now())));
            });
            assertThat(confirmation.get(30, TimeUnit.SECONDS)).isEmpty();
        } finally {
            pool.shutdownNow();
        }
        assertThat(twoFactor.confirmedFor(agent.getId())).isEmpty();
    }

    /** As with open-in-view: the request holds a copy read before another transaction changed the row. */
    private void afterReadingACopy(AgentProfile agent, Runnable otherRequest, Runnable rest) {
        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        new TransactionTemplate(transactions).executeWithoutResult(request -> {
            assertThat(enrolments.findByAgentId(agent.getId())).isPresent();
            other.executeWithoutResult(status -> otherRequest.run());
            rest.run();
        });
    }

    @Test
    void aCopyReadBeforeTheConfirmationDoesNotSkipTheCode() {
        AgentProfile agent = staff(agents, "agent", false, null);
        Matcher secret = SECRET.matcher(twoFactor.setup(agent).qrUri());
        assertThat(secret.find()).isTrue();
        assertThatThrownBy(() -> afterReadingACopy(agent,
                () -> twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now())),
                () -> twoFactor.disableOwn(agent.getId(), enrolment -> {
                    throw new IllegalStateException("needs a code");
                }))).hasMessage("needs a code");
        assertThat(twoFactor.confirmedFor(agent.getId())).isPresent();

        AgentProfile second = staff(agents, "second", false, null);
        Matcher other = SECRET.matcher(twoFactor.setup(second).qrUri());
        assertThat(other.find()).isTrue();
        assertThatThrownBy(() -> afterReadingACopy(second,
                () -> twoFactor.confirm(second.getId(), twoFactor.codeAt(other.group(1), Instant.now())),
                () -> twoFactor.setup(second))).isInstanceOf(TwoFactorService.AlreadyEnabledException.class);
        assertThat(twoFactor.confirmedFor(second.getId())).isPresent();
    }

    @Test
    void aCopyReadBeforeANewSetupDoesNotConfirmIt() {
        AgentProfile agent = staff(agents, "agent", false, null);
        Matcher secret = SECRET.matcher(twoFactor.setup(agent).qrUri());
        assertThat(secret.find()).isTrue();
        afterReadingACopy(agent, () -> twoFactor.setup(agent), () -> assertThat(
                twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isEmpty());
        assertThat(twoFactor.confirmedFor(agent.getId())).isEmpty();
    }

    @Test
    void anEnrolmentRemovedAfterItWasReadIsGone() {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        afterReadingACopy(agent, () -> twoFactor.reset(agent.getEmail()), () -> {
            twoFactor.disableOwn(agent.getId(), enrolment -> {
                throw new IllegalStateException("needs a code");
            });
            assertThat(twoFactor.confirm(agent.getId(), "123456")).isEmpty();
            twoFactor.setup(agent);
        });
        assertThat(enrolments.findByAgentId(agent.getId()).orElseThrow().isConfirmed()).isFalse();
    }

    /** On MySQL two transactions that both locked "no enrolment" could not both insert one. */
    @Test
    void twoAgentsCanStartTheirFirstSetupAtTheSameMoment() throws Exception {
        List<AgentProfile> staff = List.of(staff(agents, "one", false, null), staff(agents, "two", false, null));
        CyclicBarrier bothLooked = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<TwoFactorService.Setup>> setups = new ArrayList<>();
            for (AgentProfile agent : staff) {
                setups.add(pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                    twoFactor.disableOwn(agent.getId(), enrolment -> { });
                    try {
                        bothLooked.await(20, TimeUnit.SECONDS);
                    } catch (Exception interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                    return twoFactor.setup(agent);
                })));
            }
            for (Future<TwoFactorService.Setup> setup : setups) {
                assertThat(setup.get(30, TimeUnit.SECONDS).recoveryCodes()).hasSize(8);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** The first one may already be shown, so it is kept; with or without an older pending one. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSetupStoredMeanwhileIsKept(boolean older) throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        if (older) {
            twoFactor.setup(agent);
        }
        MockHttpSession session = new MockHttpSession();
        AtomicReference<TwoFactorService.Setup> first = new AtomicReference<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Callable<Integer> request = () -> mvc.perform(post("/escalated/admin/settings/two-factor/setup")
                .session(session).with(user(agent.getEmail())).with(xsrf()).header("X-Inertia", "true"))
                .andReturn().getResponse().getStatus();
        try {
            Future<Integer> second = new TransactionTemplate(transactions).execute(storing -> {
                first.set(twoFactor.setup(agent));
                enrolments.flush();
                return startedAndRead(pool, "setup", request);
            });
            assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(303);
        } finally {
            pool.shutdownNow();
        }
        JsonNode flash = page(session, agent, "/escalated/admin/settings/two-factor").get("props").get("flash");
        assertThat(flash.get("error").asText())
                .isEqualTo("Another two-factor setup was started at the same moment. Please try again.");
        assertThat(flash.hasNonNull("two_factor_setup")).isFalse();
        String kept = twoFactor.secretOf(enrolments.findByAgentId(agent.getId()).orElseThrow());
        assertThat(first.get().qrUri()).contains("secret=" + kept + "&");

        // One after the other, the newer one replaces it.
        assertThat(request.call()).isEqualTo(303);
        assertThat(page(session, agent, "/escalated/admin/settings/two-factor").get("props").get("flash")
                .get("two_factor_setup").get("recovery_codes").size()).isEqualTo(8);
        assertThat(twoFactor.secretOf(enrolments.findByAgentId(agent.getId()).orElseThrow())).isNotEqualTo(kept);
    }

    @Test
    void aFirstSetupThatLosesFailsAsAConcurrentOne() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> second = new TransactionTemplate(transactions).execute(storing -> {
                twoFactor.setup(agent);
                // It has looked twice and found nothing, so it inserts.
                return startedAndRead(pool, "setup", 2, () -> twoFactor.setup(agent));
            });
            assertThatThrownBy(() -> second.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ConcurrencyFailureException.class);
        } finally {
            pool.shutdownNow();
        }
        // Any other failure stays what it is.
        assertThatThrownBy(() -> twoFactor.setup(new AgentProfile()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aLockThatIsNotGrantedInTimeIsAConcurrencyFailure() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        TwoFactor enrolment = enrolments.findByAgentId(agent.getId()).orElseThrow();
        String database;
        try (Connection connection = dataSource.getConnection()) {
            database = connection.getMetaData().getDatabaseProductName();
        }
        // Set and put back on the connection of the waiting transaction.
        List<String> wait = switch (database) {
            case "PostgreSQL" -> List.of("SET LOCAL lock_timeout = '200ms'", "");
            case "MySQL" -> List.of("SET innodb_lock_wait_timeout = 1", "SET innodb_lock_wait_timeout = DEFAULT");
            default -> List.of("SET LOCK_TIMEOUT 200", "SET LOCK_TIMEOUT 2000");
        };
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        new TransactionTemplate(transactions).executeWithoutResult(holding -> {
            jdbc.queryForList("SELECT id FROM escalated_two_factors WHERE id = ? FOR UPDATE", enrolment.getId());
            for (Runnable change : List.<Runnable>of(
                    () -> twoFactor.setup(agent),
                    () -> twoFactor.confirm(agent.getId(), "123456"),
                    () -> twoFactor.useRecoveryCode(enrolment, recovery),
                    () -> twoFactor.disableOwn(agent.getId(), locked -> { }),
                    () -> twoFactor.reset(agent.getEmail()))) {
                assertThatThrownBy(() -> other.executeWithoutResult(waiting -> {
                    jdbc.execute(wait.get(0));
                    try {
                        change.run();
                    } finally {
                        if (!wait.get(1).isEmpty()) {
                            jdbc.execute(wait.get(1));
                        }
                    }
                })).isInstanceOf(ConcurrencyFailureException.class);
            }
        });
        assertThat(twoFactor.useRecoveryCode(enrolment, recovery)).isTrue();
    }

    @Test
    void whenTheEnrolmentCannotBeLockedTheUserIsAskedToTryAgain() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        AgentProfile pending = staff(agents, "pending", false, null);
        twoFactor.setup(pending);
        TwoFactorRepository busy = (TwoFactorRepository) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {TwoFactorRepository.class}, (proxy, called, args) -> {
                    if (called.getName().equals("lockById")) {
                        throw new CannotAcquireLockException("busy");
                    }
                    return called.invoke(enrolments, args);
                });
        String body = "{\"recovery_code\":\"" + recovery + "\"}";
        MockHttpSession challenged = new MockHttpSession();
        MockHttpSession disabling = passed(agent);
        MockHttpSession confirming = new MockHttpSession();
        Object target = AopTestUtils.getTargetObject(twoFactor);
        ReflectionTestUtils.setField(target, "enrolments", busy);
        try {
            verify(challenged, agent, body).andExpect(status().isSeeOther());
            disable(disabling, agent, body).andExpect(status().isSeeOther());
            for (String action : List.of("setup", "confirm")) {
                mvc.perform(post("/escalated/admin/settings/two-factor/" + action).session(confirming)
                        .with(user(pending.getEmail())).with(xsrf()).header("X-Inertia", "true")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"123456\"}"))
                        .andExpect(status().isSeeOther());
            }
        } finally {
            ReflectionTestUtils.setField(target, "enrolments", enrolments);
        }
        String again = "Please try again.";
        String settings = "/escalated/admin/settings/two-factor";
        assertThat(page(challenged, agent, "/escalated/two-factor/challenge").at("/props/errors/recovery_code")
                .asText()).endsWith(again);
        assertThat(page(disabling, agent, settings).at("/props/errors/recovery_code").asText()).endsWith(again);
        JsonNode props = page(confirming, pending, settings).get("props");
        assertThat(props.at("/errors/code").asText()).endsWith(again);
        assertThat(props.at("/flash/error").asText()).endsWith(again);
        assertThat(twoFactor.useRecoveryCode(enrolments.findByAgentId(agent.getId()).orElseThrow(), recovery))
                .isTrue();
    }

    /** One instance for two requests: the other one stores its result while this one is checking. */
    private TwoFactor changingMeanwhile(String before, TwoFactor stored) {
        TwoFactor shared = new TwoFactor() {
            private int reads;

            @Override
            public String getRecoveryCodes() {
                return reads++ < 2 ? before : stored.getRecoveryCodes();
            }
        };
        shared.setId(stored.getId());
        shared.setAgentId(stored.getAgentId());
        return shared;
    }

    @Test
    void aRecoveryCodeIsRefusedWhenTheSameInstanceChangesMeanwhile() {
        AgentProfile agent = staff(agents, "agent", false, null);
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isPresent();
        String recovery = setup.recoveryCodes().get(0);
        TwoFactor stored = enrolments.findByAgentId(agent.getId()).orElseThrow();
        String before = stored.getRecoveryCodes();
        assertThat(twoFactor.useRecoveryCode(stored, recovery)).isTrue();
        TwoFactor changed = enrolments.findByAgentId(agent.getId()).orElseThrow();

        assertThat(twoFactor.useRecoveryCode(changingMeanwhile(before, changed), recovery)).isFalse();
        // The same instance passes with a code that was not used.
        assertThat(twoFactor.useRecoveryCode(changingMeanwhile(before, changed), setup.recoveryCodes().get(1))).isTrue();
    }

    @Test
    void theAttemptLimitFollowsTheAgentNotTheNameSignedInWith() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        for (int i = 0; i < 3; i++) {
            disable(passed(agent), agent, "{\"code\":\"abcdef\"}").andExpect(status().isSeeOther());
        }
        agent.setEmail("renamed-" + agent.getEmail());
        AgentProfile renamed = agents.save(agent);
        for (int i = 0; i < 2; i++) {
            verify(new MockHttpSession(), renamed, "{\"code\":\"abcdef\"}").andExpect(status().isSeeOther());
        }
        verify(new MockHttpSession(), renamed, "{\"code\":\"abcdef\"}").andExpect(status().isTooManyRequests());
        disable(passed(renamed), renamed, "{\"code\":\"abcdef\"}").andExpect(status().isTooManyRequests());
    }

    @Test
    void anotherRecoveryCodeUsedAtTheSameMomentDoesNotGetAValidOneRefused() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isPresent();
        String one = setup.recoveryCodes().get(0);
        String two = setup.recoveryCodes().get(1);
        TwoFactor shared = enrolments.findByAgentId(agent.getId()).orElseThrow();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> waiting = new TransactionTemplate(transactions).execute(signingIn -> {
                assertThat(twoFactor.useRecoveryCode(shared, one)).isTrue();
                return List.of(
                        startedAndRead(pool, "useRecoveryCode", () -> twoFactor.useRecoveryCode(shared, two)),
                        startedAndRead(pool, "useRecoveryCode", () -> twoFactor.useRecoveryCode(shared, one)));
            });
            assertThat(waiting.get(0).get(30, TimeUnit.SECONDS)).isTrue();
            assertThat(waiting.get(1).get(30, TimeUnit.SECONDS)).isFalse();
        } finally {
            pool.shutdownNow();
        }
        TwoFactor now = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(twoFactor.useRecoveryCode(now, two)).isFalse();
        assertThat(twoFactor.useRecoveryCode(now, setup.recoveryCodes().get(2))).isTrue();
    }

    @Test
    void usingACodeUpdatesTheTimestamp() {
        AgentProfile agent = staff(agents, "agent", false, null);
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isPresent();

        TwoFactor read = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(twoFactor.useRecoveryCode(read, setup.recoveryCodes().get(0))).isTrue();
        TwoFactor recovered = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(recovered.getUpdatedAt()).isAfter(read.getUpdatedAt());

        assertThat(twoFactor.verifyAndConsume(recovered, nextCode(secret.group(1)))).isTrue();
        assertThat(enrolments.findByAgentId(agent.getId()).orElseThrow().getUpdatedAt())
                .isAfter(recovered.getUpdatedAt());
    }

    /** The signature hosts may already call. */
    @Test
    void aStepCanBeUsedOnceWithoutGivingATime() {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        TwoFactor before = enrolments.findByAgentId(agent.getId()).orElseThrow();
        Long next = before.getLastUsedStep() + 1;
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        assertThat(transaction.<Integer>execute(tx -> enrolments.consumeStep(before.getId(), next))).isEqualTo(1);
        assertThat(transaction.<Integer>execute(tx -> enrolments.consumeStep(before.getId(), next))).isZero();
        TwoFactor after = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(after.getLastUsedStep()).isEqualTo(next);
        assertThat(after.getUpdatedAt()).isAfter(before.getUpdatedAt());
    }

    @Test
    void savingAnInstanceReadBeforeDoesNotBringUsedCodesBack() {
        AgentProfile agent = staff(agents, "agent", false, null);
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isPresent();
        TwoFactor read = enrolments.findByAgentId(agent.getId()).orElseThrow();
        String next = nextCode(secret.group(1));
        assertThat(twoFactor.verifyAndConsume(read, next)).isTrue();
        assertThat(twoFactor.useRecoveryCode(read, setup.recoveryCodes().get(0))).isTrue();
        enrolments.save(read);

        TwoFactor stored = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(twoFactor.verifyAndConsume(stored, next)).isFalse();
        assertThat(twoFactor.useRecoveryCode(stored, setup.recoveryCodes().get(0))).isFalse();
        assertThat(twoFactor.useRecoveryCode(stored, setup.recoveryCodes().get(1))).isTrue();
    }

    @Test
    void savingAnInstanceReadBeforeDoesNotUndoANewSetupOrAConfirmation() {
        AgentProfile agent = staff(agents, "agent", false, null);
        twoFactor.setup(agent);
        TwoFactor replaced = enrolments.findByAgentId(agent.getId()).orElseThrow();
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        enrolments.save(replaced);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        TwoFactor pending = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(twoFactor.secretOf(pending)).isEqualTo(secret.group(1));

        assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now())))
                .contains(setup.recoveryCodes());
        enrolments.save(pending);
        assertThat(twoFactor.confirmedFor(agent.getId())).isPresent();

        // An earlier confirmation does not count for a pending one either.
        TwoFactor confirmed = enrolments.findByAgentId(agent.getId()).orElseThrow();
        new JdbcTemplate(dataSource).update(
                "UPDATE escalated_two_factors SET confirmed_at = NULL WHERE agent_id = ?", agent.getId());
        enrolments.save(confirmed);
        assertThat(twoFactor.confirmedFor(agent.getId())).isEmpty();
    }

    @Test
    void aNewSetupReplacesTheCodesAndTheLastStep() {
        AgentProfile agent = staff(agents, "agent", false, null);
        twoFactor.setup(agent);
        new JdbcTemplate(dataSource).update(
                "UPDATE escalated_two_factors SET last_used_step = 99999999999 WHERE agent_id = ?", agent.getId());
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now())))
                .contains(setup.recoveryCodes());
        TwoFactor stored = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(twoFactor.useRecoveryCode(stored, setup.recoveryCodes().get(0))).isTrue();
    }

    @Test
    void aSuspendedTransactionDoesNotBringUsedCodesBack() {
        AgentProfile agent = staff(agents, "agent", false, null);
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = SECRET.matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        assertThat(twoFactor.confirm(agent.getId(), twoFactor.codeAt(secret.group(1), Instant.now()))).isPresent();
        new JdbcTemplate(dataSource).update(
                "UPDATE escalated_two_factors SET last_used_step = NULL WHERE agent_id = ?", agent.getId());
        String now = twoFactor.codeAt(secret.group(1), Instant.now());
        String next = nextCode(secret.group(1));

        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        new TransactionTemplate(transactions).executeWithoutResult(suspended -> {
            TwoFactor held = enrolments.findByAgentId(agent.getId()).orElseThrow();
            other.executeWithoutResult(signIn -> {
                assertThat(twoFactor.useRecoveryCode(held, setup.recoveryCodes().get(0))).isTrue();
                assertThat(twoFactor.verifyAndConsume(held, now)).isTrue();
            });
            other.executeWithoutResult(signIn -> {
                TwoFactor read = enrolments.findByAgentId(agent.getId()).orElseThrow();
                assertThat(twoFactor.useRecoveryCode(read, setup.recoveryCodes().get(1))).isTrue();
                assertThat(twoFactor.verifyAndConsume(read, next)).isTrue();
            });
        });

        TwoFactor stored = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(twoFactor.useRecoveryCode(stored, setup.recoveryCodes().get(1))).isFalse();
        assertThat(twoFactor.verifyAndConsume(stored, next)).isFalse();
        assertThat(twoFactor.useRecoveryCode(stored, setup.recoveryCodes().get(2))).isTrue();
    }

    @Test
    void anEnrolmentCanBeResetTwiceAtOnce() {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        afterReadingACopy(agent, () -> twoFactor.reset(agent.getEmail()), () -> twoFactor.reset(agent.getEmail()));
        assertThat(enrolments.findByAgentId(agent.getId())).isEmpty();
    }

    /** Seconds since the start, for a controller and its store. */
    private static final class Seconds extends Clock {
        private long at;

        @Override
        public Instant instant() {
            return Instant.ofEpochSecond(1_000_000 + at);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private TwoFactorUiController instance(GuestRateLimitStore store, Clock clock) {
        TwoFactorUiController instance = instance(store);
        ReflectionTestUtils.setField(instance, "clock", clock);
        return instance;
    }

    /** Whether an attempt goes ahead; when it does, its code is refused. */
    private boolean attempt(TwoFactorUiController instance, AgentProfile who) {
        try {
            assertThat(disable(instance, who, "{\"code\":\"abcdef\"}").getStatusCode().value()).isEqualTo(429);
            return false;
        } catch (ValidationFailedException wrongCode) {
            return true;
        }
    }

    @Test
    void atMostFiveAttemptsPassInAnySixtySeconds() {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        Seconds clock = new Seconds();
        TwoFactorUiController instance = instance(new InMemoryGuestRateLimitStore(clock), clock);
        assertThat(attempt(instance, agent)).isTrue();
        clock.at = 59;
        for (int i = 0; i < 4; i++) {
            assertThat(attempt(instance, agent)).isTrue();
        }
        assertThat(attempt(instance, agent)).isFalse();
        // The first one has expired, so one more passes; the four at 59 seconds still count.
        clock.at = 61;
        assertThat(attempt(instance, agent)).isTrue();
        assertThat(attempt(instance, agent)).isFalse();
        clock.at = 118;
        ResponseEntity<Void> refused = disable(instance, agent, "{}");
        assertThat(refused.getStatusCode().value()).isEqualTo(429);
        assertThat(refused.getHeaders().getFirst("Retry-After")).isEqualTo("2");
        // The refused ones were not counted.
        clock.at = 120;
        for (int i = 0; i < 4; i++) {
            assertThat(attempt(instance, agent)).isTrue();
        }
        assertThat(attempt(instance, agent)).isFalse();
    }

    @Test
    void anAttemptLeavesOtherAgentsAloneAndIdleOnesAreSweptOnceAMinute() {
        List<AgentProfile> staff = Stream.of("one", "two", "three")
                .map(name -> staff(agents, name, false, null)).toList();
        staff.forEach(this::enrol);
        Seconds clock = new Seconds();
        TwoFactorUiController instance = instance(new InMemoryGuestRateLimitStore(clock), clock);
        Map<?, ?> known = (Map<?, ?>) ReflectionTestUtils.getField(instance, "attempts");
        attempt(instance, staff.get(1));
        clock.at = 10;
        attempt(instance, staff.get(0));
        clock.at = 61;
        attempt(instance, staff.get(1));
        clock.at = 75;
        attempt(instance, staff.get(1));
        assertThat(known.containsKey(staff.get(0).getId())).isTrue();
        clock.at = 125;
        attempt(instance, staff.get(2));
        assertThat(known.containsKey(staff.get(0).getId())).isFalse();
        assertThat(known.containsKey(staff.get(1).getId())).isTrue();
    }

    /** Two requests at the same moment may record their attempts in the other order. */
    @Test
    void attemptsRecordedOutOfOrderCountUntilEachHasExpired() {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        AgentProfile other = staff(agents, "other", false, null);
        enrol(other);
        Seconds clock = new Seconds();
        TwoFactorUiController instance = instance((key, window) -> new GuestRateLimitStore.Hit(1, window), clock);
        assertThat(attempt(instance, other)).isTrue();
        for (long at : new long[] {12, 12, 12, 12, 10}) {
            clock.at = at;
            assertThat(attempt(instance, agent)).isTrue();
        }
        clock.at = 30;
        ResponseEntity<Void> refused = disable(instance, agent, "{}");
        assertThat(refused.getStatusCode().value()).isEqualTo(429);
        assertThat(refused.getHeaders().getFirst("Retry-After")).isEqualTo("41");
        // The sweep at 71 seconds: only the attempt at 10 has expired.
        clock.at = 71;
        assertThat(attempt(instance, other)).isTrue();
        assertThat(attempt(instance, agent)).isTrue();
        assertThat(attempt(instance, agent)).isFalse();
    }

    @Test
    void anAttemptTheSharedStoreRefusesDoesNotCountHere() {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        Seconds clock = new Seconds();
        GuestRateLimitStore store = new InMemoryGuestRateLimitStore(clock);
        TwoFactorUiController one = instance(store, clock);
        for (int i = 0; i < 5; i++) {
            assertThat(attempt(one, agent)).isTrue();
        }
        AtomicBoolean down = new AtomicBoolean();
        TwoFactorUiController two = instance((key, window) -> {
            if (down.get()) {
                throw new IllegalStateException("store unavailable");
            }
            return store.increment(key, window);
        }, clock);
        clock.at = 50;
        for (int i = 0; i < 5; i++) {
            assertThat(attempt(two, agent)).isFalse();
        }
        down.set(true);
        assertThatThrownBy(() -> attempt(two, agent)).hasMessage("store unavailable");
        down.set(false);
        clock.at = 60;
        for (int i = 0; i < 5; i++) {
            assertThat(attempt(two, agent)).isTrue();
        }
        assertThat(attempt(two, agent)).isFalse();
    }

    private TwoFactorUiController instance(GuestRateLimitStore store) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("store", store));
        return new TwoFactorUiController(renderer, inertia, twoFactor, authorization, routes,
                beans.getBeanProvider(GuestRateLimitStore.class));
    }

    private ResponseEntity<Void> disable(TwoFactorUiController instance, AgentProfile who, String json) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            return instance.disable(request,
                    UsernamePasswordAuthenticationToken.authenticated(who.getEmail(), null, List.of()));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void instancesShareTheAttemptLimitThroughTheHostsStore() {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        GuestRateLimitStore store = new InMemoryGuestRateLimitStore();
        List<TwoFactorUiController> instances = List.of(instance(store), instance(store));
        for (int i = 0; i < 5; i++) {
            TwoFactorUiController next = instances.get(i % 2);
            assertThatThrownBy(() -> disable(next, agent, "{\"code\":\"abcdef\"}"))
                    .isInstanceOf(ValidationFailedException.class);
        }
        for (TwoFactorUiController each : instances) {
            ResponseEntity<Void> refused = disable(each, agent, "{\"recovery_code\":\"" + recovery + "\"}");
            assertThat(refused.getStatusCode().value()).isEqualTo(429);
            assertThat(Long.parseLong(refused.getHeaders().getFirst("Retry-After"))).isBetween(1L, 60L);
        }
        assertThat(enrolments.findByAgentId(agent.getId())).isPresent();
    }

    @Test
    void noCodeIsCheckedWhileTheAttemptStoreFails() {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        TwoFactorUiController failing = instance((key, window) -> {
            throw new IllegalStateException("store unavailable");
        });
        assertThatThrownBy(() -> disable(failing, agent, "{\"recovery_code\":\"" + recovery + "\"}"))
                .hasMessage("store unavailable");
        assertThat(enrolments.findByAgentId(agent.getId())).isPresent();
    }

    @Test
    void theGateReadsInATransactionThatIsNotReadOnly() {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        List<Boolean> writable = new ArrayList<>();
        AgentProfileRepository recording = (AgentProfileRepository) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {AgentProfileRepository.class}, (proxy, method, args) -> {
                    writable.add(TransactionSynchronizationManager.isActualTransactionActive()
                            && !TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                    return method.invoke(agents, args);
                });
        Object target = AopTestUtils.getTargetObject(twoFactor);
        ReflectionTestUtils.setField(target, "agents", recording);
        try {
            assertThat(twoFactor.confirmedFor(agent.getEmail())).isTrue();
        } finally {
            ReflectionTestUtils.setField(target, "agents", agents);
        }
        assertThat(writable).containsExactly(true);
    }

    @Test
    void theVerifyRouteIsThrottled() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        MockHttpSession session = new MockHttpSession();
        for (int i = 0; i < 5; i++) {
            verify(session, agent, "{\"code\":\"abcdef\"}").andExpect(status().isSeeOther());
        }
        verify(session, agent, "{\"code\":\"abcdef\"}").andExpect(status().isTooManyRequests());
    }

    @Test
    void aNewLoginIsChallengedAgain() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        String secret = enrol(agent);
        MockHttpSession session = new MockHttpSession();
        verify(session, agent, "{\"code\":\"" + nextCode(secret) + "\"}").andExpect(status().isSeeOther());
        mvc.perform(get("/escalated/agent").session(session).with(user(agent.getEmail()))).andExpect(status().isOk());

        // The host's login (an interactive sign-in) in this session clears the mark.
        MockHttpServletRequest login = new MockHttpServletRequest();
        login.setSession(session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(login));
        try {
            events.publishEvent(new InteractiveAuthenticationSuccessEvent(
                    UsernamePasswordAuthenticationToken.authenticated(agent.getEmail(), null, List.of()), getClass()));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        mvc.perform(get("/escalated/agent").session(session).with(user(agent.getEmail()))).andExpect(status().isFound());
        // And a session that passed for one user does not count for another.
        AgentProfile other = staff(agents, "other", false, null);
        enrol(other);
        mvc.perform(get("/escalated/agent").session(session).with(user(other.getEmail()))).andExpect(status().isFound());
    }

    @Test
    void anAgentCanEnrol() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        MockHttpSession session = new MockHttpSession();
        JsonNode index = page(session, agent, "/escalated/admin/settings/two-factor");
        assertThat(index.get("component").asText()).isEqualTo("Escalated/Admin/Settings/TwoFactor");
        assertThat(index.get("props").get("enabled").asBoolean()).isFalse();
        assertThat(index.get("props").get("pending").asBoolean()).isFalse();
        assertThat(index.get("props").get("required").asBoolean()).isFalse();

        mvc.perform(post("/escalated/admin/settings/two-factor/setup").session(session).with(user(agent.getEmail()))
                .with(xsrf()).header("X-Inertia", "true")).andExpect(status().isSeeOther());
        JsonNode pending = page(session, agent, "/escalated/admin/settings/two-factor");
        JsonNode setup = pending.get("props").get("flash").get("two_factor_setup");
        assertThat(setup.get("qr_uri").asText()).startsWith("otpauth://totp/");
        assertThat(setup.get("recovery_codes").size()).isEqualTo(8);
        assertThat(pending.get("props").get("pending").asBoolean()).isTrue();
        Matcher secret = SECRET.matcher(setup.get("qr_uri").asText());
        assertThat(secret.find()).isTrue();
        // Stored encrypted, never as the base32 secret itself.
        TwoFactor stored = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(stored.getSecret()).doesNotContain(secret.group(1));
        assertThat(pending.toString()).doesNotContain(stored.getSecret());

        mvc.perform(post("/escalated/admin/settings/two-factor/confirm").session(session).with(user(agent.getEmail()))
                        .with(xsrf()).header("X-Inertia", "true").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + twoFactor.codeAt(secret.group(1), Instant.now()) + "\"}"))
                .andExpect(status().isSeeOther());
        JsonNode confirmed = page(session, agent, "/escalated/admin/settings/two-factor");
        assertThat(confirmed.get("props").get("enabled").asBoolean()).isTrue();
        assertThat(confirmed.get("props").get("flash").get("two_factor_confirmed").get("recovery_codes").size())
                .isEqualTo(8);

        disable(session, agent, "{\"code\":\"" + nextCode(secret.group(1)) + "\"}").andExpect(status().isSeeOther());
        assertThat(enrolments.findByAgentId(agent.getId())).isEmpty();
    }

    @Test
    void thePageSaysThatDisablingNeedsACode() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        JsonNode props = page(passed(agent), agent, "/escalated/admin/settings/two-factor").get("props");
        assertThat(props.get("enabled").asBoolean()).isTrue();
        assertThat(props.get("disable_requires_code").asBoolean()).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{}|code",
        "{|code",
        "{\"code\":\" \"}|code",
        "{\"code\":\"abcdef\"}|code",
        "{\"recovery_code\":\"AAAA1111-BBBB2222\"}|recovery_code",
        "{\"code\":[\"1\"]}|code",
        "{\"code\":1}|code",
        "{\"recovery_code\":{\"a\":1}}|recovery_code",
    })
    void disablingIsRefusedWithoutAValidCode(String body, String field) throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        String recoveryCodes = enrolments.findByAgentId(agent.getId()).orElseThrow().getRecoveryCodes();
        MockHttpSession session = passed(agent);

        disable(session, agent, body).andExpect(status().isSeeOther());

        JsonNode props = page(session, agent, "/escalated/admin/settings/two-factor").get("props");
        assertThat(props.get("errors").size()).isEqualTo(1);
        assertThat(props.get("errors").has(field)).isTrue();
        assertThat(props.get("enabled").asBoolean()).isTrue();
        assertThat(enrolments.findByAgentId(agent.getId()).orElseThrow().getRecoveryCodes()).isEqualTo(recoveryCodes);
    }

    @Test
    void theRequestIsReadBeforeTheEnrolmentIsLocked() {
        AgentProfile agent = staff(agents, "agent", false, null);
        String code = nextCode(enrol(agent));
        List<Boolean> readInTransaction = new ArrayList<>();
        MockHttpServletRequest request = new MockHttpServletRequest() {
            @Override
            public ServletInputStream getInputStream() {
                readInTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
                return super.getInputStream();
            }
        };
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent(("{\"code\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            controller.disable(request, UsernamePasswordAuthenticationToken.authenticated(agent.getEmail(), null, List.of()));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        assertThat(readInTransaction).containsExactly(false);
        assertThat(enrolments.findByAgentId(agent.getId())).isEmpty();
    }

    @Test
    void aRecoveryCodeDisables() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        disable(passed(agent), agent, "{\"recovery_code\":\"" + recovery + "\"}").andExpect(status().isSeeOther());
        assertThat(enrolments.findByAgentId(agent.getId())).isEmpty();
    }

    @Test
    void aUsedCodeDoesNotDisable() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        String code = nextCode(enrol(agent));
        MockHttpSession session = new MockHttpSession();
        verify(session, agent, "{\"code\":\"" + code + "\"}").andExpect(status().isSeeOther());

        disable(session, agent, "{\"code\":\"" + code + "\"}").andExpect(status().isSeeOther());

        assertThat(page(session, agent, "/escalated/admin/settings/two-factor").get("props").get("errors")
                .get("code").asText()).isEqualTo("That code is not valid.");
        assertThat(enrolments.findByAgentId(agent.getId())).isPresent();
    }

    @Test
    void aCodeIsNotUsedUpWhenTheRemovalFails() {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        assertThatThrownBy(() -> twoFactor.disableOwn(agent.getId(), enrolment -> {
            assertThat(twoFactor.useRecoveryCode(enrolment, recovery)).isTrue();
            throw new IllegalStateException("stopped");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(twoFactor.useRecoveryCode(enrolments.findByAgentId(agent.getId()).orElseThrow(), recovery)).isTrue();
    }

    @Test
    void disablingSharesTheAttemptLimitOfTheChallenge() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        String recovery = enrolWithRecoveryCode(agent);
        MockHttpSession session = passed(agent);
        for (int i = 0; i < 3; i++) {
            disable(session, agent, "{\"code\":\"abcdef\"}").andExpect(status().isSeeOther());
        }
        for (int i = 0; i < 2; i++) {
            verify(new MockHttpSession(), agent, "{\"code\":\"abcdef\"}").andExpect(status().isSeeOther());
        }
        String valid = "{\"recovery_code\":\"" + recovery + "\"}";
        disable(session, agent, valid).andExpect(status().isTooManyRequests());
        verify(session, agent, valid).andExpect(status().isTooManyRequests());
        assertThat(enrolments.findByAgentId(agent.getId())).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{", "{\"code\":[1]}"})
    void anUnfinishedSetupIsRemovedWithoutACode(String body) throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        twoFactor.setup(agent);
        disable(new MockHttpSession(), agent, body).andExpect(status().isSeeOther());
        assertThat(enrolments.findByAgentId(agent.getId())).isEmpty();
    }

    @Test
    void whenRequiredAnUnenrolledUserCanReachOnlyEnrolment() throws Exception {
        AgentProfile admin = staff(agents, "admin", true, null);
        AgentProfile agent = staff(agents, "agent", false, null);
        mvc.perform(get("/escalated/agent").with(user(agent.getEmail()))).andExpect(status().isOk());
        assertThat(AccessTestSupport.shared(mvc, "/escalated/agent", agent).get("two_factor_required").asBoolean())
                .isFalse();

        // The frontend's "require for all staff" switch posts only this key (escalated-laravel #275).
        MockHttpSession session = new MockHttpSession();
        mvc.perform(post("/escalated/admin/settings").session(session).with(user(admin.getEmail())).with(xsrf())
                        .header("X-Inertia", "true").header("Referer", "http://localhost/escalated/admin/settings/two-factor")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"two_factor_required\":true}"))
                .andExpect(status().isSeeOther());
        assertThat(settings.get("two_factor_required")).contains("1");

        mvc.perform(get("/escalated/agent").with(user(agent.getEmail())))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/escalated/admin/settings/two-factor"));
        mvc.perform(get("/escalated/admin/settings").with(user(admin.getEmail()))).andExpect(status().isFound());
        JsonNode enrolment = page(new MockHttpSession(), agent, "/escalated/admin/settings/two-factor");
        assertThat(enrolment.get("props").get("required").asBoolean()).isTrue();
        assertThat(enrolment.get("props").get("escalated").get("two_factor_required").asBoolean()).isTrue();
    }

    @Test
    void pluginEndpointsAreChallengedInTheSession() throws Exception {
        AgentProfile admin = staff(agents, "admin", true, null);
        String endpoint = "/escalated/api/plugins/no-such-plugin/data";
        mvc.perform(get(endpoint).with(user(admin.getEmail()))).andExpect(status().isNotFound());

        settings.set("two_factor_required", "1", "general");
        mvc.perform(get(endpoint).with(user(admin.getEmail()))).andExpect(status().isForbidden());
        settings.set("two_factor_required", "0", "general");

        enrol(admin);
        mvc.perform(get(endpoint).with(user(admin.getEmail())))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.two_factor_required").value(true));
        mvc.perform(get(endpoint).session(passed(admin)).with(user(admin.getEmail()))).andExpect(status().isNotFound());

        String token = (String) apiTokens.createToken("cli", admin.getId(), "*", null).get("plainTextToken");
        mvc.perform(get(endpoint).header("Authorization", "Bearer " + token)).andExpect(status().isNotFound());
    }

    @Test
    void theTokenApiIsNotChallenged() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        String token = (String) apiTokens.createToken("cli", agent.getId(), "*", null).get("plainTextToken");
        mvc.perform(get("/escalated/api/agent/tickets").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
    }

    @Test
    void theSwitchIsShared() throws Exception {
        AgentProfile agent = staff(agents, "agent", false, null);
        assertThat(AccessTestSupport.shared(mvc, "/escalated/agent", agent).get("features").get("two_factor")
                .asBoolean()).isTrue();
    }

    @Test
    void anAdminCanResetAnEnrolment() {
        AgentProfile agent = staff(agents, "agent", false, null);
        enrol(agent);
        twoFactor.reset(agent.getEmail());
        assertThat(enrolments.findByAgentId(agent.getId())).isEmpty();
    }
}
