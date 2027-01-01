package org.openjproxy.extension;

/**
 * Default JDBC catalog and schema observed on a core-owned connection.
 * Either value may be null for drivers that use only one; both cannot be null.
 */
public final class SchemaIdentity {
    private final String catalog;
    private final String schema;

    public SchemaIdentity(String catalog, String schema) {
        if (catalog == null && schema == null) {
            throw new IllegalArgumentException("Catalog and schema cannot both be null");
        }
        this.catalog = catalog;
        this.schema = schema;
    }

    public String catalog() {
        return catalog;
    }

    public String schema() {
        return schema;
    }
}
