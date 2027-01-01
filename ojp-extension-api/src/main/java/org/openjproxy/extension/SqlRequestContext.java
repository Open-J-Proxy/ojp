package org.openjproxy.extension;

import java.sql.SQLException;
import java.util.Optional;

/**
 * SQL and its existing bindings form one logical execution unit.
 */
public interface SqlRequestContext extends RequestContext {
    String databaseType();

    String originalSql();

    String effectiveSql();

    boolean hasParameters();

    /**
     * Whether this request can accept a rewrite without changing existing bindings,
     * batch contents or a prepared statement identity. Implementations may also
     * conservatively reject SQL containing parameter-marker characters or requests
     * that create a tracked statement.
     */
    boolean canReplaceSql();

    /**
     * Reads the default catalog and schema through a separate core-owned connection.
     * Empty means the identity is unavailable. It may differ from the eventual
     * execution connection; use {@link #requireMatchingExecutionSchema} before
     * executing a metadata-dependent transformation. This method is valid only
     * before proceeding, on the request thread.
     */
    default Optional<SchemaIdentity> defaultSchemaIdentity() throws SQLException {
        return Optional.empty();
    }

    /**
     * Loads a metadata snapshot through core-owned resources. Null catalog or
     * schema selects the connection default. Empty means metadata is unavailable
     * for this request; database failures are reported as SQL exceptions.
     * This method is valid only before proceeding, on the request thread.
     */
    Optional<SchemaDescriptor> schemaMetadata(String catalog, String schema) throws SQLException;

    /**
     * Requires execution on the primary datasource with the same default catalog
     * and schema as the supplied metadata. Core rejects the request before SQL
     * execution if it cannot establish that match. Either value may be null,
     * but not both. Call before proceeding.
     */
    void requireMatchingExecutionSchema(String catalog, String schema);

    /**
     * Requests a transformation. Core may reject transformations that cannot
     * preserve existing parameter bindings or prepared statement identity,
     * including replacements containing parameter-marker characters.
     */
    void replaceSql(String sql);
}
