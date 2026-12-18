package org.openjproxy.grpc.server.extension;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * Execution-side guard for a metadata-dependent transformation.
 */
public record ExecutionSchemaConstraint(String catalog, String schema) {
    public void verify(Connection connection, boolean replica) throws SQLException {
        if (replica) {
            throw new MismatchException("Metadata-dependent SQL cannot execute on a read replica");
        }
        String actualCatalog;
        String actualSchema;
        try {
            actualCatalog = connection.getCatalog();
            actualSchema = connection.getSchema();
        } catch (SQLException | AbstractMethodError failure) {
            throw new MismatchException("Unable to verify execution catalog and schema", failure);
        }
        if (!Objects.equals(catalog, actualCatalog) || !Objects.equals(schema, actualSchema)) {
            throw new MismatchException("Execution catalog or schema differs from SQL metadata");
        }
    }

    public static final class MismatchException extends SQLException {
        private MismatchException(String message) {
            super(message, "0A000");
        }

        private MismatchException(String message, Throwable cause) {
            super(message, "0A000", cause);
        }
    }
}
