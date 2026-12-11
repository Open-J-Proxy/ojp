package org.openjproxy.extension;

import java.util.List;

/**
 * Immutable metadata snapshot for one datasource, catalog and schema.
 * Catalog or schema may be null when the JDBC driver does not use it.
 */
public final class SchemaDescriptor {
    private final String catalog;
    private final String schema;
    private final List<TableDescriptor> tables;

    public SchemaDescriptor(String catalog, String schema, List<TableDescriptor> tables) {
        this.catalog = catalog;
        this.schema = schema;
        this.tables = List.copyOf(tables);
    }

    public String catalog() {
        return catalog;
    }

    public String schema() {
        return schema;
    }

    public List<TableDescriptor> tables() {
        return tables;
    }
}
