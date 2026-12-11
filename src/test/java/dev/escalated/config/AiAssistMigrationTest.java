package dev.escalated.config;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * V31 adds AI assist's two tables (docs/ai-assist.md): the provider connections and the usage log,
 * which keeps ids only, so a row outlives the ticket, connection and agent it names.
 */
class AiAssistMigrationTest {

    @Test
    void bothEnginesHaveTheMigration() {
        for (String vendor : new String[] {"mysql", "postgresql"}) {
            assertThat(new ClassPathResource("db/escalated/" + vendor + "/V31__create_escalated_ai_tables.sql").exists())
                    .as(vendor).isTrue();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ESCALATED_TEST_URL", matches = "jdbc:(postgresql|mysql):.*")
    void theTablesTakeConnectionsAndAUsageLogThatOutlivesThem() throws Exception {
        ScratchDatabase database = ScratchDatabase.create("aiassist");
        try {
            DataSource source = new DriverManagerDataSource(
                    database.url(), ScratchDatabase.username(), ScratchDatabase.password());
            EscalatedMigrations.migrate(source, null);
            JdbcTemplate jdbc = new JdbcTemplate(source);
            jdbc.update("INSERT INTO escalated_ai_connections (name, driver, base_url, api_key, model)"
                    + " VALUES ('Main', 'openai_compatible', 'https://api.openai.com/v1', ?, 'gpt-4o-mini')",
                    "k".repeat(3000));
            Long connection = jdbc.queryForObject("SELECT id FROM escalated_ai_connections", Long.class);
            assertThat(jdbc.queryForObject("SELECT is_active FROM escalated_ai_connections", Boolean.class)).isTrue();
            jdbc.update("INSERT INTO escalated_ai_requests (agent_id, ticket_id, ai_connection_id, feature, status,"
                    + " prompt, response) VALUES (1, 2, ?, 'suggest_reply', 'success', ?, ?)",
                    connection, "p".repeat(60000), "r".repeat(60000));
            jdbc.update("DELETE FROM escalated_ai_connections WHERE id = ?", connection);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escalated_ai_requests", Integer.class)).isEqualTo(1);
        } finally {
            database.drop();
        }
    }
}
