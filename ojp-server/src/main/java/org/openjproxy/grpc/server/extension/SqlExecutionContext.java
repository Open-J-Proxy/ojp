package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.StatementRequest;
import io.grpc.Context;
import io.grpc.Deadline;
import org.openjproxy.extension.SqlRequestContext;
import org.openjproxy.extension.SchemaDescriptor;
import org.openjproxy.extension.SchemaIdentity;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.utils.StatementRequestValidator;

import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class SqlExecutionContext implements SqlRequestContext {
    private final String requestId = UUID.randomUUID().toString();
    private final String requestType;
    private final String datasourceId;
    private final String datasourceName;
    private final String sessionId;
    private final String databaseType;
    private final String originalSql;
    private final StatementRequest request;
    private final boolean hasParameters;
    private final boolean hasExistingStatement;
    private final Context grpcContext;
    private final MetadataReader metadataReader;
    private final Thread owner = Thread.currentThread();
    private final Optional<Instant> deadline;
    private final Map<String, Object> attributes = new HashMap<>();
    private String effectiveSql;
    private ExecutionSchemaConstraint executionSchemaConstraint;
    private boolean frozen;
    private boolean active = true;
    private int attributeAccesses;

    SqlExecutionContext(ActionContext context, StatementRequest request, String requestType,
                        String datasourceId, String datasourceName, String databaseType) {
        this.requestType = requestType;
        this.datasourceId = datasourceId;
        this.datasourceName = datasourceName;
        this.databaseType = databaseType;
        this.request = request;
        this.sessionId = request.getSession().getSessionUUID();
        this.originalSql = request.getSql();
        this.effectiveSql = originalSql;
        this.hasParameters = request.getParametersCount() > 0;
        this.hasExistingStatement = !request.getStatementUUID().isBlank();
        this.grpcContext = Context.current();
        this.metadataReader = new MetadataReader(context, request, grpcContext);
        Deadline grpcDeadline = grpcContext.getDeadline();
        this.deadline = grpcDeadline == null ? Optional.empty()
                : Optional.of(Instant.now().plusNanos(grpcDeadline.timeRemaining(TimeUnit.NANOSECONDS)));
    }

    @Override
    public String requestId() {
        return requestId;
    }

    @Override
    public String requestType() {
        return requestType;
    }

    @Override
    public String datasourceId() {
        return datasourceId;
    }

    @Override
    public String datasourceName() {
        return datasourceName;
    }

    @Override
    public String sessionId() {
        return sessionId;
    }

    @Override
    public String databaseType() {
        return databaseType;
    }

    @Override
    public Optional<Instant> deadline() {
        return deadline;
    }

    @Override
    public boolean isCancelled() {
        return grpcContext.isCancelled();
    }

    @Override
    public Map<String, Object> attributes() {
        attributeAccesses++;
        return attributes;
    }

    @Override
    public String originalSql() {
        return originalSql;
    }

    @Override
    public String effectiveSql() {
        return effectiveSql;
    }

    @Override
    public boolean hasParameters() {
        return hasParameters;
    }

    @Override
    public boolean canReplaceSql() {
        return active && !frozen && Thread.currentThread() == owner && !hasParameters
                && !hasExistingStatement && effectiveSql.indexOf('?') < 0
                && !StatementRequestValidator.isAddBatchOperation(request)
                && !("UPDATE".equals(requestType) && StatementRequestValidator.requiresGeneratedKeysTracking(request));
    }

    @Override
    public Optional<SchemaDescriptor> schemaMetadata(String catalog, String schema) throws SQLException {
        checkMutable();
        return metadataReader.load(catalog, schema);
    }

    @Override
    public Optional<SchemaIdentity> defaultSchemaIdentity() throws SQLException {
        checkMutable();
        return metadataReader.defaultIdentity();
    }

    @Override
    public void requireMatchingExecutionSchema(String catalog, String schema) {
        checkMutable();
        if (catalog == null && schema == null) {
            throw new IllegalArgumentException("Metadata snapshot catalog and schema cannot both be null");
        }
        ExecutionSchemaConstraint required = new ExecutionSchemaConstraint(catalog, schema);
        if (executionSchemaConstraint != null && !executionSchemaConstraint.equals(required)) {
            throw new IllegalArgumentException("Conflicting execution schema constraints");
        }
        executionSchemaConstraint = required;
    }

    ExecutionSchemaConstraint executionSchemaConstraint() {
        return executionSchemaConstraint;
    }

    Checkpoint checkpoint() {
        checkMutable();
        return new Checkpoint(effectiveSql, executionSchemaConstraint, attributeAccesses);
    }

    boolean restoreIfSafe(Checkpoint checkpoint) {
        checkMutable();
        if (attributeAccesses != checkpoint.attributeAccesses()) {
            return false;
        }
        effectiveSql = checkpoint.sql();
        executionSchemaConstraint = checkpoint.constraint();
        return true;
    }

    record Checkpoint(String sql, ExecutionSchemaConstraint constraint, int attributeAccesses) { }

    @Override
    public void replaceSql(String sql) {
        Objects.requireNonNull(sql, "sql");
        checkMutable();
        if (sql.isBlank()) {
            throw new IllegalArgumentException("Effective SQL must not be blank");
        }
        if ((!canReplaceSql() || sql.indexOf('?') >= 0) && !sql.equals(effectiveSql)) {
            throw new IllegalArgumentException(
                    "Cannot rewrite SQL with bindings, parameter markers, batches or a tracked statement");
        }
        effectiveSql = sql;
    }

    StatementRequest effectiveRequest(StatementRequest request) {
        frozen = true;
        return originalSql.equals(effectiveSql) ? request : request.toBuilder().setSql(effectiveSql).build();
    }

    void finish() {
        active = false;
    }

    private void checkMutable() {
        if (!active || frozen || Thread.currentThread() != owner) {
            throw new IllegalStateException("Request context is outside its mutable execution scope");
        }
    }
}
