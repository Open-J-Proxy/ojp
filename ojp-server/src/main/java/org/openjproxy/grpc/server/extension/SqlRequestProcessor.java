package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.StatementRequest;
import io.grpc.stub.StreamObserver;
import org.openjproxy.grpc.server.GrpcExceptionHandler;
import org.openjproxy.grpc.server.Session;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.extension.RequestCompletion;
import org.openjproxy.extension.RequestCompletionListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Runs SQL interception before the action makes SQL-dependent execution decisions.
 */
public final class SqlRequestProcessor {
    private static final Logger logger = LoggerFactory.getLogger(SqlRequestProcessor.class);

    private SqlRequestProcessor() {
    }

    public static void execute(PluginManager manager, ActionContext context, StatementRequest request,
                               String requestType, StreamObserver<OpResult> observer,
                               BiConsumer<StatementRequest, StreamObserver<OpResult>> operation) {
        execute(manager, context, request, requestType, observer, false, operation);
    }

    public static void execute(PluginManager manager, ActionContext context, StatementRequest request,
                               String requestType, StreamObserver<OpResult> observer, boolean requireInterceptor,
                               BiConsumer<StatementRequest, StreamObserver<OpResult>> operation) {
        execute(manager, context, request, requestType, observer, requireInterceptor, (effective, response, constraint) -> {
            if (constraint != null) {
                throw new IllegalStateException("Operation cannot enforce the requested execution schema");
            }
            operation.accept(effective, response);
        });
    }

    public static void execute(PluginManager manager, ActionContext context, StatementRequest request,
                               String requestType, StreamObserver<OpResult> observer, boolean requireInterceptor,
                               SqlOperation operation) {
        if (!manager.hasExtensions() && !requireInterceptor) {
            operation.accept(request, observer, null);
            return;
        }
        String connHash = sessionDatasourceId(context, request.getSession());
        boolean mismatchedDatasource = !connHash.equals(request.getSession().getConnHash());
        String datasource = datasourceName(context, connHash);
        InterceptorExecutor executor = manager.executorFor(datasource);
        List<RequestCompletionListener> listeners = manager.listenersFor(datasource);
        if (executor.isEmpty() && listeners.isEmpty() && !requireInterceptor) {
            operation.accept(request, observer, null);
            return;
        }
        TerminalObserver guardedObserver = new TerminalObserver(observer, listeners);
        SqlExecutionContext pluginContext = null;
        try {
            DbName dbName = context.getDbNameMap().get(connHash);
            pluginContext = new SqlExecutionContext(context, request, requestType, connHash, datasource,
                    dbName == null ? "" : dbName.name());
            SqlExecutionContext currentContext = pluginContext;
            guardedObserver.context = currentContext;
            if (requireInterceptor && executor.isEmpty()) {
                throw new SQLException("No SQL interceptor is configured for this datasource", "42000");
            }
            if (mismatchedDatasource && !executor.isEmpty()) {
                throw new SQLException("Session datasource does not match request datasource", "08003");
            }
            if (!executor.isEmpty() && "UPDATE".equals(requestType)
                    && !request.getStatementUUID().isBlank()
                    && !request.getSession().getSessionUUID().isBlank()) {
                if (context.getSessionManager().getPreparedStatement(request.getSession(),
                        request.getStatementUUID()) != null) {
                    String preparedSql = context.getSessionManager()
                            .getPreparedStatementSql(request.getSession(), request.getStatementUUID());
                    if (preparedSql == null || !preparedSql.equals(request.getSql())) {
                        throw new SQLException("Prepared statement SQL does not match the request", "42000");
                    }
                } else if (context.getSessionManager().getStatement(request.getSession(),
                        request.getStatementUUID()) == null) {
                    throw new SQLException("Statement UUID does not refer to a registered statement", "07009");
                }
            }
            if (!executor.isEmpty() && currentContext.isCancelled()) {
                throw new SQLException("Request cancelled before interception", "57014");
            }
            executor.execute(currentContext, () -> {
                if (!executor.isEmpty() && currentContext.isCancelled()) {
                    throw new SQLException("Request cancelled before execution", "57014");
                }
                operation.accept(currentContext.effectiveRequest(request), guardedObserver,
                        currentContext.executionSchemaConstraint());
            });
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable exception) {
            if (executor.isEmpty()) {
                if (exception instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (exception instanceof Error error) {
                    throw error;
                }
            }
            logger.warn("SQL request or extension failed", exception);
            if (!guardedObserver.isTerminated()) {
                SQLException failure = exception instanceof SQLException sqlException ? sqlException
                        : new SQLException("SQL request rejected by extension", "42000", exception);
                GrpcExceptionHandler.sendSQLExceptionMetadata(failure, guardedObserver);
            }
        } finally {
            if (pluginContext != null) {
                pluginContext.finish();
            }
        }
    }

    @FunctionalInterface
    public interface SqlOperation {
        void accept(StatementRequest request, StreamObserver<OpResult> observer, ExecutionSchemaConstraint constraint);
    }

    public static String datasourceName(ActionContext context, String connHash) {
        String datasource = context.getDatasourceNames().get(connHash);
        if (datasource == null) {
            datasource = context.getReadWriteDataSourceRegistry().getPrimaryName(connHash);
        }
        if (datasource == null) {
            datasource = connHash;
        }
        return datasource;
    }

    public static String sessionDatasourceId(ActionContext context, SessionInfo requestSession) {
        if (!requestSession.getSessionUUID().isBlank()) {
            Session session = context.getSessionManager().getSession(requestSession);
            if (session != null) {
                return session.getConnectionHash();
            }
        }
        return requestSession.getConnHash();
    }

    private static final class TerminalObserver implements StreamObserver<OpResult> {
        private final StreamObserver<OpResult> delegate;
        private final List<RequestCompletionListener> listeners;
        private final long startedNanos = System.nanoTime();
        private final AtomicBoolean terminated = new AtomicBoolean();
        private SqlExecutionContext context;

        private TerminalObserver(StreamObserver<OpResult> delegate, List<RequestCompletionListener> listeners) {
            this.delegate = delegate;
            this.listeners = listeners;
        }

        private boolean isTerminated() {
            return terminated.get();
        }

        @Override
        public void onNext(OpResult value) {
            if (!terminated.get()) {
                delegate.onNext(value);
            } else {
                logger.warn("Ignored response value after terminal response");
            }
        }

        @Override
        public void onError(Throwable error) {
            if (terminated.compareAndSet(false, true)) {
                try {
                    delegate.onError(error);
                } finally {
                    notifyListeners(false);
                }
            } else {
                logger.warn("Ignored duplicate terminal response", error);
            }
        }

        @Override
        public void onCompleted() {
            if (terminated.compareAndSet(false, true)) {
                try {
                    delegate.onCompleted();
                } finally {
                    notifyListeners(true);
                }
            } else {
                logger.warn("Ignored duplicate terminal completion");
            }
        }

        private void notifyListeners(boolean successful) {
            if (context == null || listeners.isEmpty()) {
                return;
            }
            RequestCompletion event = new RequestCompletion(context.requestId(), context.requestType(),
                    context.datasourceId(), successful, context.isCancelled(), System.nanoTime() - startedNanos);
            for (RequestCompletionListener listener : listeners) {
                try {
                    listener.onRequestCompleted(event);
                } catch (VirtualMachineError | ThreadDeath fatal) {
                    throw fatal;
                } catch (Throwable exception) {
                    logger.warn("Request completion listener failed", exception);
                }
            }
        }
    }
}
