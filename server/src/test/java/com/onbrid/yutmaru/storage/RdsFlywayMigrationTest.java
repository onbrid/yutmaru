package com.onbrid.yutmaru.storage;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "rds.integration", matches = "true")
class RdsFlywayMigrationTest {
    private static final int EXPECTED_APPLICATION_TABLES = 19;
    private static final int EXPECTED_PRIMARY_KEYS = 19;
    private static final int EXPECTED_FOREIGN_KEYS = 26;
    private static final int EXPECTED_CHECK_CONSTRAINTS = 26;
    private static final String[][] EXPECTED_EXPLICIT_INDEXES = {
            {"room", "uq_room_code"}, {"room", "ix_room_list"},
            {"room_member", "uq_room_user"}, {"room_member", "uq_room_seat"}, {"room_member", "uq_team_member"},
            {"room_device", "uq_member_device"}, {"room_device", "ix_device_expiry"},
            {"game_match", "uq_room_round"}, {"game_match", "ix_empty"}, {"game_match", "ix_public_record"},
            {"match_team", "uq_rank"}, {"match_player", "uq_match_seat"}, {"match_player", "ix_my_games"},
            {"match_piece", "ix_board"}, {"match_command", "uq_command_version"},
            {"match_event", "ix_turn"}, {"match_event", "ix_highlight"},
            {"room_request", "ix_request_list"}, {"match_queue", "ix_queue_order"},
            {"tv_pair", "uq_tv_code"}, {"tv_pair", "uq_tv_qr"}, {"tv_pair", "uq_tv_session"},
            {"tv_pair", "ix_pair_expiry"}
    };
    private static boolean migrationRequired;
    private static DataSource dataSource;
    private static String schema;

    @BeforeAll
    static void verifySafeEmptySchemaPreconditions() throws SQLException {
        String environment = System.getenv("YUTMARU_DB_ENV");
        boolean sharedProductionRunner = "SHARED_PRODUCTION".equals(environment)
                && "migrate-shared-rds.ps1".equals(System.getenv("YUTMARU_SHARED_PRODUCTION_RUNNER"));
        if (!sharedProductionRunner) {
            throw new IllegalStateException("Shared RDS integration requires the explicit migrate-shared-rds.ps1 runner");
        }
        String url = requiredEnvironment("YUTMARU_DB_URL");
        String username = requiredEnvironment("YUTMARU_DB_USERNAME");
        String password = requiredEnvironment("YUTMARU_DB_PASSWORD");
        url = withTlsDisabled(url);

        Properties connectionProperties = new Properties();
        connectionProperties.setProperty("user", username);
        connectionProperties.setProperty("password", password);

        try (Connection connection = DriverManager.getConnection(url, connectionProperties)) {
            assertTrue(connection.isValid(5), "JDBC connection must be valid before migration");
            schema = connection.getCatalog();
            assertNotNull(schema, "JDBC URL must select a schema");
            assertFalse(schema.isBlank(), "JDBC URL must select a non-blank schema");
            int visibleObjects = visibleTableObjectCount(connection, schema);
            if (visibleObjects == 0) {
                migrationRequired = true;
            } else {
                assertEquals(EXPECTED_APPLICATION_TABLES + 1, visibleObjects,
                        "Non-empty schema must contain only the 19 V1 application tables and Flyway history");
                assertEquals(EXPECTED_APPLICATION_TABLES,
                        scalarInt(connection, "SELECT COUNT(*) FROM information_schema.TABLES " +
                                "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE' " +
                                "AND TABLE_NAME <> 'flyway_schema_history'"),
                        "Existing V1 schema must contain all application tables");
                assertEquals(1,
                        scalarInt(connection, "SELECT COUNT(*) FROM information_schema.TABLES " +
                                "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'flyway_schema_history'"),
                        "Existing schema must have Flyway history before verification-only rerun");
                migrationRequired = false;
            }
        }

        dataSource = new org.mariadb.jdbc.MariaDbDataSource();
        ((org.mariadb.jdbc.MariaDbDataSource) dataSource).setUrl(url);
        ((org.mariadb.jdbc.MariaDbDataSource) dataSource).setUser(username);
        ((org.mariadb.jdbc.MariaDbDataSource) dataSource).setPassword(password);
    }

    @Test
    void appliesV1OnceAndIsIdempotentOnTheConfirmedEmptySchema() throws SQLException {
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .target("1")
                .defaultSchema(schema)
                .schemas(schema)
                .load();

        flyway.validate();
        assertEquals(migrationRequired ? 1 : 0, flyway.migrate().migrationsExecuted,
                migrationRequired ? "First migrate call must apply V1 only" : "Existing V1 schema must be verified without applying a migration");

        MigrationInfo v1 = flyway.info().all().length == 0 ? null :
                java.util.Arrays.stream(flyway.info().all())
                        .filter(info -> "1".equals(info.getVersion() == null ? null : info.getVersion().getVersion()))
                        .findFirst().orElse(null);
        assertNotNull(v1, "Flyway history must contain V1");
        assertEquals(MigrationState.SUCCESS, v1.getState(), "V1 must be successful");
        MigrationInfo v2 = java.util.Arrays.stream(flyway.info().all())
                .filter(info -> "2".equals(info.getVersion() == null ? null : info.getVersion().getVersion()))
                .findFirst().orElse(null);
        assertNotNull(v2, "V2 must remain visible to Flyway as a pending migration");
        assertEquals(MigrationState.PENDING, v2.getState(), "The C05 runner must leave V2 unapplied");

        try (Connection connection = dataSource.getConnection()) {
            assertEquals(EXPECTED_APPLICATION_TABLES,
                    scalarInt(connection, "SELECT COUNT(*) FROM information_schema.TABLES " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE' " +
                            "AND TABLE_NAME <> 'flyway_schema_history'"),
                    "V1 must create the expected number of application tables");
            assertEquals(0, scalarInt(connection, "SELECT COUNT(*) FROM information_schema.TABLES " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE' " +
                            "AND TABLE_NAME <> 'flyway_schema_history' AND ENGINE <> 'InnoDB'"),
                    "Every application table must use InnoDB");
            assertEquals(EXPECTED_PRIMARY_KEYS,
                    scalarInt(connection, "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS " +
                            "WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history' " +
                            "AND CONSTRAINT_TYPE = 'PRIMARY KEY'"),
                    "Every application table must have its declared primary key");
            assertEquals(EXPECTED_FOREIGN_KEYS,
                    scalarInt(connection, "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS " +
                            "WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history' " +
                            "AND CONSTRAINT_TYPE = 'FOREIGN KEY'"),
                    "Every declared foreign key must be present");
            assertEquals(EXPECTED_CHECK_CONSTRAINTS,
                    scalarInt(connection, "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS " +
                            "WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history' " +
                            "AND CONSTRAINT_TYPE = 'CHECK'"),
                    "Every declared check constraint must be present");
            assertEquals(0, scalarInt(connection, "SELECT COUNT(*) FROM information_schema.TABLES " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'app_session'"),
                    "The V1-only C05 runner must not create the V2 app_session table");
            for (String[] expectedIndex : EXPECTED_EXPLICIT_INDEXES) {
                assertTrue(indexExists(connection, expectedIndex[0], expectedIndex[1]),
                        "Missing declared index " + expectedIndex[0] + "." + expectedIndex[1]);
            }
        }

        assertEquals(0, flyway.migrate().migrationsExecuted,
                "Second migrate call must execute no migrations");
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Required environment variable is missing: " + name);
        }
        return value;
    }

    private static String withTlsDisabled(String url) {
        if (!url.startsWith("jdbc:mariadb://")) {
            throw new IllegalArgumentException("YUTMARU_DB_URL must use the MariaDB JDBC scheme");
        }
        java.util.regex.Matcher existingMode = java.util.regex.Pattern
                .compile("([?&])sslMode=[^&]*", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(url);
        if (existingMode.find()) {
            return existingMode.replaceFirst("$1sslMode=disable");
        }
        String separator = url.contains("?") ? "&" : "?";
        return url + separator + "sslMode=disable";
    }

    private static int visibleTableObjectCount(Connection connection, String selectedSchema) throws SQLException {
        String sql = "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = ?";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, selectedSchema);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    private static boolean indexExists(Connection connection, String table, String index) throws SQLException {
        String sql = "SELECT COUNT(*) FROM information_schema.STATISTICS " +
                "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, table);
            statement.setString(2, index);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getInt(1) > 0;
            }
        }
    }
    private static int scalarInt(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }
}
