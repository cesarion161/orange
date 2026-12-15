package com.ai.orange.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** V31 drops the decisions the judge's acked answers left behind, and only those. */
@Testcontainers
class JudgeAnswersMigrationIT {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
                    .withDatabaseName("orange").withUsername("orange").withPassword("secret");

    @Test
    void migrationDropsJudgeDecisionsOnly() throws Exception {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").target("30").load().migrate();

        UUID project = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        UUID judge = UUID.randomUUID();
        UUID trial = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement st = c.createStatement()) {
            st.execute("INSERT INTO projects (id, name) VALUES ('" + project + "', 'p')");
            st.execute("INSERT INTO sessions (id, project_id, harness, external_id) VALUES ('" + session
                    + "', '" + project + "', 'claude-code', 's1')");
            insert(st, judge, project, session, "orange");
            insert(st, trial, project, null, "orange");
            insert(st, user, project, session, "user");
        }

        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load().migrate();

        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement st = c.createStatement()) {
            assertThat(status(st, judge)).isEqualTo("dropped");
            assertThat(status(st, trial)).isEqualTo("active");
            assertThat(status(st, user)).isEqualTo("active");
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM space_items")) {
                rs.next();
                assertThat(rs.getInt(1)).as("nothing is deleted").isEqualTo(3);
            }
        }
    }

    private static void insert(Statement st, UUID id, UUID project, UUID session, String author) throws Exception {
        st.execute("INSERT INTO space_items (id, project_id, session_id, kind, body, status, author_kind) VALUES ('"
                + id + "', '" + project + "', " + (session == null ? "NULL" : "'" + session + "'")
                + ", 'decision', '{\"text\":\"x\"}', 'active', '" + author + "')");
    }

    private static String status(Statement st, UUID id) throws Exception {
        try (ResultSet rs = st.executeQuery("SELECT status FROM space_items WHERE id = '" + id + "'")) {
            rs.next();
            return rs.getString(1);
        }
    }
}
