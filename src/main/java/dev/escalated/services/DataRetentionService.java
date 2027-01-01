package dev.escalated.services;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.TicketStatus;
import dev.escalated.services.email.inbound.AttachmentStorage;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Query;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies the data retention settings the admin Data retention page saves
 * ({@code retention_closed_tickets}, {@code retention_attachments}, {@code retention_audit_logs}),
 * as escalated-laravel's {@code escalated:purge-expired}. Every period defaults to {@code never},
 * which purges nothing.
 *
 * <p>Tickets have no soft delete in this port, so a closed ticket past its period is deleted
 * outright, together with every row that points at it; Laravel's 30-day grace period and
 * {@code --force} do not apply. Attachments past their period and those of deleted tickets are
 * deleted with their files, through {@link AttachmentStorage#delete}, unless another attachment uses
 * the same file. Without a storage bean, or with one that does not delete, the files stay. Expired guest verification
 * codes are deleted. {@link dev.escalated.scheduling.RetentionScheduler} runs it daily.
 */
@Service
public class DataRetentionService {

    /**
     * What one run deleted, or on a dry run would delete. {@code attachments} includes those of
     * deleted tickets, except on a dry run, which counts only those past their own period.
     */
    public record Report(boolean dryRun, int closedTickets, int attachments, int auditLogs, int guestVerifications) {
    }

    /** What the periods would purge now: the page's {@code purgePreview}. */
    public record Preview(long tickets, long attachments, long auditLogs) {
    }

    private static final Map<String, Integer> DAYS = Map.of(
            "90_days", 90,
            "180_days", 180,
            "365_days", 365,
            "1_year", 365,
            "2_years", 730,
            "3_years", 1095,
            "5_years", 1825);

    private static final int BATCH = 200;

    /** Attachments of purged tickets, including those whose file could not be deleted on an earlier run. */
    private static final String DETACHED = "ticket_id IS NULL AND reply_id IS NULL AND file_name = ''";

    private static final Logger log = LoggerFactory.getLogger(DataRetentionService.class);

    private static final String EXPIRED_TICKETS =
            " FROM escalated_tickets WHERE status = :closed AND closed_at IS NOT NULL AND closed_at < :cutoff";

    /** Rows that point at a ticket, deleted before it, children first ({@code :ids} the batch). */
    private static final List<String> DEPENDENTS = List.of(
            // Only detached here: a file cannot be rolled back, so row and file go together afterwards.
            "UPDATE escalated_attachments SET ticket_id = NULL, reply_id = NULL, file_name = ''"
                    + " WHERE ticket_id IN (:ids) OR reply_id IN (SELECT id FROM escalated_replies WHERE ticket_id IN (:ids))",
            "DELETE FROM escalated_side_conversation_replies WHERE side_conversation_id IN"
                    + " (SELECT id FROM escalated_side_conversations WHERE ticket_id IN (:ids))",
            "DELETE FROM escalated_side_conversations WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_chat_sessions WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_custom_field_values WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_deferred_workflow_jobs WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_rule_executions WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_satisfaction_ratings WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_ticket_activities WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_ticket_followers WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_ticket_subjects WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_workflow_logs WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_ticket_tags WHERE ticket_id IN (:ids)",
            "DELETE FROM escalated_ticket_links WHERE source_ticket_id IN (:ids) OR target_ticket_id IN (:ids)",
            "DELETE FROM escalated_replies WHERE ticket_id IN (:ids)",
            "UPDATE escalated_tickets SET merged_into_ticket_id = NULL WHERE merged_into_ticket_id IN (:ids)",
            "DELETE FROM escalated_tickets WHERE id IN (:ids)");

    private final SettingsService settings;
    private final EntityManager entityManager;
    private final TransactionTemplate transactions;
    private final ObjectProvider<AttachmentStorage> storage;

    public DataRetentionService(
            SettingsService settings,
            @Qualifier("escalatedEntityManagerFactory") EntityManagerFactory factory,
            @Qualifier(EscalatedTransactionManagers.ESCALATED) PlatformTransactionManager transactionManager,
            ObjectProvider<AttachmentStorage> storage) {
        this.transactions = new TransactionTemplate(transactionManager);
        // Never the caller's: deleted files cannot be rolled back.
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.storage = storage;
        this.settings = settings;
        this.entityManager = SharedEntityManagerCreator.createSharedEntityManager(factory);
    }

    /** The period in days for a setting value; empty for {@code never} or anything unknown. */
    public static Optional<Integer> days(String setting) {
        return Optional.ofNullable(setting == null ? null : DAYS.get(setting));
    }

    private Optional<Instant> cutoff(String key, Instant now) {
        return days(settings.getOrDefault(key, "never")).map(d -> now.minus(Duration.ofDays(d)));
    }

    /** Never throws: a count it cannot make is 0, as Laravel's page does. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Preview preview(Instant now) {
        long tickets = 0;
        long attachments = 0;
        long auditLogs = 0;
        try {
            Optional<Instant> ticketCutoff = cutoff("retention_closed_tickets", now);
            if (ticketCutoff.isPresent()) {
                tickets = countExpiredTickets(ticketCutoff.get());
            }
            Optional<Instant> attachmentCutoff = cutoff("retention_attachments", now);
            if (attachmentCutoff.isPresent()) {
                attachments = count("SELECT COUNT(*) FROM escalated_attachments WHERE created_at < :cutoff",
                        attachmentCutoff.get());
            }
            Optional<Instant> auditCutoff = cutoff("retention_audit_logs", now);
            if (auditCutoff.isPresent()) {
                auditLogs = count("SELECT COUNT(*) FROM escalated_audit_logs WHERE created_at < :cutoff",
                        auditCutoff.get());
            }
        } catch (RuntimeException e) {
            return new Preview(0, 0, 0);
        }
        return new Preview(tickets, attachments, auditLogs);
    }

    /** Runs the purge as of {@code now}. With {@code dryRun} it only counts. */
    public Report purgeExpired(boolean dryRun, Instant now) {
        // Read once and in here: the caller's transaction may hold a setting that is never committed.
        Instant[] attachmentCutoff = {null};
        Report report = transactions.execute(status -> {
            attachmentCutoff[0] = cutoff("retention_attachments", now).orElse(null);
            return purgeRows(dryRun, now, attachmentCutoff[0]);
        });
        if (!dryRun) {
            int attachments = deleteAttachments(DETACHED, null);
            // Without the detached ones: what is left of those failed just now and waits for the next run.
            if (attachmentCutoff[0] != null) {
                attachments += deleteAttachments("created_at < :cutoff AND NOT (" + DETACHED + ")", attachmentCutoff[0]);
            }
            return new Report(false, report.closedTickets(), attachments, report.auditLogs(),
                    report.guestVerifications());
        }
        return report;
    }

    private Report purgeRows(boolean dryRun, Instant now, Instant attachmentCutoff) {
        int closed = 0;
        Optional<Instant> ticketCutoff = cutoff("retention_closed_tickets", now);
        if (ticketCutoff.isPresent()) {
            closed = (int) countExpiredTickets(ticketCutoff.get());
            if (!dryRun && closed > 0) {
                deleteExpiredTickets(ticketCutoff.get());
            }
        }

        int attachments = attachmentCutoff == null ? 0
                : (int) count("SELECT COUNT(*) FROM escalated_attachments WHERE created_at < :cutoff", attachmentCutoff);
        int auditLogs = purgeBefore("retention_audit_logs", "escalated_audit_logs", now, dryRun);

        int guestCodes = (int) count("SELECT COUNT(*) FROM escalated_guest_verifications WHERE expires_at <= :cutoff", now);
        if (!dryRun && guestCodes > 0) {
            nativeQuery("DELETE FROM escalated_guest_verifications WHERE expires_at <= :cutoff")
                    .setParameter("cutoff", now)
                    .executeUpdate();
        }

        entityManager.clear();
        return new Report(dryRun, closed, attachments, auditLogs, guestCodes);
    }

    private long countExpiredTickets(Instant cutoff) {
        return ((Number) nativeQuery("SELECT COUNT(*)" + EXPIRED_TICKETS)
                .setParameter("closed", TicketStatus.CLOSED.name())
                .setParameter("cutoff", cutoff)
                .getSingleResult()).longValue();
    }

    /** Hibernate fills in the default schema only where {@code {h-domain}} asks for it. */
    private Query nativeQuery(String sql) {
        return entityManager.createNativeQuery(sql.replace(" escalated_", " {h-domain}escalated_"));
    }

    private long count(String sql, Instant cutoff) {
        return ((Number) nativeQuery(sql).setParameter("cutoff", cutoff).getSingleResult())
                .longValue();
    }

    private int purgeBefore(String key, String table, Instant now, boolean dryRun) {
        Optional<Instant> cutoff = cutoff(key, now);
        if (cutoff.isEmpty()) {
            return 0;
        }
        int count = (int) count("SELECT COUNT(*) FROM " + table + " WHERE created_at < :cutoff", cutoff.get());
        if (!dryRun && count > 0) {
            nativeQuery("DELETE FROM " + table + " WHERE created_at < :cutoff")
                    .setParameter("cutoff", cutoff.get())
                    .executeUpdate();
        }
        return count;
    }

    /** Deletes the attachments {@code where} selects with their files, and returns how many. */
    private int deleteAttachments(String where, Instant cutoff) {
        AttachmentStorage files = storage.getIfAvailable();
        if (files == null) {
            return deleteAttachmentRows(where, cutoff);
        }
        int deleted = 0;
        int kept = 0;
        int[] left = {0};
        long after = 0;
        while (true) {
            Map<Long, String> batch = nextBatch(where, cutoff, after);
            if (batch.isEmpty()) {
                break;
            }
            for (Map.Entry<Long, String> attachment : batch.entrySet()) {
                after = attachment.getKey();
                try {
                    if (Boolean.TRUE.equals(transactions.execute(
                            status -> deleteAttachment(attachment.getKey(), attachment.getValue(), files, left)))) {
                        deleted++;
                    }
                } catch (RuntimeException e) {
                    kept++;
                    log.warn("[DataRetention] Could not delete attachment {}: {}", attachment.getKey(), e.getMessage());
                }
            }
        }
        if (left[0] > 0) {
            log.warn("[DataRetention] {} file(s) of purged attachments were left in place: the"
                    + " AttachmentStorage bean does not delete them.", left[0]);
        }
        if (kept > 0) {
            log.warn("[DataRetention] {} attachment(s) could not be deleted; the next run tries again.", kept);
        }
        return deleted;
    }

    /** Without a storage no file can be deleted, so the rows go at once. */
    private int deleteAttachmentRows(String where, Instant cutoff) {
        int deleted = transactions.execute(status -> {
            Query delete = nativeQuery("DELETE FROM escalated_attachments WHERE " + where);
            if (cutoff != null) {
                delete.setParameter("cutoff", cutoff);
            }
            return delete.executeUpdate();
        });
        if (deleted > 0) {
            log.warn("[DataRetention] {} attachment(s) were purged without their files: there is no"
                    + " AttachmentStorage bean.", deleted);
        }
        return deleted;
    }

    private Map<Long, String> nextBatch(String where, Instant cutoff, long after) {
        return transactions.execute(status -> {
            Query select = nativeQuery("SELECT id, file_path FROM escalated_attachments WHERE "
                            + where + " AND id > :after ORDER BY id")
                    .setParameter("after", after)
                    .setMaxResults(BATCH);
            if (cutoff != null) {
                select.setParameter("cutoff", cutoff);
            }
            return paths(select);
        });
    }

    /**
     * One attachment, row and file, in a transaction of its own, so a later failure cannot bring
     * back a row whose file is gone. The file goes last: only this commit can still fail after it,
     * and then the next run deletes the row, as deleting a missing file succeeds.
     */
    private boolean deleteAttachment(Long id, String path, AttachmentStorage files, int[] left) {
        if (nativeQuery("DELETE FROM escalated_attachments WHERE id = :id")
                .setParameter("id", id).executeUpdate() == 0) {
            return false;
        }
        // Locked, so that two runs at once cannot each leave a shared file to the other.
        boolean shared = !nativeQuery(
                        "SELECT id FROM escalated_attachments WHERE file_path = :path LIMIT 1 FOR UPDATE")
                .setParameter("path", path).getResultList().isEmpty();
        if (!shared && !files.delete(path)) {
            left[0]++;
        }
        return true;
    }

    private static Map<Long, String> paths(Query query) {
        Map<Long, String> paths = new LinkedHashMap<>();
        for (Object row : (List<?>) query.getResultList()) {
            Object[] columns = (Object[]) row;
            paths.put(((Number) columns[0]).longValue(), (String) columns[1]);
        }
        return paths;
    }

    private void deleteExpiredTickets(Instant cutoff) {
        entityManager.flush();
        while (true) {
            Query select = nativeQuery("SELECT id" + EXPIRED_TICKETS + " ORDER BY id")
                    .setParameter("closed", TicketStatus.CLOSED.name())
                    .setParameter("cutoff", cutoff)
                    .setMaxResults(BATCH);
            List<Long> ids = new ArrayList<>();
            for (Object id : (List<?>) select.getResultList()) {
                ids.add(((Number) id).longValue());
            }
            if (ids.isEmpty()) {
                return;
            }
            for (String statement : DEPENDENTS) {
                nativeQuery(statement).setParameter("ids", ids).executeUpdate();
            }
        }
    }
}
