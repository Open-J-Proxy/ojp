package org.openjproxy.extension;

import java.util.List;
import java.util.Objects;

/**
 * Immutable table metadata including its catalog and schema.
 */
public final class TableDescriptor {
    private final String catalog;
    private final String schema;
    private final String name;
    private final List<ColumnDescriptor> columns;

    public TableDescriptor(String catalog, String schema, String name, List<ColumnDescriptor> columns) {
        this.catalog = catalog;
        this.schema = schema;
        this.name = Objects.requireNonNull(name, "name");
        this.columns = List.copyOf(columns);
    }

    public String catalog() {
        return catalog;
    }

    public String schema() {
        return schema;
    }

    public String name() {
        return name;
    }

    public List<ColumnDescriptor> columns() {
        return columns;
    }
}
