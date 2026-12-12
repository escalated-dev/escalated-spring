package dev.escalated.config;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * An install of the last release (0.2.14, migrated to V30) upgrades to the latest migrations with its
 * data intact: V31 (AI assist tables) and V32 (the MCP token kind and reply metadata) run after V30,
 * existing tokens and replies keep NULL in the new columns, and the history validates afterwards.
 */
@EnabledIfEnvironmentVariable(named = "ESCALATED_TEST_URL", matches = "jdbc:(postgresql|mysql):.*")
class UpgradeFromLastReleaseMigrationTest {

    /** The highest migration 0.2.14 shipped. */
    private static final String LAST_RELEASE = "30";

    @Test
    void upgradesAnInstallOfTheLastReleaseWithItsDataIntact() throws Exception {
        ScratchDatabase database = ScratchDatabase.create("upgrade");
        try {
            DataSource source = new DriverManagerDataSource(
                    database.url(), ScratchDatabase.username(), ScratchDatabase.password());
            EscalatedMigrations.migrate(source, null, LAST_RELEASE);
            JdbcTemplate jdbc = new JdbcTemplate(source);
            assertThat(jdbc.queryForObject("SELECT MAX(installed_rank) FROM " + EscalatedMigrations.HISTORY_TABLE
                    + " WHERE version = '" + LAST_RELEASE + "'", Integer.class)).isNotNull();

            jdbc.update("INSERT INTO escalated_api_tokens (name, token_hash, abilities) VALUES ('Old', 'hash-old', '*')");
            jdbc.update("INSERT INTO escalated_tickets (subject, body, ticket_number, requester_name, requester_email)"
                    + " VALUES ('Before the upgrade', 'b', 'ESC-UP', 'R', 'r@example.com')");
            Long ticket = jdbc.queryForObject("SELECT id FROM escalated_tickets WHERE ticket_number = 'ESC-UP'", Long.class);
            jdbc.update("INSERT INTO escalated_replies (ticket_id, body, author_name, author_email)"
                    + " VALUES (?, 'An old reply', 'A', 'a@example.com')", ticket);

            EscalatedMigrations.migrate(source, null);

            assertThat(jdbc.queryForList("SELECT version FROM " + EscalatedMigrations.HISTORY_TABLE
                    + " WHERE version IN ('31', '32') AND success = TRUE ORDER BY installed_rank", String.class))
                    .containsExactly("31", "32");
            assertThat(jdbc.queryForObject("SELECT kind FROM escalated_api_tokens WHERE name = 'Old'", String.class))
                    .isNull();
            assertThat(jdbc.queryForObject("SELECT abilities FROM escalated_api_tokens WHERE name = 'Old'", String.class))
                    .isEqualTo("*");
            assertThat(jdbc.queryForObject("SELECT metadata FROM escalated_replies WHERE ticket_id = ?", String.class,
                    ticket)).isNull();
            assertThat(jdbc.queryForObject("SELECT body FROM escalated_replies WHERE ticket_id = ?", String.class,
                    ticket)).isEqualTo("An old reply");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escalated_ai_connections", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escalated_ai_requests", Integer.class)).isZero();

            String vendor = database.url().startsWith("jdbc:postgresql:") ? "postgresql" : "mysql";
            assertThat(Flyway.configure()
                    .dataSource(source)
                    .locations(EscalatedMigrations.LOCATION + vendor)
                    .table(EscalatedMigrations.HISTORY_TABLE)
                    .load()
                    .validateWithResult()
                    .validationSuccessful).isTrue();

            // Running again is a no-op, as on every restart of the upgraded install.
            EscalatedMigrations.migrate(source, null);
        } finally {
            database.drop();
        }
    }
}
