package org.openjproxy.jdbc.postgres;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

import java.sql.DriverManager;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "enablePostgresTests", matches = "true")
@Timeout(20)
class PostgresResultSetMetadataReuseIntegrationTest {
    @ParameterizedTest
    @CsvFileSource(resources = "/postgres_connection.csv")
    void shouldPreserveTypesAndAliasesAcrossBlocksAndIndependentResults(
            String driver, String url, String user, String password) throws SQLException, ClassNotFoundException {
        Class.forName(driver);
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement();
             var independentStatement = connection.createStatement()) {
            try (var result = statement.executeQuery("SELECT n AS id, "
                    + "CASE WHEN n % 2 = 0 THEN NULL ELSE jsonb_build_object('n', n) END AS payload, "
                    + "decode('00ff', 'hex') AS bytes FROM generate_series(1, 205) AS n");
                 var independent = independentStatement.executeQuery("SELECT 'independent'::text AS payload")) {
                assertTrue(independent.next());
                assertEquals("independent", independent.getString("payload"));
                for (int row = 1; row <= 205; row++) {
                    assertTrue(result.next());
                    assertEquals(row, result.getInt("id"));
                    if (row % 2 == 0) {
                        assertNull(result.getString("payload"));
                        assertTrue(result.wasNull());
                    } else {
                        assertEquals("{\"n\": " + row + "}", result.getString("payload"));
                    }
                    assertArrayEquals(new byte[]{0, (byte) 255}, result.getBytes("bytes"));
                }
                assertFalse(result.next());
                assertFalse(independent.next());
            }
            try (var empty = statement.executeQuery("SELECT NULL::jsonb AS empty_payload WHERE false")) {
                assertFalse(empty.next());
            }
            try (var reused = statement.executeQuery("SELECT 'new shape'::text AS payload")) {
                assertTrue(reused.next());
                assertEquals("new shape", reused.getString("payload"));
                assertFalse(reused.next());
            }
        }
    }
}
