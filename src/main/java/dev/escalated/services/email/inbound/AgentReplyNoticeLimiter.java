package dev.escalated.services.email.inbound;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Caps the notices sent to a staff member whose emailed replies are rejected, so a loop of
 * rejections (a misconfigured forwarder, say) sends only a few: {@link #NOTICES_PER_HOUR} per
 * person in any hour, as escalated-laravel. Counted in this process's memory; a host running
 * several instances can declare its own bean of this type that counts somewhere they share.
 */
@Component
public class AgentReplyNoticeLimiter {

    /** Same allowance as escalated-laravel. */
    public static final int NOTICES_PER_HOUR = 3;

    private static final Duration WINDOW = Duration.ofHours(1);

    private final Map<String, Deque<Instant>> sent = new ConcurrentHashMap<>();
    private final Clock clock;

    public AgentReplyNoticeLimiter() {
        this(Clock.systemUTC());
    }

    public AgentReplyNoticeLimiter(Clock clock) {
        this.clock = clock;
    }

    /** Takes one notice from {@code person}'s allowance; false when it is used up. */
    public boolean tryAcquire(String person) {
        Instant now = clock.instant();
        Instant since = now.minus(WINDOW);
        Deque<Instant> times = sent.computeIfAbsent(person, key -> new ArrayDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && !times.peekFirst().isAfter(since)) {
                times.pollFirst();
            }
            if (times.size() >= NOTICES_PER_HOUR) {
                return false;
            }
            times.addLast(now);
            return true;
        }
    }
}
