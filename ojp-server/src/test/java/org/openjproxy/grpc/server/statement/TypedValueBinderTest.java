package org.openjproxy.grpc.server.statement;

import org.junit.jupiter.api.Test;
import org.openjproxy.grpc.dto.TypedValue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TypedValueBinderTest {

    private PreparedStatement psFor(String product, SQLXML xml) throws SQLException {
        PreparedStatement ps = mock(PreparedStatement.class);
        Connection conn = mock(Connection.class);
        DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(ps.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn(product);
        when(conn.createSQLXML()).thenReturn(xml);
        return ps;
    }

    @Test
    void shouldBindDecfloatAsBigDecimal() throws SQLException {
        PreparedStatement ps = psFor("DB2/NT64", mock(SQLXML.class));

        TypedValueBinder.bind(ps, 1, TypedValue.ofText("decfloat", "12345.678"));

        verify(ps).setBigDecimal(1, new java.math.BigDecimal("12345.678"));
    }

    @Test
    void shouldBindVectorAsLittleEndianFloatsOnMysql() throws SQLException {
        PreparedStatement ps = psFor("MySQL", mock(SQLXML.class));

        TypedValueBinder.bind(ps, 1, TypedValue.ofText("vector", "[1,2]"));

        verify(ps).setBytes(1, new byte[] {0, 0, (byte) 0x80, 0x3f, 0, 0, 0, 0x40});
    }

    @Test
    void shouldBindXmlAsSqlXmlOnSqlServerAndDb2() throws SQLException {
        for (String product : new String[] {"Microsoft SQL Server", "DB2/NT64"}) {
            SQLXML xml = mock(SQLXML.class);
            PreparedStatement ps = psFor(product, xml);

            TypedValueBinder.bind(ps, 1, TypedValue.ofText("xml", "<a/>"));

            verify(xml).setString("<a/>");
            verify(ps).setSQLXML(1, xml);
            verify(ps, never()).setString(anyInt(), any());
        }
    }

    @Test
    void shouldBindXmlAsCharacterStreamOnOracle() throws SQLException {
        PreparedStatement ps = psFor("Oracle", mock(SQLXML.class));

        TypedValueBinder.bind(ps, 1, TypedValue.ofText("xml", "<a/>"));

        verify(ps).setCharacterStream(org.mockito.ArgumentMatchers.eq(1), any(java.io.Reader.class), org.mockito.ArgumentMatchers.eq(4));
        verify(ps, never()).setSQLXML(anyInt(), any());
    }

    @Test
    void shouldBindXmlAsStringOnMysql() throws SQLException {
        PreparedStatement ps = psFor("MySQL", mock(SQLXML.class));

        TypedValueBinder.bind(ps, 1, TypedValue.ofText("xml", "<a/>"));

        verify(ps).setString(1, "<a/>");
    }

    @Test
    void shouldBindJsonAsBytesOnH2() throws SQLException {
        PreparedStatement ps = psFor("H2", null);

        TypedValueBinder.bind(ps, 1, TypedValue.ofText("json", "{\"a\":1}"));

        verify(ps).setBytes(1, "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void shouldUseExplicitSqlTypeWhenProvided() throws SQLException {
        PreparedStatement ps = psFor("Oracle", null);
        TypedValue typed = TypedValue.builder().typeName("interval").text("2 03:00:00").sqlType(Types.OTHER).build();

        TypedValueBinder.bind(ps, 1, typed);

        verify(ps).setObject(1, "2 03:00:00", Types.OTHER);
    }

    @Test
    void shouldBindBinaryPayloadAsBytes() throws SQLException {
        PreparedStatement ps = psFor("MySQL", null);
        byte[] wkb = {1, 2, 3};

        TypedValueBinder.bind(ps, 1, TypedValue.builder().typeName("geometry").data(wkb).build());

        org.mockito.ArgumentCaptor<byte[]> captor = org.mockito.ArgumentCaptor.forClass(byte[].class);
        verify(ps).setBytes(org.mockito.ArgumentMatchers.eq(1), captor.capture());
        assertArrayEquals(wkb, captor.getValue());
    }
}
