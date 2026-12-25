package org.openjproxy.grpc.server;

import com.openjproxy.grpc.CallResourceRequest;
import com.openjproxy.grpc.CallResourceResponse;
import com.openjproxy.grpc.CallType;
import com.openjproxy.grpc.ConnectionDetails;
import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.LobDataBlock;
import com.openjproxy.grpc.LobReference;
import com.openjproxy.grpc.LobType;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.ReadLobRequest;
import com.openjproxy.grpc.ResultSetFetchRequest;
import com.openjproxy.grpc.ResourceType;
import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.SessionTerminationStatus;
import com.openjproxy.grpc.StatementRequest;
import com.openjproxy.grpc.StatementServiceGrpc;
import io.grpc.stub.StreamObserver;
import lombok.Builder;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.openjproxy.datasource.DependencyDiagnostics;
import org.openjproxy.grpc.server.action.resource.CallResourceAction;
import org.openjproxy.grpc.server.action.session.TerminateSessionAction;
import org.openjproxy.grpc.server.action.transaction.CommitTransactionAction;
import org.openjproxy.grpc.server.action.transaction.RollbackTransactionAction;
import org.openjproxy.grpc.server.action.transaction.StartTransactionAction;
import org.openjproxy.grpc.server.action.xa.XaCommitAction;
import org.openjproxy.grpc.server.action.xa.XaEndAction;
import org.openjproxy.grpc.server.action.xa.XaPrepareAction;
import org.openjproxy.grpc.server.action.xa.XaRecoverAction;
import org.openjproxy.grpc.server.action.xa.XaRollbackAction;
import org.openjproxy.grpc.server.action.xa.XaStartAction;
import org.openjproxy.grpc.server.extension.PluginConfiguration;
import org.openjproxy.grpc.server.extension.PluginConfigurationLoader;
import org.openjproxy.grpc.server.extension.PluginManager;
import org.openjproxy.grpc.server.extension.SqlRequestProcessor;
import org.openjproxy.grpc.server.extension.TransactionEventObserver;
import org.openjproxy.grpc.server.utils.ConnectionHashGenerator;
import org.openjproxy.extension.TransactionLifecycleEvent.Operation;
import org.openjproxy.xa.pool.XATransactionRegistry;
import org.openjproxy.xa.pool.spi.XAConnectionPoolProvider;

import javax.sql.DataSource;
import javax.sql.XADataSource;
import java.io.InputStream;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
public class StatementServiceImpl extends StatementServiceGrpc.StatementServiceImplBase {

    // XA Pool Provider for pooling XAConnections (loaded via SPI)
    private XAConnectionPoolProvider xaPoolProvider;

    // Multinode XA coordinator for distributing transaction limits
    private static final MultinodeXaCoordinator XA_COORDINATOR = new MultinodeXaCoordinator();

    // ActionContext for refactored actions
    private final org.openjproxy.grpc.server.action.ActionContext actionContext;
    private PluginManager pluginManager = PluginManager.empty();
    private boolean pluginsInitialized;
    private boolean requireSqlInterception;
    private final ThreadLocal<ConnectingDatasource> connectingDatasource = new ThreadLocal<>();

    private record ConnectingDatasource(String hash, String name) { }

    public StatementServiceImpl(SessionManager sessionManager, CircuitBreakerRegistry circuitBreakerRegistry,
            ServerConfiguration serverConfiguration,
            Map<String, org.openjproxy.grpc.server.cache.CacheConfiguration> cacheConfigurationMap) {
        initializeXAPoolProvider();

        // Create SQL statement metrics from the registered OpenTelemetry instance (if available)
        // SQL statement metrics (only used by executeQuery/executeUpdate)
        org.openjproxy.grpc.server.metrics.SqlStatementMetrics sqlStatementMetrics = createSqlStatementMetrics();

        // Initialize ActionContext with all shared state
        // Map for storing XADataSources (native database XADataSource, not Atomikos)
        Map<String, XADataSource> xaDataSourceMap = new ConcurrentHashMap<>();
        // XA Transaction Registries (one per connection hash for isolated transaction
        // management)
        Map<String, XATransactionRegistry> xaRegistries = new ConcurrentHashMap<>();
        // Unpooled connection details map (for passthrough mode when pooling is
        // disabled)
        Map<String, UnpooledConnectionDetails> unpooledConnectionDetailsMap = new ConcurrentHashMap<>();
        // Cluster health tracker for monitoring health changes
        ClusterHealthTracker clusterHealthTracker =
                new ClusterHealthTracker(serverConfiguration.getMultinodeHealthVoteWindowMs());
        Map<String, DataSource> datasourceMap = new ConcurrentHashMap<>();
        Map<String, DbName> dbNameMap = new ConcurrentHashMap<>();
        // Per-datasource admission control managers
        Map<String, AdmissionControlManager> admissionControlManagers = new ConcurrentHashMap<>();
        // Per-datasource cache configurations (shared with SessionManager)
        Map<String, org.openjproxy.grpc.server.cache.CacheConfiguration> cacheCfgMap =
                cacheConfigurationMap != null ? cacheConfigurationMap : new ConcurrentHashMap<>();
        // Read/write splitting datasource registry
        org.openjproxy.grpc.server.readwrite.ReadWriteDataSourceRegistry readWriteRegistry =
                new org.openjproxy.grpc.server.readwrite.ReadWriteDataSourceRegistry();


        this.actionContext = new org.openjproxy.grpc.server.action.ActionContext(
                datasourceMap,
                xaDataSourceMap,
                xaRegistries,
                unpooledConnectionDetailsMap,
                dbNameMap,
                admissionControlManagers,
                cacheCfgMap,
                readWriteRegistry,
                xaPoolProvider,
                XA_COORDINATOR,
                clusterHealthTracker,
                sessionManager,
                circuitBreakerRegistry,
                serverConfiguration,
                sqlStatementMetrics);
    }

    /**
     * Creates SQL statement metrics using the registered OpenTelemetry instance.
     * Falls back to no-op metrics when OpenTelemetry is unavailable.
     */
    private org.openjproxy.grpc.server.metrics.SqlStatementMetrics createSqlStatementMetrics() {
        io.opentelemetry.api.OpenTelemetry openTelemetry =
                org.openjproxy.xa.pool.commons.metrics.OpenTelemetryHolder.getInstance();
        if (openTelemetry != null) {
            log.info("OpenTelemetry instance available – enabling SQL statement metrics");
            return new org.openjproxy.grpc.server.metrics.OpenTelemetrySqlStatementMetrics(openTelemetry);
        }
        log.info("OpenTelemetry not available – SQL statement metrics disabled (no-op)");
        return org.openjproxy.grpc.server.metrics.NoOpSqlStatementMetrics.INSTANCE;
    }

    /**
     * Initialize XA Pool Provider if XA pooling is enabled in configuration.
     * Loads the provider via ServiceLoader (Commons Pool 2 by default).
     */
    private void initializeXAPoolProvider() {
        // XA pooling is always enabled
        // Select the provider with the HIGHEST priority (100 = highest, 0 = lowest)

        try {
            ServiceLoader<XAConnectionPoolProvider> loader = ServiceLoader.load(XAConnectionPoolProvider.class);
            XAConnectionPoolProvider selectedProvider = null;
            int highestPriority = Integer.MIN_VALUE;

            for (XAConnectionPoolProvider provider : loader) {
                if (provider.isAvailable()) {
                    log.debug("Found available XA Pool Provider: {} (priority: {})",
                            provider.getClass().getName(), provider.getPriority());

                    if (provider.getPriority() > highestPriority) {
                        selectedProvider = provider;
                        highestPriority = provider.getPriority();
                    }
                }
            }

            if (selectedProvider != null) {
                this.xaPoolProvider = selectedProvider;
                log.info("Selected XA Pool Provider: {} (priority: {})",
                        selectedProvider.getClass().getName(), selectedProvider.getPriority());

                // Update ActionContext with initialized provider (if actionContext is already
                // created)
                if (this.actionContext != null) {
                    this.actionContext.setXaPoolProvider(selectedProvider);
                }
            } else {
                log.warn("No available XA Pool Provider found via ServiceLoader, XA pooling will be unavailable");
            }
        } catch (ServiceConfigurationError | LinkageError e) {
            log.error("Failed to load XA Pool Provider. {}", DependencyDiagnostics.describe(e), e);
            throw e;
        } catch (Exception e) {
            log.error("Failed to load XA Pool Provider. {}", DependencyDiagnostics.describe(e), e);
        }
    }

    @Override
    public void connect(ConnectionDetails connectionDetails, StreamObserver<SessionInfo> responseObserver) {
        if (!pluginManager.hasSessionListeners() || (connectionDetails.getUrl().isBlank()
                && connectionDetails.getUser().isBlank() && connectionDetails.getPassword().isBlank())) {
            org.openjproxy.grpc.server.action.connection.ConnectAction.getInstance()
                    .execute(actionContext, connectionDetails, responseObserver);
            return;
        }
        ConnectingDatasource previous = connectingDatasource.get();
        connectingDatasource.set(new ConnectingDatasource(ConnectionHashGenerator.hashConnectionDetails(connectionDetails),
                ConnectionHashGenerator.extractDataSourceName(connectionDetails)));
        try {
            org.openjproxy.grpc.server.action.connection.ConnectAction.getInstance()
                    .execute(actionContext, connectionDetails, responseObserver);
        } finally {
            if (previous == null) {
                connectingDatasource.remove();
            } else {
                connectingDatasource.set(previous);
            }
        }
    }

    @SneakyThrows
    @Override
    public void executeUpdate(StatementRequest request, StreamObserver<OpResult> responseObserver) {
        if (!requireSqlInterception && !pluginManager.hasExtensions()) {
            org.openjproxy.grpc.server.action.transaction.ExecuteUpdateAction.getInstance()
                    .execute(actionContext, request, responseObserver);
            return;
        }
        SqlRequestProcessor.execute(pluginManager, actionContext, request, "UPDATE", responseObserver, requireSqlInterception,
                (effective, observer, constraint) -> org.openjproxy.grpc.server.action.transaction.ExecuteUpdateAction.getInstance()
                        .execute(actionContext, effective, observer, constraint));
    }

    @Override
    public void executeQuery(StatementRequest request, StreamObserver<OpResult> responseObserver) {
        if (!requireSqlInterception && !pluginManager.hasExtensions()) {
            org.openjproxy.grpc.server.action.transaction.ExecuteQueryAction.getInstance()
                    .execute(actionContext, request, responseObserver);
            return;
        }
        SqlRequestProcessor.execute(pluginManager, actionContext, request, "QUERY", responseObserver, requireSqlInterception,
                (effective, observer, constraint) -> org.openjproxy.grpc.server.action.transaction.ExecuteQueryAction.getInstance()
                        .execute(actionContext, effective, observer, constraint));
    }

    @Override
    public void fetchNextRows(ResultSetFetchRequest request, StreamObserver<OpResult> responseObserver) {
        org.openjproxy.grpc.server.action.transaction.FetchNextRowsAction.getInstance()
                .execute(actionContext, request, responseObserver);
    }

    @Override
    public StreamObserver<LobDataBlock> createLob(StreamObserver<LobReference> responseObserver) {
        StreamObserver<LobDataBlock> delegate = org.openjproxy.grpc.server.action.streaming.CreateLobAction.getInstance()
                .execute(actionContext, responseObserver);
        if (!requireSqlInterception) {
            return delegate;
        }
        return new StreamObserver<>() {
            private boolean forwarded;
            private boolean terminated;

            @Override
            public void onNext(LobDataBlock block) {
                if (terminated) {
                    return;
                }
                if (block.getLobType() == LobType.LT_BINARY_STREAM) {
                    terminated = true;
                    SQLException failure = new SQLException(
                            "Binary stream preparation is disabled when SQL interception is required", "0A000");
                    try {
                        if (forwarded) {
                            delegate.onError(failure);
                        }
                    } finally {
                        GrpcExceptionHandler.sendSQLExceptionMetadata(failure, responseObserver);
                    }
                    return;
                }
                forwarded = true;
                delegate.onNext(block);
            }

            @Override
            public void onError(Throwable error) {
                if (!terminated) {
                    terminated = true;
                    delegate.onError(error);
                }
            }

            @Override
            public void onCompleted() {
                if (!terminated) {
                    terminated = true;
                    delegate.onCompleted();
                }
            }
        };
    }

    @Override
    public void readLob(ReadLobRequest request, StreamObserver<LobDataBlock> responseObserver) {
        org.openjproxy.grpc.server.action.streaming.ReadLobAction.getInstance()
                .execute(actionContext, request, responseObserver);
    }

    @Builder
    public static class ReadLobContext {
        @Getter
        private InputStream inputStream;
        @Getter
        private Optional<Long> lobLength;
        @Getter
        private Optional<Integer> availableLength;
    }

    @Override
    public void terminateSession(SessionInfo sessionInfo, StreamObserver<SessionTerminationStatus> responseObserver) {
        TerminateSessionAction.getInstance()
                .execute(actionContext, sessionInfo, responseObserver);
    }

    @Override
    public void startTransaction(SessionInfo sessionInfo, StreamObserver<SessionInfo> responseObserver) {
        StartTransactionAction.getInstance()
                .execute(actionContext, sessionInfo, TransactionEventObserver.observe(pluginManager, actionContext,
                        sessionInfo, Operation.BEGIN, responseObserver,
                        response -> new TransactionEventObserver.Outcome(response, true, null)));
    }

    @Override
    public void commitTransaction(SessionInfo sessionInfo, StreamObserver<SessionInfo> responseObserver) {
        CommitTransactionAction.getInstance().execute(actionContext, sessionInfo,
                TransactionEventObserver.observe(pluginManager, actionContext, sessionInfo, Operation.COMMIT,
                        responseObserver, response -> new TransactionEventObserver.Outcome(response, true, null)));
    }

    @Override
    public void rollbackTransaction(SessionInfo sessionInfo, StreamObserver<SessionInfo> responseObserver) {
        RollbackTransactionAction.getInstance()
                .execute(actionContext, sessionInfo, TransactionEventObserver.observe(pluginManager, actionContext,
                        sessionInfo, Operation.ROLLBACK, responseObserver,
                        response -> new TransactionEventObserver.Outcome(response, true, null)));
    }

    @Override
    public void callResource(CallResourceRequest request, StreamObserver<CallResourceResponse> responseObserver) {
        if (requireSqlInterception && !isResourceCleanup(request)) {
            GrpcExceptionHandler.sendSQLExceptionMetadata(
                    new SQLException("Reflective resource calls are disabled when SQL interception is required", "0A000"),
                    responseObserver);
            return;
        }
        CallResourceAction.getInstance().execute(actionContext, request, responseObserver);
    }

    private static boolean isResourceCleanup(CallResourceRequest request) {
        if (request.getResourceUUID().isBlank() || request.getTarget().hasNextCall()
                || request.getTarget().getParamsCount() != 0) {
            return false;
        }
        ResourceType type = request.getResourceType();
        boolean statement = type == ResourceType.RES_STATEMENT || type == ResourceType.RES_PREPARED_STATEMENT
                || type == ResourceType.RES_CALLABLE_STATEMENT;
        CallType call = request.getTarget().getCallType();
        String name = request.getTarget().getResourceName();
        return (call == CallType.CALL_CLOSE && name.isBlank()
                && (statement || type == ResourceType.RES_RESULT_SET || type == ResourceType.RES_LOB))
                || (statement && call == CallType.CALL_CANCEL && name.isBlank())
                || (statement && call == CallType.CALL_CLEAR && "Batch".equals(name));
    }

    // ===== XA Transaction Operations =====

    @Override
    public void xaStart(com.openjproxy.grpc.XaStartRequest request,
            StreamObserver<com.openjproxy.grpc.XaResponse> responseObserver) {
        XaStartAction.getInstance().execute(actionContext, request,
                TransactionEventObserver.observe(pluginManager, actionContext, request.getSession(), Operation.XA_START,
                        responseObserver, response -> new TransactionEventObserver.Outcome(
                                response.getSession(), response.getSuccess(), null)));
    }

    @Override
    public void xaEnd(com.openjproxy.grpc.XaEndRequest request,
            StreamObserver<com.openjproxy.grpc.XaResponse> responseObserver) {
        XaEndAction.getInstance().execute(actionContext, request,
                TransactionEventObserver.observe(pluginManager, actionContext, request.getSession(), Operation.XA_END,
                        responseObserver, response -> new TransactionEventObserver.Outcome(
                                response.getSession(), response.getSuccess(), null)));
    }

    @Override
    public void xaPrepare(com.openjproxy.grpc.XaPrepareRequest request,
            StreamObserver<com.openjproxy.grpc.XaPrepareResponse> responseObserver) {
        XaPrepareAction.getInstance().execute(actionContext, request,
                TransactionEventObserver.observe(pluginManager, actionContext, request.getSession(),
                        Operation.XA_PREPARE, responseObserver, response -> new TransactionEventObserver.Outcome(
                                response.getSession(), response.getResult() == javax.transaction.xa.XAResource.XA_OK
                                || response.getResult() == javax.transaction.xa.XAResource.XA_RDONLY, response.getResult())));
    }

    @Override
    public void xaCommit(com.openjproxy.grpc.XaCommitRequest request,
            StreamObserver<com.openjproxy.grpc.XaResponse> responseObserver) {
        XaCommitAction.getInstance().execute(actionContext, request,
                TransactionEventObserver.observe(pluginManager, actionContext, request.getSession(), Operation.XA_COMMIT,
                        responseObserver, response -> new TransactionEventObserver.Outcome(
                                response.getSession(), response.getSuccess(), null)));
    }

    @Override
    public void xaRollback(com.openjproxy.grpc.XaRollbackRequest request,
            StreamObserver<com.openjproxy.grpc.XaResponse> responseObserver) {
        XaRollbackAction.getInstance()
                .execute(actionContext, request,
                        TransactionEventObserver.observe(pluginManager, actionContext, request.getSession(),
                                Operation.XA_ROLLBACK, responseObserver, response -> new TransactionEventObserver.Outcome(
                                        response.getSession(), response.getSuccess(), null)));
    }

    @Override
    public void xaRecover(com.openjproxy.grpc.XaRecoverRequest request,
            StreamObserver<com.openjproxy.grpc.XaRecoverResponse> responseObserver) {
        XaRecoverAction.getInstance().execute(actionContext, request, responseObserver);
    }

    @Override
    public void xaForget(com.openjproxy.grpc.XaForgetRequest request,
            StreamObserver<com.openjproxy.grpc.XaResponse> responseObserver) {
        org.openjproxy.grpc.server.action.transaction.XaForgetAction.getInstance()
                .execute(actionContext, request,
                        TransactionEventObserver.observe(pluginManager, actionContext, request.getSession(),
                                Operation.XA_FORGET, responseObserver, response -> new TransactionEventObserver.Outcome(
                                        response.getSession(), response.getSuccess(), null)));
    }

    @Override
    public void xaSetTransactionTimeout(com.openjproxy.grpc.XaSetTransactionTimeoutRequest request,
            StreamObserver<com.openjproxy.grpc.XaSetTransactionTimeoutResponse> responseObserver) {
        org.openjproxy.grpc.server.action.transaction.XaSetTransactionTimeoutAction.getInstance()
                .execute(actionContext, request, responseObserver);
    }

    @Override
    public void xaGetTransactionTimeout(com.openjproxy.grpc.XaGetTransactionTimeoutRequest request,
            StreamObserver<com.openjproxy.grpc.XaGetTransactionTimeoutResponse> responseObserver) {
        org.openjproxy.grpc.server.action.transaction.XaGetTransactionTimeoutAction.getInstance()
                .execute(actionContext, request, responseObserver);

    }

    @Override
    public void xaIsSameRM(com.openjproxy.grpc.XaIsSameRMRequest request,
            StreamObserver<com.openjproxy.grpc.XaIsSameRMResponse> responseObserver) {
        org.openjproxy.grpc.server.action.transaction.XaIsSameRMAction.getInstance()
                .execute(actionContext, request, responseObserver);
    }

    public synchronized void initializePlugins() throws Exception {
        if (pluginsInitialized) {
            throw new IllegalStateException("Plugins are already initialized");
        }
        boolean required = PluginConfigurationLoader.requireSqlInterception();
        List<PluginConfiguration> configurations =
                PluginConfigurationLoader.load(actionContext.getServerConfiguration());
        if (required && configurations.stream()
                .anyMatch(configuration -> configuration.enabled() && configuration.disableOnInitializationFailure())) {
            throw new IllegalArgumentException("Required SQL interception cannot disable plugins on initialization failure");
        }
        if (required && configurations.stream()
                .anyMatch(configuration -> configuration.enabled() && configuration.continueOnRequestFailure())) {
            throw new IllegalArgumentException("Required SQL interception cannot continue after plugin failure");
        }
        pluginManager = PluginManager.discover(configurations, Thread.currentThread().getContextClassLoader());
        if (required && !pluginManager.hasInterceptors()) {
            pluginManager.close();
            throw new IllegalArgumentException("Required SQL interception needs at least one active interceptor");
        }
        requireSqlInterception = required;
        if (required) {
            log.info("Required SQL interception enabled; reflective resource calls are restricted");
        }
        actionContext.getSessionManager().setPreparedStatementSqlTracking(pluginManager.hasInterceptors());
        if (pluginManager.hasSessionListeners()) {
            actionContext.getSessionManager().setSessionLifecycleObserver((session, created) ->
                    pluginManager.notifySessionLifecycle(
                            sessionDatasourceName(session.getConnHash()),
                            session.getConnHash(), session.getSessionUUID(), session.getIsXA(), created));
        }
        if (pluginManager.hasResultSetListeners()) {
            actionContext.getSessionManager().setResultSetLifecycleObserver((session, resultSetId, kind) ->
                    pluginManager.notifyResultSetLifecycle(sessionDatasourceName(session.getConnHash()),
                            session.getConnHash(), session.getSessionUUID(), resultSetId, kind));
        }
        pluginsInitialized = true;
    }

    private String sessionDatasourceName(String hash) {
        ConnectingDatasource current = connectingDatasource.get();
        return current != null && current.hash().equals(hash)
                ? current.name() : SqlRequestProcessor.datasourceName(actionContext, hash);
    }

    public void shutdown() {
        if (pluginManager.hasResultSetListeners()) {
            try {
                actionContext.getSessionManager().setResultSetLifecycleObserver(null);
            } catch (RuntimeException exception) {
                log.error("Failed to remove result-set lifecycle observer", exception);
            }
        }
        if (pluginManager.hasSessionListeners()) {
            try {
                actionContext.getSessionManager().setSessionLifecycleObserver(null);
            } catch (RuntimeException exception) {
                log.error("Failed to remove session lifecycle observer", exception);
            }
        }
        try {
            pluginManager.close();
        } catch (Exception exception) {
            log.error("Failed to shut down plugins", exception);
        }
    }
}
