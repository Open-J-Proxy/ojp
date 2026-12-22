package org.openjproxy.grpc.server.statement;

import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.io.ByteOrderValues;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.io.WKTReader;
import org.locationtech.jts.io.WKTWriter;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Locale;

/**
 * Converts spatial values between text (WKT, optionally with an "SRID=n;" prefix) and the binary formats
 * that MySQL/MariaDB and SQL Server expect when a geometry is bound as bytes.
 */
public final class GeometryConverter {

    private static final String SRID_PREFIX = "SRID=";
    private static final int MYSQL_SRID_BYTES = 4;
    private static final String SQLSERVER_GEOMETRY = "com.microsoft.sqlserver.jdbc.Geometry";
    private static final String SQLSERVER_GEOGRAPHY = "com.microsoft.sqlserver.jdbc.Geography";

    private GeometryConverter() {
    }

    /** MySQL/MariaDB internal format: 4-byte little-endian SRID followed by little-endian WKB. */
    public static byte[] textToMySqlBytes(String text) throws SQLException {
        Parsed parsed = parse(text);
        byte[] wkb = new WKBWriter(2, ByteOrderValues.LITTLE_ENDIAN, false).write(parsed.geometry);
        return ByteBuffer.allocate(MYSQL_SRID_BYTES + wkb.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(parsed.srid).put(wkb).array();
    }

    public static String mySqlBytesToText(byte[] bytes) throws SQLException {
        if (bytes == null || bytes.length <= MYSQL_SRID_BYTES) {
            return null;
        }
        int srid = ByteBuffer.wrap(bytes, 0, MYSQL_SRID_BYTES).order(ByteOrder.LITTLE_ENDIAN).getInt();
        try {
            Geometry geometry = new WKBReader().read(Arrays.copyOfRange(bytes, MYSQL_SRID_BYTES, bytes.length));
            return format(srid, geometry);
        } catch (ParseException e) {
            throw new SQLException("Invalid MySQL geometry value", e);
        }
    }

    /** SQL Server CLR serialization, produced by the vendor class that is loaded from the JDBC driver. */
    public static byte[] textToSqlServerBytes(String text, boolean geography, ClassLoader driverLoader)
            throws SQLException {
        Parsed parsed = parse(text);
        String wkt = new WKTWriter().write(parsed.geometry);
        int srid = parsed.srid != 0 ? parsed.srid : (geography ? 4326 : 0);
        try {
            Class<?> type = Class.forName(geography ? SQLSERVER_GEOGRAPHY : SQLSERVER_GEOMETRY, true, driverLoader);
            Object value = type.getMethod("STGeomFromText", String.class, int.class).invoke(null, wkt, srid);
            return (byte[]) type.getMethod("serialize").invoke(value);
        } catch (ReflectiveOperationException e) {
            throw new SQLException("Unable to serialize SQL Server spatial value", e);
        }
    }

    public static String sqlServerBytesToText(byte[] bytes, boolean geography, ClassLoader driverLoader)
            throws SQLException {
        if (bytes == null) {
            return null;
        }
        try {
            Class<?> type = Class.forName(geography ? SQLSERVER_GEOGRAPHY : SQLSERVER_GEOMETRY, true, driverLoader);
            Object value = type.getMethod("deserialize", byte[].class).invoke(null, (Object) bytes);
            int srid = (Integer) type.getMethod("getSrid").invoke(value);
            Geometry geometry = new WKTReader().read(value.toString());
            return format(srid, geometry);
        } catch (ReflectiveOperationException | ParseException e) {
            throw new SQLException("Unable to read SQL Server spatial value", e);
        }
    }

    /** PostGIS returns hex-encoded EWKB; converted to the same EWKT format used by the other databases. */
    public static String postgisHexToText(String hex) throws SQLException {
        try {
            Geometry geometry = new WKBReader().read(WKBReader.hexToBytes(hex));
            return format(geometry.getSRID(), geometry);
        } catch (ParseException e) {
            throw new SQLException("Invalid PostGIS geometry value", e);
        }
    }

    private static String format(int srid, Geometry geometry) {
        String wkt = new WKTWriter().write(geometry);
        return srid == 0 ? wkt : SRID_PREFIX + srid + ";" + wkt;
    }

    private static Parsed parse(String text) throws SQLException {
        String body = text.trim();
        int srid = 0;
        if (body.toUpperCase(Locale.ROOT).startsWith(SRID_PREFIX)) {
            int separator = body.indexOf(';');
            if (separator < 0) {
                throw new SQLException("Invalid EWKT, missing ';' after SRID");
            }
            srid = Integer.parseInt(body.substring(SRID_PREFIX.length(), separator).trim());
            body = body.substring(separator + 1);
        }
        try {
            Geometry geometry = new WKTReader(new GeometryFactory(new PrecisionModel(), srid)).read(body);
            return new Parsed(geometry, srid);
        } catch (ParseException e) {
            throw new SQLException("Invalid WKT geometry: " + e.getMessage(), e);
        }
    }

    private record Parsed(Geometry geometry, int srid) {
    }
}
