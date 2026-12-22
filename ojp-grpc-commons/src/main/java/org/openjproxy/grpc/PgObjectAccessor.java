package org.openjproxy.grpc;

import org.openjproxy.grpc.dto.TypedValue;
import org.postgresql.util.PGobject;

/**
 * Reads a PostgreSQL {@code PGobject} with direct calls instead of reflection, so it works in a GraalVM native image.
 * Kept in its own class so the PostgreSQL driver is only loaded when the value really is a {@code PGobject}.
 */
final class PgObjectAccessor {

    private PgObjectAccessor() {
    }

    static TypedValue toTypedValue(Object value) {
        PGobject pgObject = (PGobject) value;
        return TypedValue.ofText(pgObject.getType(), pgObject.getValue());
    }
}
