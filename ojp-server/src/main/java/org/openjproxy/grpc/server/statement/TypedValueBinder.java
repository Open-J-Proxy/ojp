package org.openjproxy.grpc.server.statement;

import org.openjproxy.grpc.dto.TypedValue;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Locale;

/**
 * Rebuilds database-specific parameter values received as an explicit (type name, payload) envelope
 * and binds them with the mechanism each database driver understands.
 */
final class TypedValueBinder {

    private static final String PGOBJECT_CLASS_NAME = "org.postgresql.util.PGobject";

    private TypedValueBinder() {
    }

    static void bind(PreparedStatement ps, int idx, TypedValue typed) throws SQLException {
        String product = ps.getConnection().getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
        if (product.contains("postgres") || product.contains("cockroach")) {
            bindPostgres(ps, idx, typed);
        } else if (typed.getData() != null) {
            ps.setBytes(idx, typed.getData());
        } else if (typed.getText() == null) {
            ps.setNull(idx, typed.getSqlType() != 0 ? typed.getSqlType() : java.sql.Types.NULL);
        } else if (product.startsWith("h2") && isJson(typed)) {
            // H2 parses JSON only when it is sent as bytes; a String would be stored as a JSON string scalar
            ps.setBytes(idx, typed.getText().getBytes(StandardCharsets.UTF_8));
        } else if ("decfloat".equalsIgnoreCase(typed.getTypeName())) {
            // DB2 does not convert decimal text sent as a String into DECFLOAT reliably
            ps.setBigDecimal(idx, new java.math.BigDecimal(typed.getText().trim()));
        } else if (isVector(typed) && product.contains("mysql")) {
            ps.setBytes(idx, vectorToBytes(typed.getText()));
        } else if (isSpatial(typed) && (product.contains("mysql") || product.contains("mariadb"))) {
            ps.setBytes(idx, GeometryConverter.textToMySqlBytes(typed.getText()));
        } else if (isSpatial(typed) && (product.contains("microsoft") || product.contains("sql server"))) {
            boolean geography = "geography".equalsIgnoreCase(typed.getTypeName());
            ps.setBytes(idx, GeometryConverter.textToSqlServerBytes(typed.getText(), geography, driverLoader(ps)));
        } else if (isXml(typed) && product.contains("oracle")) {
            // Oracle's createSQLXML needs xdb.jar, which is not shipped with the driver; a CLOB converts to XMLTYPE
            ps.setCharacterStream(idx, new java.io.StringReader(typed.getText()), typed.getText().length());
        } else if (isXml(typed) && supportsSqlXml(product)) {
            bindXml(ps, idx, typed.getText());
        } else if (typed.getSqlType() != 0) {
            ps.setObject(idx, typed.getText(), typed.getSqlType());
        } else {
            ps.setString(idx, typed.getText());
        }
    }

    private static boolean isJson(TypedValue typed) {
        return "json".equalsIgnoreCase(typed.getTypeName()) || "jsonb".equalsIgnoreCase(typed.getTypeName());
    }

    private static boolean isVector(TypedValue typed) {
        return "vector".equalsIgnoreCase(typed.getTypeName());
    }

    // MySQL VECTOR columns only accept the binary form: little-endian float32 values
    static byte[] vectorToBytes(String text) {
        String body = text.trim();
        if (body.startsWith("[") && body.endsWith("]")) {
            body = body.substring(1, body.length() - 1);
        }
        String[] parts = body.isBlank() ? new String[0] : body.split(",");
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(parts.length * Float.BYTES)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (String part : parts) {
            buffer.putFloat(Float.parseFloat(part.trim()));
        }
        return buffer.array();
    }

    private static boolean isSpatial(TypedValue typed) {
        return "geometry".equalsIgnoreCase(typed.getTypeName()) || "geography".equalsIgnoreCase(typed.getTypeName());
    }

    private static ClassLoader driverLoader(PreparedStatement ps) {
        try {
            return ps.unwrap(PreparedStatement.class).getClass().getClassLoader();
        } catch (SQLException e) {
            return ps.getClass().getClassLoader();
        }
    }

    private static boolean isXml(TypedValue typed) {
        return "xml".equalsIgnoreCase(typed.getTypeName()) || "xmltype".equalsIgnoreCase(typed.getTypeName());
    }

    // XML columns of these engines need a SQLXML (SQL Server xml, DB2 XML); MySQL/MariaDB/H2 take text
    private static boolean supportsSqlXml(String product) {
        return product.contains("microsoft") || product.contains("sql server") || product.contains("db2");
    }

    private static void bindXml(PreparedStatement ps, int idx, String text) throws SQLException {
        java.sql.SQLXML xml = ps.getConnection().createSQLXML();
        xml.setString(text);
        ps.setSQLXML(idx, xml);
    }

    private static void bindPostgres(PreparedStatement ps, int idx, TypedValue typed) throws SQLException {
        if (typed.getData() != null) {
            ps.setBytes(idx, typed.getData());
            return;
        }
        try {
            Class<?> pgObjectClass = loadPgObjectClass(ps);
            Object pgObject = pgObjectClass.getDeclaredConstructor().newInstance();
            pgObjectClass.getMethod("setType", String.class).invoke(pgObject, typed.getTypeName());
            pgObjectClass.getMethod("setValue", String.class).invoke(pgObject, typed.getText());
            ps.setObject(idx, pgObject);
        } catch (ReflectiveOperationException e) {
            throw new SQLException("Unable to reconstruct PostgreSQL value of type " + typed.getTypeName(), e);
        }
    }

    private static Class<?> loadPgObjectClass(PreparedStatement ps) throws ClassNotFoundException {
        ClassLoader[] candidates = {
                ps.getClass().getClassLoader(),
                Thread.currentThread().getContextClassLoader(),
                TypedValueBinder.class.getClassLoader()
        };
        for (ClassLoader classLoader : candidates) {
            if (classLoader == null) {
                continue;
            }
            try {
                return Class.forName(PGOBJECT_CLASS_NAME, true, classLoader);
            } catch (ClassNotFoundException ignored) {
                // Drivers in ojp-libs/ are usually visible only through the vendor class loader
            }
        }
        throw new ClassNotFoundException(PGOBJECT_CLASS_NAME);
    }
}
