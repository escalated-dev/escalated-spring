package dev.escalated.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V35 indexes attachments by file, for the data retention purge. */
class AttachmentFilePathIndexMigrationTest {

    @Test
    void bothEnginesHaveTheMigration() {
        for (String vendor : new String[] {"mysql", "postgresql"}) {
            assertThat(new ClassPathResource("db/escalated/" + vendor + "/V35__index_attachment_file_path.sql")
                    .exists()).as(vendor).isTrue();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ESCALATED_TEST_URL", matches = "jdbc:(postgresql|mysql):.*")
    void theFilePathIsIndexed() throws Exception {
        ScratchDatabase database = ScratchDatabase.create("file_path");
        try {
            DriverManagerDataSource source = new DriverManagerDataSource(
                    database.url(), ScratchDatabase.username(), ScratchDatabase.password());
            EscalatedMigrations.migrate(source, null);
            List<String> columns = new ArrayList<>();
            try (Connection connection = source.getConnection();
                    ResultSet indexes = connection.getMetaData().getIndexInfo(
                            connection.getCatalog(), null, "escalated_attachments", false, true)) {
                while (indexes.next()) {
                    columns.add(indexes.getString("COLUMN_NAME"));
                }
            }
            assertThat(columns).contains("file_path");
        } finally {
            database.drop();
        }
    }
}
