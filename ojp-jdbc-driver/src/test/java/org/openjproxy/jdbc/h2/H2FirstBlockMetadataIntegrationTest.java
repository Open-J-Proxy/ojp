package org.openjproxy.jdbc.h2;

import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

import java.sql.DriverManager;
import java.sql.Types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "enableH2Tests", matches = "true")
class H2FirstBlockMetadataIntegrationTest {
    @ParameterizedTest
    @CsvFileSource(resources = "/h2_metadata_connection.csv")
    void shouldExposeMetadataForPopulatedAndEmptyResults(String driver, String url, String user, String password)
            throws Exception {
        Class.forName(driver);
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            try (var result = statement.executeQuery(
                    "SELECT CAST(12.34 AS DECIMAL(8,2)) AS total, CAST('abc' AS VARCHAR(9)) AS label")) {
                var metadata = result.getMetaData();
                assertEquals(2, metadata.getColumnCount());
                assertEquals("TOTAL", metadata.getColumnLabel(1));
                assertEquals(Types.DECIMAL, metadata.getColumnType(1));
                assertEquals(8, metadata.getPrecision(1));
                assertEquals(2, metadata.getScale(1));
                assertTrue(result.next());
                assertEquals("12.34", result.getString(1));
                assertFalse(result.next());
            }
            try (var result = statement.executeQuery("SELECT CAST(1 AS INTEGER) AS empty_value WHERE 1=0")) {
                assertEquals("EMPTY_VALUE", result.getMetaData().getColumnLabel(1));
                assertEquals(Types.INTEGER, result.getMetaData().getColumnType(1));
                assertFalse(result.next());
            }
        }
    }
}
