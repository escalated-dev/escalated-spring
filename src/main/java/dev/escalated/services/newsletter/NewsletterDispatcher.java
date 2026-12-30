package dev.escalated.services.newsletter;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.Contact;
import dev.escalated.models.newsletter.Newsletter;
import dev.escalated.models.newsletter.NewsletterDelivery;
import dev.escalated.models.newsletter.NewsletterTemplate;
import dev.escalated.repositories.ContactRepository;
import dev.escalated.repositories.NewsletterDeliveryRepository;
import dev.escalated.repositories.NewsletterRepository;
import dev.escalated.repositories.NewsletterTemplateRepository;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(prefix = "escalated.newsletters", name = "enabled", havingValue = "true")
public class NewsletterDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NewsletterDispatcher.class);
    private static final int[] BACKOFF_MINUTES = {1, 5, 30};

    private final EscalatedProperties properties;
    private final NewsletterRepository newsletters;
    private final NewsletterDeliveryRepository deliveries;
    private final NewsletterTemplateRepository templates;
    private final ContactRepository contacts;
    private final NewsletterRenderer renderer;
    private final JavaMailSender mailSender;
    private final TransactionTemplate transactions;
    private final Map<String, MinuteCounter> sentByMinute = new ConcurrentHashMap<>();

    public NewsletterDispatcher(
            EscalatedProperties properties,
            NewsletterRepository newsletters,
            NewsletterDeliveryRepository deliveries,
            NewsletterTemplateRepository templates,
            ContactRepository contacts,
            NewsletterRenderer renderer,
            @Autowired(required = false) JavaMailSender mailSender,
            @Qualifier(EscalatedTransactionManagers.ESCALATED) PlatformTransactionManager transactionManager) {
        this.properties = properties;
        this.newsletters = newsletters;
        this.deliveries = deliveries;
        this.templates = templates;
        this.contacts = contacts;
        this.renderer = renderer;
        this.mailSender = mailSender;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Mails one batch. Every claim and every outcome is committed on its own, also when the caller
     * has a transaction: a mail cannot be rolled back, so no later error may undo what is recorded
     * about it. When an outcome cannot be saved the run stops with that error.
     */
    public void dispatchBatch() {
        if (!properties.getNewsletters().isEnabled()) {
            return;
        }

        transactions.executeWithoutResult(status -> reclaimStuckRows());

        EscalatedProperties.NewslettersProperties config = properties.getNewsletters();
        int batchSize = config.getBatchSize();
        int rateLimit = config.getRateLimitPerMinute();
        int allowance = Math.max(0, rateLimit - sentThisMinute());

        if (allowance == 0) {
            finishNewsletters();
            return;
        }

        Instant now = Instant.now();
        List<NewsletterDelivery> pending = deliveries.findPendingForDispatch(
                now, PageRequest.of(0, Math.min(batchSize, allowance)));

        if (pending.isEmpty()) {
            finishNewsletters();
            return;
        }

        // Claimed one by one, right before mailing: another instance may have read the same rows.
        for (Long id : pending.stream().map(NewsletterDelivery::getId).toList()) {
            Integer claimed = transactions.execute(status -> deliveries.claimPending(id, Instant.now()));
            if (claimed != null && claimed == 1) {
                incrementSentThisMinute(1);
                dispatchOne(id);
            }
        }

        finishNewsletters();
    }

    private void dispatchOne(Long deliveryId) {
        NewsletterDelivery delivery = deliveries.findById(deliveryId).orElse(null);
        if (delivery == null) {
            return;
        }
        Newsletter newsletter = newsletters.findById(delivery.getNewsletterId()).orElse(null);
        if (newsletter == null) {
            return;
        }
        Contact contact = contacts.findById(delivery.getContactId()).orElse(null);
        if (contact == null) {
            return;
        }
        NewsletterTemplate template = newsletter.getTemplateId() == null
                ? null
                : templates.findById(newsletter.getTemplateId()).orElse(null);

        try {
            if (mailSender == null) {
                throw new IllegalStateException("Mailer not configured — set spring.mail.* to enable sending");
            }
            String html = renderer.render(delivery, newsletter, contact, template);
            String unsub = renderer.unsubscribeUrl(delivery);
            String host = hostFromAppUrl();

            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setTo(delivery.getEmailAtSend());
            helper.setFrom(formatFrom(newsletter));
            if (newsletter.getReplyTo() != null && !newsletter.getReplyTo().isBlank()) {
                helper.setReplyTo(newsletter.getReplyTo());
            }
            helper.setSubject(newsletter.getSubject());
            helper.setText(html, true);
            message.setHeader("List-Unsubscribe", "<" + unsub + ">");
            message.setHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
            message.setHeader("X-Escalated-Newsletter-Id", String.valueOf(newsletter.getId()));
            message.setHeader(
                    "Message-ID",
                    "<n-" + newsletter.getId() + "-" + delivery.getTrackingToken() + "@" + host + ">");
            mailSender.send(message);
        } catch (Exception ex) {
            log.warn("Newsletter delivery {} failed: {}", delivery.getId(), ex.getMessage());
            short attempts = (short) (delivery.getAttemptCount() + 1);
            boolean last = attempts >= 3;
            transactions.executeWithoutResult(status -> deliveries.recordFailedAttempt(
                    deliveryId, last ? "failed" : "pending", attempts,
                    last ? ex.getMessage() : delivery.getFailureReason(), last ? null : backoffDate(attempts)));
            return;
        }
        // Outside the try: the mail is out, so an error from here on must not make it pending again.
        transactions.executeWithoutResult(status -> deliveries.recordSent(deliveryId, Instant.now()));
        transactions.executeWithoutResult(status -> newsletters.incrementSummarySent(newsletter.getId()));
    }

    private String formatFrom(Newsletter newsletter) throws Exception {
        if (newsletter.getFromName() != null && !newsletter.getFromName().isBlank()) {
            return new InternetAddress(newsletter.getFromEmail(), newsletter.getFromName()).toString();
        }
        return newsletter.getFromEmail();
    }

    private void reclaimStuckRows() {
        int minutes = properties.getNewsletters().getClaimTimeoutMinutes();
        Instant cutoff = Instant.now().minusSeconds(minutes * 60L);
        deliveries.reclaimStuck(cutoff);
    }

    private void finishNewsletters() {
        transactions.executeWithoutResult(status -> {
            finalizeCompletedNewsletters();
            checkAutoPauseAcrossActiveNewsletters();
        });
    }

    private void finalizeCompletedNewsletters() {
        for (Newsletter newsletter : newsletters.findByStatus("sending")) {
            long remaining = deliveries.countByNewsletterIdAndStatusIn(
                    newsletter.getId(), List.of("pending", "queued"));
            if (remaining == 0) {
                newsletter.setStatus("sent");
                if (newsletter.getSentAt() == null) {
                    newsletter.setSentAt(Instant.now());
                }
                newsletters.save(newsletter);
            }
        }
    }

    private void checkAutoPauseAcrossActiveNewsletters() {
        int threshold = properties.getNewsletters().getAutoPauseThreshold();
        double rate = properties.getNewsletters().getAutoPauseBounceRate();
        for (Newsletter newsletter : newsletters.findByStatus("sending")) {
            List<NewsletterDelivery> sample = deliveries.findFirstTerminalByNewsletter(
                    newsletter.getId(), PageRequest.of(0, threshold));
            if (sample.size() < threshold) {
                continue;
            }
            long bounced = sample.stream().filter(d -> "bounced".equals(d.getStatus())).count();
            if (bounced / (double) threshold >= rate) {
                newsletter.setStatus("paused");
                newsletters.save(newsletter);
                log.warn("Newsletter {} auto-paused: {}/{} bounced", newsletter.getId(), bounced, threshold);
            }
        }
    }

    private Instant backoffDate(short attempts) {
        int index = Math.max(0, attempts - 1);
        int minutes = BACKOFF_MINUTES[Math.min(index, BACKOFF_MINUTES.length - 1)];
        return Instant.now().plusSeconds(minutes * 60L);
    }

    private int sentThisMinute() {
        MinuteCounter counter = sentByMinute.get(minuteKey());
        if (counter == null || counter.expiresAt <= System.currentTimeMillis()) {
            return 0;
        }
        return counter.count;
    }

    private void incrementSentThisMinute(int count) {
        String key = minuteKey();
        sentByMinute.compute(key, (k, existing) -> {
            int current = existing == null || existing.expiresAt <= System.currentTimeMillis()
                    ? 0
                    : existing.count;
            return new MinuteCounter(current + count, System.currentTimeMillis() + 120_000);
        });
    }

    private static String minuteKey() {
        return DateTimeFormatter.ofPattern("yyyyMMddHHmm").withZone(ZoneOffset.UTC).format(Instant.now());
    }

    private String hostFromAppUrl() {
        try {
            return new java.net.URI(properties.getNewsletters().getAppUrl()).getHost();
        } catch (Exception ex) {
            return "localhost";
        }
    }

    private record MinuteCounter(int count, long expiresAt) {}
}
