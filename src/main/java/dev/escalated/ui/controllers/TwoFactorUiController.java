package dev.escalated.ui.controllers;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.TwoFactor;
import dev.escalated.security.EscalatedAuthorization;
import dev.escalated.security.TwoFactorSession;
import dev.escalated.services.TwoFactorService;
import dev.escalated.services.ratelimit.GuestRateLimitStore;
import dev.escalated.services.ratelimit.InMemoryGuestRateLimitStore;
import dev.escalated.ui.EscalatedUiRenderer;
import dev.escalated.ui.Inertia;
import dev.escalated.ui.UiInput;
import dev.escalated.ui.UiRoutes;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * Two-factor enrolment and the challenge (ADR 2026-10-29-configurable-access-features), escalated-
 * laravel's {@code Admin\TwoFactorController} and {@code TwoFactorChallengeController}.
 *
 * <ul>
 *   <li>{@code GET /escalated/admin/settings/two-factor} renders {@code Admin/Settings/TwoFactor}
 *       ({@code enabled}, {@code pending}, {@code required}, {@code disable_requires_code}) for
 *       every staff user, not only admins; {@code setup}, {@code confirm} and {@code disable} posts
 *       manage the user's own enrolment. Disabling a confirmed one takes {@code code} or
 *       {@code recovery_code}.
 *   <li>{@code GET /escalated/two-factor/challenge} renders {@code Auth/TwoFactorChallenge}
 *       ({@code action}, {@code error}); posting {@code code} or {@code recovery_code} to the same
 *       path passes it, 5 attempts per user per minute, shared with {@code disable}.
 * </ul>
 *
 * <p>Every route answers 404 while {@code ESCALATED_TWO_FACTOR} is off ({@code EnsureAccessFeaturesFilter}).
 */
@Controller
@ConditionalOnProperty(prefix = "escalated.ui", name = "enabled", havingValue = "true")
@RequestMapping(UiRoutes.PREFIX)
public class TwoFactorUiController {

    static final int ATTEMPTS_PER_MINUTE = 5;

    private static final Duration WINDOW = Duration.ofMinutes(1);

    private static final Logger log = LoggerFactory.getLogger(TwoFactorUiController.class);

    private final EscalatedUiRenderer renderer;
    private final Inertia inertia;
    private final TwoFactorService twoFactor;
    private final EscalatedAuthorization authorization;
    private final UiRoutes routes;
    private final GuestRateLimitStore limits;
    private final Map<Long, List<Long>> attempts = new ConcurrentHashMap<>();
    private volatile long nextSweep;
    private Clock clock = Clock.systemUTC();

    public TwoFactorUiController(EscalatedUiRenderer renderer, Inertia inertia, TwoFactorService twoFactor,
                                 EscalatedAuthorization authorization, UiRoutes routes,
                                 ObjectProvider<GuestRateLimitStore> store) {
        this.renderer = renderer;
        this.inertia = inertia;
        this.twoFactor = twoFactor;
        this.authorization = authorization;
        this.routes = routes;
        this.limits = store.getIfAvailable(InMemoryGuestRateLimitStore::new);
    }

    // ── Enrolment ───────────────────────────────────────────────────────

    @GetMapping("/admin/settings/two-factor")
    public Object index(Authentication user) {
        Optional<TwoFactor> enrolment = profile(user).flatMap(profile -> twoFactor.enrolment(profile.getId()));
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("enabled", enrolment.map(TwoFactor::isConfirmed).orElse(false));
        props.put("pending", enrolment.map(e -> !e.isConfirmed()).orElse(false));
        props.put("required", twoFactor.required());
        props.put("disable_requires_code", true);
        return renderer.render("Escalated/Admin/Settings/TwoFactor", props);
    }

    @PostMapping("/admin/settings/two-factor/setup")
    public ResponseEntity<Void> setup(Authentication user) {
        AgentProfile profile = profile(user).orElse(null);
        if (profile == null) {
            return ResponseEntity.status(403).build();
        }
        TwoFactorService.Setup setup;
        try {
            setup = twoFactor.setup(profile);
        } catch (TwoFactorService.AlreadyEnabledException enabled) {
            inertia.flash("error", enabled.getMessage());
            return back();
        } catch (ConcurrencyFailureException concurrent) {
            // The other one may already be shown: keep it.
            inertia.flash("error", "Another two-factor setup was started at the same moment. Please try again.");
            return back();
        } catch (IllegalStateException unconfigured) {
            log.error("Escalated two-factor setup failed: {}", unconfigured.getMessage());
            inertia.flash("error", "Two-factor authentication is not configured on this server.");
            return back();
        }
        Map<String, Object> flash = new LinkedHashMap<>();
        flash.put("qr_uri", setup.qrUri());
        flash.put("recovery_codes", setup.recoveryCodes());
        inertia.flash("two_factor_setup", flash);
        return back();
    }

    @PostMapping("/admin/settings/two-factor/confirm")
    public ResponseEntity<Void> confirm(HttpServletRequest request, Authentication user) {
        AgentProfile profile = profile(user).orElse(null);
        if (profile == null) {
            return ResponseEntity.status(403).build();
        }
        UiInput input = UiInput.of(request);
        String code = input.string("code");
        if (code == null) {
            throw UiInput.invalid("code", "The code field is required.");
        }
        if (code.length() != 6) {
            throw UiInput.invalid("code", "The code field must be 6 characters.");
        }
        if (twoFactor.enrolment(profile.getId()).filter(e -> !e.isConfirmed()).isEmpty()) {
            throw UiInput.invalid("code", "No pending two-factor setup found.");
        }
        Optional<List<String>> codes = orTryAgain(input, () -> twoFactor.confirm(profile.getId(), code));
        if (codes.isEmpty()) {
            throw UiInput.invalid("code", "Invalid verification code.");
        }
        // The code just entered proves the second factor for this session.
        TwoFactorSession.markPassed(request, user.getName());
        inertia.flash("success", "Two-factor authentication enabled.");
        inertia.flash("two_factor_confirmed", Map.of("recovery_codes", codes.get()));
        return back();
    }

    @PostMapping("/admin/settings/two-factor/disable")
    public ResponseEntity<Void> disable(HttpServletRequest request, Authentication user) {
        AgentProfile profile = profile(user).orElse(null);
        if (profile != null) {
            ResponseEntity<Void> refused = refusedAttempt(profile);
            if (refused != null) {
                return refused;
            }
            // Read before the enrolment is locked, so a slow request does not hold the lock.
            UiInput input = inputOrEmpty(request);
            orTryAgain(input, () -> {
                twoFactor.disableOwn(profile.getId(), enrolment -> requireCode(input, request, user, enrolment));
                return null;
            });
        }
        inertia.flash("success", "Two-factor authentication disabled.");
        return back();
    }

    // ── Challenge ───────────────────────────────────────────────────────

    @GetMapping("/two-factor/challenge")
    public Object challenge(HttpServletRequest request, Authentication user) {
        if (!twoFactor.confirmedFor(user.getName()) || TwoFactorSession.passed(request, user.getName())) {
            return inertia.redirect(intended(request, user));
        }
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("action", ServletUriComponentsBuilder.fromContextPath(request)
                .path(UiRoutes.PREFIX + "/two-factor/challenge").build().toUriString());
        props.put("error", "");
        return renderer.render("Escalated/Auth/TwoFactorChallenge", props);
    }

    @PostMapping("/two-factor/challenge")
    public ResponseEntity<Void> verify(HttpServletRequest request, Authentication user) {
        Optional<AgentProfile> profile = profile(user);
        ResponseEntity<Void> refused = profile.map(this::refusedAttempt).orElse(null);
        if (refused != null) {
            return refused;
        }
        Optional<TwoFactor> enrolment = profile.flatMap(agent -> twoFactor.confirmedFor(agent.getId()));
        if (enrolment.isEmpty()) {
            return inertia.redirect(intended(request, user));
        }
        UiInput input = UiInput.of(request);
        orTryAgain(input, () -> {
            requireCode(input, request, user, enrolment.get());
            return null;
        });
        TwoFactorSession.markPassed(request, user.getName());
        return inertia.redirect(intended(request, user));
    }

    /** What was sent, or nothing when it cannot be read: an unfinished setup is removed all the same. */
    private static UiInput inputOrEmpty(HttpServletRequest request) {
        try {
            return UiInput.of(request);
        } catch (RuntimeException unreadable) {
            return UiInput.of(Map.of());
        }
    }

    /** The result of {@code change}, or a field error when the enrolment cannot be locked in time. */
    private static <T> T orTryAgain(UiInput input, Supplier<T> change) {
        try {
            return change.get();
        } catch (ConcurrencyFailureException busy) {
            throw UiInput.invalid(input.string("recovery_code") != null ? "recovery_code" : "code",
                    "Your two-factor settings are being changed by another request. Please try again.");
        }
    }

    /** Uses up the {@code code} or {@code recovery_code} sent, or refuses it with a field error. */
    private void requireCode(UiInput input, HttpServletRequest request, Authentication user, TwoFactor enrolment) {
        String code = input.string("code");
        String recovery = input.string("recovery_code");
        for (String field : List.of("code", "recovery_code")) {
            if (input.raw(field) != null && !(input.raw(field) instanceof String)) {
                throw UiInput.invalid(field, "The " + field.replace('_', ' ') + " field must be a string.");
            }
        }
        if (code == null && recovery == null) {
            throw UiInput.invalid("code", "The code field is required when recovery code is not present.");
        }
        boolean usingRecovery = recovery != null;
        if (usingRecovery ? recovery.length() > 64 : code.length() > 16) {
            throw UiInput.invalid(usingRecovery ? "recovery_code" : "code", "The value is too long.");
        }
        boolean passed = usingRecovery
                ? twoFactor.useRecoveryCode(enrolment, recovery)
                : twoFactor.verifyAndConsume(enrolment, code);
        if (!passed) {
            log.info("Escalated: two-factor code refused for {} from {}", user.getName(), request.getRemoteAddr());
            throw usingRecovery
                    ? UiInput.invalid("recovery_code", "That recovery code is not valid.")
                    : UiInput.invalid("code", "That code is not valid.");
        }
    }

    /**
     * Counts an attempt: null when it may go ahead, otherwise the 429. By agent, not by the name
     * signed in with: several spellings may find the same agent. At most 5 in any 60 seconds here,
     * and at most 5 in the store's window for all instances together. When the store fails, so does
     * the request, before any code is checked.
     */
    private ResponseEntity<Void> refusedAttempt(AgentProfile profile) {
        long now = clock.millis();
        long wait = takeAttempt(profile.getId(), now);
        if (wait > 0) {
            return tooManyAttempts(wait);
        }
        GuestRateLimitStore.Hit hit = null;
        try {
            hit = limits.increment("escalated:two-factor:" + profile.getId(), WINDOW);
        } finally {
            // Refused after all: it must not keep the user out for longer.
            if (hit == null || hit.count() > ATTEMPTS_PER_MINUTE) {
                giveBackAttempt(profile.getId(), now);
            }
        }
        return hit.count() > ATTEMPTS_PER_MINUTE ? tooManyAttempts(hit.resetsIn().toMillis()) : null;
    }

    /** Records an attempt: 0, or without recording it the milliseconds until the next one is allowed. */
    private long takeAttempt(Long agentId, long now) {
        sweepAttempts(now);
        AtomicLong wait = new AtomicLong();
        attempts.compute(agentId, (id, known) -> {
            List<Long> recent = new ArrayList<>(known == null ? List.of() : known);
            recent.removeIf(at -> now - at > WINDOW.toMillis());
            if (recent.size() < ATTEMPTS_PER_MINUTE) {
                recent.add(now);
                // Requests at the same moment may arrive here out of order.
                Collections.sort(recent);
            } else {
                wait.set(WINDOW.toMillis() - (now - recent.get(0)) + 1);
            }
            return List.copyOf(recent);
        });
        return wait.get();
    }

    private void giveBackAttempt(Long agentId, long at) {
        attempts.computeIfPresent(agentId, (id, known) -> {
            List<Long> recent = new ArrayList<>(known);
            recent.remove(at);
            return recent.isEmpty() ? null : List.copyOf(recent);
        });
    }

    /** Drops idle agents, at most once a minute, as {@link InMemoryGuestRateLimitStore} does. */
    private void sweepAttempts(long now) {
        if (now < nextSweep) {
            return;
        }
        nextSweep = now + WINDOW.toMillis();
        attempts.values().removeIf(recent -> now - recent.get(recent.size() - 1) > WINDOW.toMillis());
    }

    private static ResponseEntity<Void> tooManyAttempts(long waitMillis) {
        long seconds = Math.max(1, (waitMillis + 999) / 1000);
        return ResponseEntity.status(429).header("Retry-After", String.valueOf(seconds)).build();
    }

    private String intended(HttpServletRequest request, Authentication user) {
        String intended = TwoFactorSession.takeIntended(request);
        if (intended != null) {
            return intended;
        }
        return authorization.isAgent(user)
                ? routes.url("escalated.agent.dashboard")
                : routes.url("escalated.admin.reports");
    }

    private ResponseEntity<Void> back() {
        return inertia.back(UiRoutes.PREFIX + "/admin/settings/two-factor");
    }

    private Optional<AgentProfile> profile(Authentication user) {
        return user == null ? Optional.empty() : twoFactor.profile(user.getName());
    }
}
