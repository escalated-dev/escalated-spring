package dev.escalated.services;

import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.Attachment;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.AttachmentRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.email.inbound.AttachmentStorage;
import dev.escalated.services.email.inbound.LocalFileAttachmentStorage;
import hostapp.HostApplication;
import jakarta.persistence.EntityManagerFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.hibernate.stat.QueryStatistics;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The retention purge deletes an attachment's file with its row. */
@SpringBootTest(classes = HostApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.mail.host=localhost")
class DataRetentionFilesTest {

    private static final Instant LONG_AGO = Instant.now().minus(Duration.ofDays(6 * 365));

    @Autowired private SettingsService settings;
    @Autowired @Qualifier("escalatedEntityManagerFactory") private EntityManagerFactory factory;
    @Autowired @Qualifier(EscalatedTransactionManagers.ESCALATED) private PlatformTransactionManager transactions;
    @Autowired private TicketService ticketService;
    @Autowired private TicketRepository tickets;
    @Autowired private AttachmentRepository attachments;
    @Autowired private JdbcTemplate jdbc;

    @TempDir Path root;
    @TempDir Path elsewhere;

    @AfterEach
    void never() {
        settings.set("retention_closed_tickets", "never", "data_retention");
        settings.set("retention_attachments", "never", "data_retention");
    }

    private DataRetentionService retention(AttachmentStorage storage) {
        return new DataRetentionService(settings, factory, transactions,
                new StaticListableBeanFactory(storage == null ? Map.of() : Map.of("storage", storage))
                        .getBeanProvider(AttachmentStorage.class));
    }

    private Ticket ticket(boolean expired) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        Ticket ticket = ticketService.create("Files " + unique, "b", "R", "r-" + unique + "@example.com",
                TicketPriority.LOW, null);
        if (expired) {
            ticket.setStatus(TicketStatus.CLOSED);
            ticket.setClosedAt(LONG_AGO);
            ticket = tickets.save(ticket);
        }
        return ticket;
    }

    private Attachment attachment(Ticket ticket, Path file) {
        Attachment attachment = new Attachment();
        attachment.setTicket(ticket);
        attachment.setFileName("a.txt");
        attachment.setFilePath(file.toString());
        return attachments.save(attachment);
    }

    @Test
    void aPurgedTicketTakesItsFilesUnlessAnotherAttachmentUsesThem() throws Exception {
        settings.set("retention_closed_tickets", "5_years", "data_retention");
        Ticket expired = ticket(true);
        Path own = Files.writeString(root.resolve("own.txt"), "x");
        Path shared = Files.writeString(root.resolve("shared.txt"), "x");
        Path foreign = Files.writeString(elsewhere.resolve("foreign.txt"), "x");
        attachment(expired, own);
        attachment(expired, shared);
        attachment(expired, foreign);
        Attachment other = attachment(ticket(false), shared);
        DataRetentionService retention = retention(new LocalFileAttachmentStorage(root));

        retention.purgeExpired(true, Instant.now());
        assertThat(own).exists();

        retention.purgeExpired(false, Instant.now());
        assertThat(tickets.existsById(expired.getId())).isFalse();
        assertThat(own).doesNotExist();
        assertThat(shared).exists();
        assertThat(foreign).exists();
        assertThat(attachments.existsById(other.getId())).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escalated_attachments WHERE file_path IN (?, ?)",
                Integer.class, own.toString(), foreign.toString())).isZero();
    }

    @Test
    void anOldAttachmentTakesItsFile() throws Exception {
        settings.set("retention_attachments", "5_years", "data_retention");
        Ticket ticket = ticket(false);
        Path old = Files.writeString(root.resolve("old.txt"), "x");
        Path fresh = Files.writeString(root.resolve("fresh.txt"), "x");
        Attachment gone = attachment(ticket, old);
        Attachment kept = attachment(ticket, fresh);
        jdbc.update("UPDATE escalated_attachments SET created_at = ? WHERE id = ?", Timestamp.from(LONG_AGO), gone.getId());

        retention(new LocalFileAttachmentStorage(root)).purgeExpired(false, Instant.now());
        assertThat(attachments.existsById(gone.getId())).isFalse();
        assertThat(old).doesNotExist();
        assertThat(attachments.existsById(kept.getId())).isTrue();
        assertThat(fresh).exists();
    }

    @Test
    void aFailedDeleteIsTriedAgainOnTheNextRun() throws Exception {
        settings.set("retention_closed_tickets", "5_years", "data_retention");
        Ticket expired = ticket(true);
        Path file = Files.writeString(root.resolve("stuck.txt"), "x");
        Attachment stuck = attachment(expired, file);

        DataRetentionService.Report failed = retention(new LocalFileAttachmentStorage(root) {
            @Override
            public boolean delete(String path) {
                throw new IllegalStateException("storage is down");
            }
        }).purgeExpired(false, Instant.now());
        assertThat(tickets.existsById(expired.getId())).isFalse();
        assertThat(attachments.existsById(stuck.getId())).isTrue();
        assertThat(failed.attachments()).isZero();

        DataRetentionService.Report retried =
                retention(new LocalFileAttachmentStorage(root)).purgeExpired(false, Instant.now());
        assertThat(retried.attachments()).isPositive();
        assertThat(attachments.existsById(stuck.getId())).isFalse();
        assertThat(file).doesNotExist();
    }

    @Test
    void aRollbackAroundThePurgeDoesNotBringBackRowsWithoutTheirFile() throws Exception {
        settings.set("retention_attachments", "5_years", "data_retention");
        Path file = Files.writeString(root.resolve("rolled-back.txt"), "x");
        Attachment gone = attachment(ticket(false), file);
        jdbc.update("UPDATE escalated_attachments SET created_at = ? WHERE id = ?", Timestamp.from(LONG_AGO), gone.getId());

        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            retention(new LocalFileAttachmentStorage(root)).purgeExpired(false, Instant.now());
            status.setRollbackOnly();
        });
        assertThat(file).doesNotExist();
        assertThat(attachments.existsById(gone.getId())).isFalse();
    }

    @Test
    void aSettingThatIsNeverCommittedDeletesNothing() throws Exception {
        settings.set("retention_attachments", "never", "data_retention");
        Path file = Files.writeString(root.resolve("uncommitted.txt"), "x");
        Attachment old = attachment(ticket(false), file);
        jdbc.update("UPDATE escalated_attachments SET created_at = ? WHERE id = ?", Timestamp.from(LONG_AGO), old.getId());

        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            settings.set("retention_attachments", "5_years", "data_retention");
            retention(new LocalFileAttachmentStorage(root)).purgeExpired(false, Instant.now());
            status.setRollbackOnly();
        });
        assertThat(file).exists();
        assertThat(attachments.existsById(old.getId())).isTrue();
    }

    @Test
    void theSameUploadTwiceGetsTwoPaths() {
        LocalFileAttachmentStorage storage = new LocalFileAttachmentStorage(root);
        Set<String> paths = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            paths.add(storage.put("same.txt", new byte[] {1}, "text/plain"));
        }
        assertThat(paths).hasSize(200).allMatch(path -> path.matches(".*-\\d+-[0-9a-f]{8}-same\\.txt"));
    }

    @Test
    void aLongFilenameStillFitsTheColumnAndKeepsItsExtension() {
        String path = new LocalFileAttachmentStorage(root).put("n".repeat(120) + ".pdf", new byte[] {1}, "application/pdf");
        assertThat(Path.of(path)).exists();
        assertThat(path).hasSizeLessThanOrEqualTo(255).endsWith("n.pdf");
        assertThat(Path.of(path).getFileName().toString().length()).isLessThan(150);
    }

    @Test
    void aLongFilenameInAnotherScriptFitsTheFileSystem() {
        String path = new LocalFileAttachmentStorage(root).put("\u8acb".repeat(90) + ".pdf", new byte[] {1}, "application/pdf");
        assertThat(Path.of(path).getFileName().toString().getBytes(StandardCharsets.UTF_8)).hasSizeLessThan(256);
        assertThat(path).endsWith("\u8acb.pdf");
    }

    @Test
    void withoutAStorageTheRowsGoAtOnce() {
        settings.set("retention_attachments", "5_years", "data_retention");
        Ticket ticket = ticket(false);
        List<Long> old = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            old.add(attachment(ticket, root.resolve("old-" + i)).getId());
            jdbc.update("UPDATE escalated_attachments SET created_at = ? WHERE id = ?", Timestamp.from(LONG_AGO), old.get(i));
        }
        Statistics statistics = factory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        try {
            assertThat(retention(null).purgeExpired(false, Instant.now()).attachments()).isGreaterThanOrEqualTo(3);
            assertThat(statistics.getQueries()).noneMatch(sql -> sql.contains("file_path"));
        } finally {
            statistics.setStatisticsEnabled(enabled);
        }
        assertThat(attachments.findAllById(old)).isEmpty();
    }

    @Test
    void aFailedDeleteIsNotTriedTwiceInOneRun() throws Exception {
        settings.set("retention_closed_tickets", "5_years", "data_retention");
        settings.set("retention_attachments", "5_years", "data_retention");
        Path file = Files.writeString(root.resolve("down.txt"), "x");
        Attachment old = attachment(ticket(true), file);
        jdbc.update("UPDATE escalated_attachments SET created_at = ? WHERE id = ?", Timestamp.from(LONG_AGO), old.getId());

        List<String> tried = new ArrayList<>();
        retention(new LocalFileAttachmentStorage(root) {
            @Override
            public boolean delete(String path) {
                tried.add(path);
                throw new IllegalStateException("storage is down");
            }
        }).purgeExpired(false, Instant.now());
        assertThat(tried).containsOnlyOnce(file.toString());
    }

    @Test
    void aFileThatManyAttachmentsUseIsLookedUpOneRowAtATime() throws Exception {
        settings.set("retention_closed_tickets", "5_years", "data_retention");
        Ticket expired = ticket(true);
        Path file = Files.writeString(root.resolve("many.txt"), "x");
        for (int i = 0; i < 4; i++) {
            attachment(expired, file);
        }
        Statistics statistics = factory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        try {
            retention(new LocalFileAttachmentStorage(root)).purgeExpired(false, Instant.now());
            // The text with the placeholder is only a cached plan; the SQL that ran has the table's name.
            List<QueryStatistics> lookups = Arrays.stream(statistics.getQueries())
                    .filter(sql -> sql.contains("file_path = ") && !sql.contains("{h-domain}")).map(statistics::getQueryStatistics).toList();
            assertThat(lookups).as(Arrays.toString(statistics.getQueries())).isNotEmpty().allMatch(q -> q.getExecutionCount() >= 4
                    && q.getExecutionRowCount() <= q.getExecutionCount());
        } finally {
            statistics.setStatisticsEnabled(enabled);
        }
        assertThat(file).doesNotExist();
    }

    @Test
    void withoutADeletingStorageTheRowsStillGo() throws Exception {
        settings.set("retention_closed_tickets", "5_years", "data_retention");
        Path file = Files.writeString(root.resolve("kept.txt"), "x");
        Attachment first = attachment(ticket(true), file);
        retention(null).purgeExpired(false, Instant.now());
        assertThat(attachments.existsById(first.getId())).isFalse();

        Attachment second = attachment(ticket(true), file);
        retention((filename, content, contentType) -> filename).purgeExpired(false, Instant.now());
        assertThat(attachments.existsById(second.getId())).isFalse();
        assertThat(file).exists();
    }
}
