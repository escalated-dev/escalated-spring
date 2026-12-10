package dev.escalated.config;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * V32 adds the MCP server's two columns (docs/mcp.md): the kind of an API token, and the metadata of a
 * reply. Both are nullable, so existing rows keep working unchanged.
 */
class McpMigrationTest {

    @Test
    void bothEnginesHaveTheMigration() {
        for (String vendor : new String[] {"mysql", "postgresql"}) {
            assertThat(new ClassPathResource("db/escalated/" + vendor + "/V32__mcp_tokens_and_reply_source.sql")
                    .exists()).as(vendor).isTrue();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ESCALATED_TEST_URL", matches = "jdbc:(postgresql|mysql):.*")
    void tokensTakeAKindAndRepliesTakeMetadataWhileOldRowsKeepNull() throws Exception {
        ScratchDatabase database = ScratchDatabase.create("mcp");
        try {
            DataSource source = new DriverManagerDataSource(
                    database.url(), ScratchDatabase.username(), ScratchDatabase.password());
            EscalatedMigrations.migrate(source, null);
            JdbcTemplate jdbc = new JdbcTemplate(source);
            jdbc.update("INSERT INTO escalated_api_tokens (name, token_hash) VALUES ('Old', 'hash-old')");
            jdbc.update("INSERT INTO escalated_api_tokens (name, token_hash, kind) VALUES ('MCP: New', 'hash-new', 'mcp')");
            assertThat(jdbc.queryForObject("SELECT kind FROM escalated_api_tokens WHERE name = 'Old'", String.class))
                    .isNull();
            assertThat(jdbc.queryForObject("SELECT kind FROM escalated_api_tokens WHERE name = 'MCP: New'",
                    String.class)).isEqualTo("mcp");
            assertThat(jdbc.queryForObject("SELECT COUNT(metadata) FROM escalated_replies", Integer.class)).isZero();
        } finally {
            database.drop();
        }
    }
}
