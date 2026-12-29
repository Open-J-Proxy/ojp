package org.openjproxy.jdbc.h2;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class H2ReleaseGateIntegrationTest {

    @ParameterizedTest
    @CsvFileSource(resources = "/release_h2_gate_connection.csv")
    void shouldRunL1CrudAgainstRealH2Server(String url, String username, String password) throws Exception {
        assumeTrue(Boolean.parseBoolean(System.getProperty("enableH2Tests", "false")),
                "H2 integration tests are disabled");
        assertTrue(url.startsWith("jdbc:ojp[localhost:1059]_h2:mem:"),
                "The release smoke fixture must use the OJP JDBC driver and an in-memory H2 database.");
        String table = "ojp_jdbc_release_l1_" + UUID.randomUUID().toString().replace("-", "");

        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            assertEquals("H2", connection.getMetaData().getDatabaseProductName());
            try (Statement statement = connection.createStatement()) {
                assertEquals(0, statement.executeUpdate(
                        "CREATE TABLE " + table + " (id INT PRIMARY KEY, name VARCHAR(100) NOT NULL)"));
            }
            try {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO " + table + " (id, name) VALUES (?, ?)")) {
                    insert.setInt(1, 1);
                    insert.setString(2, "before");
                    assertEquals(1, insert.executeUpdate());
                }
                assertRow(connection, table, "before");

                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE " + table + " SET name = ? WHERE id = ?")) {
                    update.setString(1, "after");
                    update.setInt(2, 1);
                    assertEquals(1, update.executeUpdate());
                }
                assertRow(connection, table, "after");

                try (Statement statement = connection.createStatement()) {
                    assertEquals(1, statement.executeUpdate("DELETE FROM " + table + " WHERE id = 1"));
                    try (ResultSet empty = statement.executeQuery(
                            "SELECT id, name FROM " + table + " WHERE id = 1")) {
                        assertTrue(!empty.next(), "Deleting the row should leave an empty result.");
                        assertEquals(2, empty.getMetaData().getColumnCount());
                    }
                }
            } finally {
                try (Statement statement = connection.createStatement()) {
                    statement.executeUpdate("DROP TABLE IF EXISTS " + table);
                }
            }
        }
    }

    private static void assertRow(Connection connection, String table, String expectedName) throws Exception {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT id, name FROM " + table + " WHERE id = ?")) {
            query.setInt(1, 1);
            try (ResultSet result = query.executeQuery()) {
                assertTrue(result.next(), "Expected the inserted H2 row.");
                assertEquals(1, result.getInt(1));
                assertEquals(expectedName, result.getString(2));
                assertTrue(!result.next(), "Expected exactly one H2 row.");
            }
        }
    }
}
