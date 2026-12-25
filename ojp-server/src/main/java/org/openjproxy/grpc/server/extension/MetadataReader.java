package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.StatementRequest;
import io.grpc.Context;
import org.openjproxy.extension.ColumnDescriptor;
import org.openjproxy.extension.SchemaDescriptor;
import org.openjproxy.extension.SchemaIdentity;
import org.openjproxy.extension.TableDescriptor;
import org.openjproxy.grpc.server.AdmissionControlManager;
import org.openjproxy.grpc.server.action.ActionContext;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Loads metadata on a separate, core-owned connection and admission permit.
 */
final class MetadataReader {
    private final ActionContext context;
    private final StatementRequest request;
    private final Context cancellation;

    MetadataReader(ActionContext context, StatementRequest request, Context cancellation) {
        this.context = context;
        this.request = request;
        this.cancellation = cancellation;
    }

    Optional<SchemaDescriptor> load(String catalog, String schema) throws SQLException {
        return withConnection(connection -> loadFromConnection(connection, catalog, schema));
    }

    Optional<SchemaIdentity> defaultIdentity() throws SQLException {
        return withConnection(connection -> {
            String catalog = connection.getCatalog();
            String schema = connection.getSchema();
            checkCancellation();
            return catalog == null && schema == null ? Optional.empty()
                    : Optional.of(new SchemaIdentity(catalog, schema));
        });
    }

    private <T> Optional<T> withConnection(ConnectionReader<T> reader) throws SQLException {
        if (request.getSession().getIsXA() || !request.getSession().getSessionUUID().isBlank()) {
            return Optional.empty();
        }
        String connHash = request.getSession().getConnHash();
        DataSource dataSource = context.getDatasourceMap().get(connHash);
        if (dataSource == null) {
            return Optional.empty();
        }
        AdmissionControlManager manager = context.getAdmissionControlManagers().get(connHash);
        if (manager == null) {
            throw new SQLException("Metadata admission manager is unavailable");
        }
        checkCancellation();
        AdmissionControlManager.SessionPermit permit = manager.acquireSessionPermit(connHash);
        try {
            checkCancellation();
            try (Connection connection = dataSource.getConnection()) {
                checkCancellation();
                return reader.read(connection);
            }
        } finally {
            if (permit != null) {
                permit.release();
            }
        }
    }

    private Optional<SchemaDescriptor> loadFromConnection(Connection connection, String catalog, String schema)
            throws SQLException {
        String actualCatalog = catalog == null ? connection.getCatalog() : catalog;
        String actualSchema = schema == null ? connection.getSchema() : schema;
        if (actualCatalog == null && actualSchema == null) {
            return Optional.empty();
        }
        DatabaseMetaData metadata = connection.getMetaData();
        boolean matchCatalog = actualCatalog != null || metadata.supportsCatalogsInTableDefinitions();
        List<TableDescriptor> tables = new ArrayList<>();
        try (ResultSet results = metadata.getTables(actualCatalog, pattern(metadata, actualSchema),
                null, new String[]{"TABLE"})) {
            while (results.next()) {
                checkCancellation();
                String tableCatalog = results.getString("TABLE_CAT");
                String tableSchema = results.getString("TABLE_SCHEM");
                String tableName = results.getString("TABLE_NAME");
                if (!Objects.equals(actualSchema, tableSchema)
                        || (matchCatalog && !Objects.equals(actualCatalog, tableCatalog))) {
                    continue;
                }
                List<ColumnDescriptor> columns = readColumns(metadata, tableCatalog, tableSchema, tableName);
                tables.add(new TableDescriptor(tableCatalog, tableSchema, tableName, columns));
            }
        }
        return Optional.of(new SchemaDescriptor(actualCatalog, actualSchema, tables));
    }

    @FunctionalInterface
    private interface ConnectionReader<T> {
        Optional<T> read(Connection connection) throws SQLException;
    }

    private List<ColumnDescriptor> readColumns(DatabaseMetaData metadata, String catalog, String schema, String table)
            throws SQLException {
        List<ColumnDescriptor> columns = new ArrayList<>();
        try (ResultSet results = metadata.getColumns(catalog, pattern(metadata, schema), pattern(metadata, table), null)) {
            while (results.next()) {
                checkCancellation();
                if (!Objects.equals(table, results.getString("TABLE_NAME"))
                        || !Objects.equals(schema, results.getString("TABLE_SCHEM"))
                        || !Objects.equals(catalog, results.getString("TABLE_CAT"))) {
                    continue;
                }
                String name = results.getString("COLUMN_NAME");
                int jdbcType = results.getInt("DATA_TYPE");
                String typeName = results.getString("TYPE_NAME");
                boolean nullable = results.getInt("NULLABLE") == DatabaseMetaData.columnNullable;
                int precision = results.getInt("COLUMN_SIZE");
                int scale = results.getInt("DECIMAL_DIGITS");
                columns.add(new ColumnDescriptor(name, jdbcType, typeName, nullable, precision, scale));
            }
        }
        return columns;
    }

    private String pattern(DatabaseMetaData metadata, String value) throws SQLException {
        if (value == null) {
            return null;
        }
        String escape = metadata.getSearchStringEscape();
        if (escape == null || escape.isEmpty()) {
            return value;
        }
        return value.replace(escape, escape + escape).replace("%", escape + "%").replace("_", escape + "_");
    }

    private void checkCancellation() throws SQLException {
        if (cancellation.isCancelled()) {
            throw new SQLException("Metadata request cancelled", "57014");
        }
    }
}
