package org.openjproxy.extension;

import java.util.Objects;

/**
 * Immutable JDBC-neutral description of a database column.
 * The type code uses the constants in {@link java.sql.Types}.
 */
public final class ColumnDescriptor {
    private final String name;
    private final int jdbcType;
    private final String typeName;
    private final boolean nullable;
    private final int precision;
    private final int scale;

    public ColumnDescriptor(String name, int jdbcType, String typeName, boolean nullable, int precision, int scale) {
        this.name = Objects.requireNonNull(name, "name");
        this.jdbcType = jdbcType;
        this.typeName = typeName;
        this.nullable = nullable;
        this.precision = precision;
        this.scale = scale;
    }

    public String name() {
        return name;
    }

    public int jdbcType() {
        return jdbcType;
    }

    public String typeName() {
        return typeName;
    }

    public boolean nullable() {
        return nullable;
    }

    public int precision() {
        return precision;
    }

    public int scale() {
        return scale;
    }
}
