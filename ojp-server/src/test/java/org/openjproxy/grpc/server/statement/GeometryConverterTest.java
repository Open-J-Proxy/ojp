package org.openjproxy.grpc.server.statement;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GeometryConverterTest {

    private static final byte[] POINT_1_2_SRID_4326 = {
            (byte) 0xE6, 0x10, 0x00, 0x00,
            0x01, 0x01, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xF0, 0x3F,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x40
    };

    @Test
    void shouldBuildMySqlBytesFromEwkt() throws SQLException {
        assertArrayEquals(POINT_1_2_SRID_4326, GeometryConverter.textToMySqlBytes("SRID=4326;POINT(1 2)"));
    }

    @Test
    void shouldReadMySqlBytesBackAsEwkt() throws SQLException {
        assertEquals("SRID=4326;POINT (1 2)", GeometryConverter.mySqlBytesToText(POINT_1_2_SRID_4326));
    }

    @Test
    void shouldUseSridZeroWhenTextHasNoPrefix() throws SQLException {
        byte[] bytes = GeometryConverter.textToMySqlBytes("POINT(1 2)");

        assertEquals("POINT (1 2)", GeometryConverter.mySqlBytesToText(bytes));
    }

    @Test
    void shouldRejectInvalidWkt() {
        assertThrows(SQLException.class, () -> GeometryConverter.textToMySqlBytes("NOT A GEOMETRY"));
    }
}
