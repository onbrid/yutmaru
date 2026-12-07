package com.onbrid.yutmaru.storage;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlywayV1MigrationResourceTest {
    private static final Pattern CREATE_TABLE = Pattern.compile("(?is)^CREATE\\s+TABLE\\s+.+$");

    @Test
    void flywayClasspathMigrationMatchesApprovedCreateOnlySql() throws IOException {
        String resourceName = "db/migration/V1__yut_initial_schema.sql";
        byte[] migrationBytes;
        try (var migration = getClass().getClassLoader().getResourceAsStream(resourceName)) {
            assertNotNull(migration, "Flyway migration must be available on the classpath: " + resourceName);
            migrationBytes = migration.readAllBytes();
        }

        byte[] approvedBytes = Files.readAllBytes(Path.of("..", "docs", "V1__yut_initial_schema.sql"));
        assertTrue(Arrays.equals(approvedBytes, migrationBytes),
                "Classpath migration must be byte-identical to the approved SQL");

        String sql = new String(migrationBytes, StandardCharsets.UTF_8);
        assertFalse(sql.isBlank(), "Migration must not be empty");
        for (String statement : sql.split(";")) {
            String executable = statement.replaceAll("(?m)^\\s*--.*$", "").trim();
            if (!executable.isEmpty()) {
                assertTrue(CREATE_TABLE.matcher(executable).matches(),
                        "Only CREATE TABLE statements are allowed; found: " + firstLine(executable));
                assertFalse(executable.matches("(?is).*\\b(DROP|ALTER)\\b.*"),
                        "DROP and ALTER statements are not allowed");
            }
        }
        assertDoesNotThrow(() -> StandardCharsets.UTF_8.newDecoder().decode(
                java.nio.ByteBuffer.wrap(migrationBytes)), "Migration must be valid UTF-8");
    }

    private String firstLine(String statement) {
        return statement.lines().findFirst().orElse("");
    }
}
