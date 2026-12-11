package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.ParameterProto;
import com.openjproxy.grpc.PropertyEntry;
import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.StatementRequest;
import io.grpc.stub.StreamObserver;
import io.grpc.Context;
import org.junit.jupiter.api.Test;
import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.RequestRejectedException;
import org.openjproxy.extension.RequestCompletion;
import org.openjproxy.extension.RequestCompletionListener;
import org.openjproxy.extension.SqlRequestContext;
import org.openjproxy.constants.CommonConstants;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.Session;
import org.openjproxy.grpc.server.SessionManager;
import org.openjproxy.grpc.server.readwrite.ReadWriteDataSourceRegistry;

import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SqlRequestProcessorTest {
    private static final class RewritingPlugin implements OjpPlugin, RequestInterceptor {
        @Override
        public String id() {
            return "rewrite";
        }

        @Override
        public String version() {
            return "1";
        }

        @Override
        public int apiMajorVersion() {
            return API_MAJOR_VERSION;
        }

        @Override
        public void initialize(Map<String, String> configuration) {
        }

        @Override
        public void shutdown() {
        }

        @Override
        public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
            SqlRequestContext sql = (SqlRequestContext) context;
            assertEquals("select 1", sql.originalSql());
            assertEquals("configured-datasource", sql.datasourceName());
            sql.replaceSql("select 2");
            chain.proceed();
            assertThrows(IllegalStateException.class, () -> sql.replaceSql("select 3"));
        }
    }

    private PluginManager manager() throws Exception {
        return PluginManager.start(List.of(new RewritingPlugin()),
                List.of(new PluginConfiguration("rewrite", true, 0, Set.of(), Map.of())));
    }

    private ActionContext context() {
        ActionContext context = mock(ActionContext.class);
        when(context.getReadWriteDataSourceRegistry()).thenReturn(mock(ReadWriteDataSourceRegistry.class));
        when(context.getDbNameMap()).thenReturn(Map.of());
        when(context.getDatasourceNames()).thenReturn(Map.of("datasource", "configured-datasource"));
        return context;
    }

    private StatementRequest.Builder request() {
        return StatementRequest.newBuilder()
                .setSession(SessionInfo.newBuilder().setConnHash("datasource"))
                .setSql("select 1");
    }

    private static final class TestInterceptorPlugin implements OjpPlugin, RequestInterceptor {
        private final String id;
        private final RequestInterceptor interceptor;

        private TestInterceptorPlugin(String id, RequestInterceptor interceptor) {
            this.id = id;
            this.interceptor = interceptor;
        }

        public String id() { return id; }
        public String version() { return "1"; }
        public int apiMajorVersion() { return API_MAJOR_VERSION; }
        public void initialize(Map<String, String> config) { }
        public void shutdown() { }
        public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
            interceptor.intercept(context, chain);
        }
    }

    private PluginConfiguration continueOnFailure(String id, int order) {
        return new PluginConfiguration(id, true, order, Set.of(), Map.of(), false, Map.of(), true);
    }

    @Test
    void shouldDiscardFailedInterceptorSqlAndSchemaChangesBeforeContinuing() throws Exception {
        TestInterceptorPlugin upstream = new TestInterceptorPlugin("upstream", (context, chain) -> {
            ((SqlRequestContext) context).replaceSql("select 2");
            context.attributes().put("upstream", "preserved");
            chain.proceed();
        });
        TestInterceptorPlugin failing = new TestInterceptorPlugin("optional", (context, chain) -> {
            SqlRequestContext sql = (SqlRequestContext) context;
            sql.replaceSql("select 3");
            sql.requireMatchingExecutionSchema("catalog", "schema");
            throw new IllegalStateException("plugin failure");
        });
        TestInterceptorPlugin downstream = new TestInterceptorPlugin("downstream", (context, chain) -> {
            assertEquals("preserved", context.attributes().get("upstream"));
            chain.proceed();
        });
        try (PluginManager manager = PluginManager.start(List.of(upstream, failing, downstream), List.of(
                new PluginConfiguration("upstream", true, 0, Set.of(), Map.of()),
                continueOnFailure("optional", 1),
                new PluginConfiguration("downstream", true, 2, Set.of(), Map.of())))) {
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            AtomicInteger executions = new AtomicInteger();
            SqlRequestProcessor.execute(manager, context(), request().build(), "QUERY", observer, false,
                    (effective, response, constraint) -> {
                        assertEquals("select 2", effective.getSql());
                        assertEquals(null, constraint);
                        executions.incrementAndGet();
                        response.onCompleted();
                    });
            assertEquals(1, executions.get());
            verify(observer).onCompleted();
            verify(observer, never()).onError(any());
        }
    }

    @Test
    void shouldNeverContinueAfterRejectionCancellationOrAttributeAccess() throws Exception {
        List<RequestInterceptor> failures = List.of(
                (context, chain) -> { throw new RequestRejectedException("rejected"); },
                (context, chain) -> { throw new SQLException("cancelled", "57014"); },
                (context, chain) -> { throw new java.util.concurrent.CancellationException("cancelled"); },
                (context, chain) -> {
                    context.attributes().size();
                    throw new IllegalStateException("attributes were accessed");
                },
                (context, chain) -> {
                    context.attributes().put("value", new Object());
                    throw new IllegalStateException("attributes may have changed");
                },
                (context, chain) -> { throw new AssertionError("nonfatal error"); });
        for (RequestInterceptor failure : failures) {
            TestInterceptorPlugin plugin = new TestInterceptorPlugin("optional", failure);
            try (PluginManager manager = PluginManager.start(List.of(plugin), List.of(continueOnFailure("optional", 0)))) {
                StreamObserver<OpResult> observer = mock(StreamObserver.class);
                AtomicInteger executions = new AtomicInteger();
                SqlRequestProcessor.execute(manager, context(), request().build(), "QUERY", observer,
                        (effective, response) -> executions.incrementAndGet());
                assertEquals(0, executions.get());
                verify(observer).onError(any());
            }
        }
    }

    @Test
    void shouldNeverRetryAfterContinuationFails() throws Exception {
        TestInterceptorPlugin plugin = new TestInterceptorPlugin("optional", (context, chain) -> chain.proceed());
        try (PluginManager manager = PluginManager.start(List.of(plugin), List.of(continueOnFailure("optional", 0)))) {
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            AtomicInteger executions = new AtomicInteger();
            SqlRequestProcessor.execute(manager, context(), request().build(), "QUERY", observer, (effective, response) -> {
                executions.incrementAndGet();
                throw new IllegalStateException("downstream failed");
            });
            assertEquals(1, executions.get());
            verify(observer).onError(any());
        }
    }

    @Test
    void shouldRequireConsistentSchemaConstraintsBeforeExecution() {
        StatementRequest request = request().build();
        SqlExecutionContext sql = new SqlExecutionContext(context(), request, "QUERY",
                "datasource", "configured-datasource", "H2");
        sql.requireMatchingExecutionSchema("catalog", "schema");
        sql.requireMatchingExecutionSchema("catalog", "schema");
        assertEquals(new ExecutionSchemaConstraint("catalog", "schema"), sql.executionSchemaConstraint());
        assertThrows(IllegalArgumentException.class, () -> sql.requireMatchingExecutionSchema("catalog", "other"));
        sql.effectiveRequest(request);
        assertThrows(IllegalStateException.class, () -> sql.requireMatchingExecutionSchema("catalog", "schema"));
        assertThrows(IllegalStateException.class, sql::defaultSchemaIdentity);
    }

    @Test
    void shouldAllowCatalogOnlyExecutionConstraints() {
        SqlExecutionContext sql = new SqlExecutionContext(context(), request().build(), "QUERY",
                "datasource", "configured-datasource", "MYSQL");
        sql.requireMatchingExecutionSchema("catalog", null);
        assertEquals(new ExecutionSchemaConstraint("catalog", null), sql.executionSchemaConstraint());
        assertThrows(IllegalArgumentException.class, () -> sql.requireMatchingExecutionSchema(null, null));
    }

    @Test
    void shouldPassEffectiveSqlToActionBeforeExecution() throws Exception {
        try (PluginManager manager = manager()) {
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, context(), request().build(), "QUERY", observer, (effective, response) -> {
                assertEquals("select 2", effective.getSql());
                response.onCompleted();
            });
            verify(observer).onCompleted();
            verify(observer, never()).onError(any());
        }
    }

    @Test
    void listenerOnlyDoesNotRejectMismatchedDatasource() throws Exception {
        List<RequestCompletion> completions = new ArrayList<>();
        class ListenerPlugin implements OjpPlugin, RequestCompletionListener {
            public String id() { return "listener"; }
            public String version() { return "1"; }
            public int apiMajorVersion() { return API_MAJOR_VERSION; }
            public void initialize(Map<String, String> config) { }
            public void shutdown() { }
            public void onRequestCompleted(RequestCompletion completion) { completions.add(completion); }
        }
        try (PluginManager manager = PluginManager.start(List.of(new ListenerPlugin()),
                List.of(new PluginConfiguration("listener", true, 0, Set.of(), Map.of())))) {
            ActionContext actionContext = context();
            SessionManager sessionManager = mock(SessionManager.class);
            Session session = mock(Session.class);
            when(actionContext.getSessionManager()).thenReturn(sessionManager);
            when(sessionManager.getSession(any())).thenReturn(session);
            when(session.getConnectionHash()).thenReturn("datasource");
            StatementRequest request = request().setSession(SessionInfo.newBuilder()
                    .setConnHash("different").setSessionUUID("session")).build();
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, actionContext, request, "QUERY", observer, (effective, response) -> {
                assertEquals(request, effective);
                response.onCompleted();
            });
            verify(observer).onCompleted();
            verify(observer, never()).onError(any());
            assertEquals(1, completions.size());
            assertEquals("datasource", completions.get(0).datasourceId());
            Context.CancellableContext cancelled = Context.current().withCancellation();
            cancelled.cancel(null);
            StreamObserver<OpResult> cancelledObserver = mock(StreamObserver.class);
            cancelled.run(() -> SqlRequestProcessor.execute(manager, actionContext, request, "QUERY",
                    cancelledObserver, (effective, response) -> response.onCompleted()));
            verify(cancelledObserver).onCompleted();
            verify(cancelledObserver, never()).onError(any());
            assertEquals(2, completions.size());
            StatementRequest unusualQuery = request.toBuilder().addProperties(PropertyEntry.newBuilder()
                    .setKey(CommonConstants.STATEMENT_AUTO_GENERATED_KEYS_KEY).setStringValue("not-an-integer")).build();
            StreamObserver<OpResult> unusualObserver = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, actionContext, unusualQuery, "QUERY", unusualObserver,
                    (effective, response) -> response.onCompleted());
            verify(unusualObserver).onCompleted();
            IllegalStateException failure = new IllegalStateException("operation failure");
            StreamObserver<OpResult> failureObserver = mock(StreamObserver.class);
            assertSame(failure, assertThrows(IllegalStateException.class, () ->
                    SqlRequestProcessor.execute(manager, actionContext, request, "QUERY", failureObserver,
                            (effective, response) -> { throw failure; })));
            verify(failureObserver, never()).onError(any());
            StreamObserver<OpResult> requiredObserver = mock(StreamObserver.class);
            AtomicInteger executions = new AtomicInteger();
            SqlRequestProcessor.execute(manager, actionContext, request, "QUERY", requiredObserver, true,
                    (effective, response) -> executions.incrementAndGet());
            verify(requiredObserver).onError(any());
            assertEquals(0, executions.get());
            assertEquals(4, completions.size());
            assertFalse(completions.get(3).successful());
        }
    }

    @Test
    void shouldRejectRewritesWithParametersOrPreviouslyPreparedStatement() throws Exception {
        try (PluginManager manager = manager()) {
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            AtomicInteger executions = new AtomicInteger();
            SqlRequestProcessor.execute(manager, context(), request().addParameters(ParameterProto.getDefaultInstance()).build(),
                    "QUERY", observer, (effective, response) -> executions.incrementAndGet());
            verify(observer).onError(any());
            StreamObserver<OpResult> secondObserver = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, context(), request().setStatementUUID("statement").build(),
                    "UPDATE", secondObserver, (effective, response) -> executions.incrementAndGet());
            verify(secondObserver).onError(any());
            StreamObserver<OpResult> generatedKeysObserver = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, context(), request()
                            .addProperties(PropertyEntry.newBuilder()
                                    .setKey(CommonConstants.STATEMENT_AUTO_GENERATED_KEYS_KEY)
                                    .setIntValue(java.sql.Statement.RETURN_GENERATED_KEYS)).build(),
                    "UPDATE", generatedKeysObserver, (effective, response) -> executions.incrementAndGet());
            verify(generatedKeysObserver).onError(any());
            assertEquals(0, executions.get());
        }
    }

    @Test
    void shouldAllowRegularStatementWhenInterceptorIsConfigured() throws Exception {
        TestInterceptorPlugin plugin = new TestInterceptorPlugin("observer", (context, chain) -> chain.proceed());
        try (PluginManager manager = PluginManager.start(List.of(plugin),
                List.of(new PluginConfiguration("observer", true, 0, Set.of(), Map.of())))) {
            SessionManager sessionManager = mock(SessionManager.class);
            when(sessionManager.getStatement(any(), any())).thenReturn(mock(Statement.class));
            ActionContext actionContext = context();
            when(actionContext.getSessionManager()).thenReturn(sessionManager);
            StatementRequest statementRequest = request()
                    .setSession(SessionInfo.newBuilder().setConnHash("datasource").setSessionUUID("session"))
                    .setStatementUUID("statement")
                    .setSql("UPDATE sample SET value = 1")
                    .build();
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            AtomicInteger executions = new AtomicInteger();

            SqlRequestProcessor.execute(manager, actionContext, statementRequest, "UPDATE", observer,
                    (effective, response) -> {
                        executions.incrementAndGet();
                        response.onCompleted();
                    });

            assertEquals(1, executions.get());
            verify(observer).onCompleted();
            verify(observer, never()).onError(any());
        }
    }

    @Test
    void shouldRejectPreparedStatementWhenRequestSqlDoesNotMatch() throws Exception {
        TestInterceptorPlugin plugin = new TestInterceptorPlugin("observer", (context, chain) -> chain.proceed());
        try (PluginManager manager = PluginManager.start(List.of(plugin),
                List.of(new PluginConfiguration("observer", true, 0, Set.of(), Map.of())))) {
            SessionManager sessionManager = mock(SessionManager.class);
            when(sessionManager.getPreparedStatement(any(), any()))
                    .thenReturn(mock(PreparedStatement.class));
            when(sessionManager.getPreparedStatementSql(any(), any()))
                    .thenReturn("UPDATE sample SET value = ?");
            ActionContext actionContext = context();
            when(actionContext.getSessionManager()).thenReturn(sessionManager);
            StatementRequest statementRequest = request()
                    .setSession(SessionInfo.newBuilder().setConnHash("datasource").setSessionUUID("session"))
                    .setStatementUUID("statement")
                    .setSql("UPDATE other_table SET value = ?")
                    .build();
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            AtomicInteger executions = new AtomicInteger();

            SqlRequestProcessor.execute(manager, actionContext, statementRequest, "UPDATE", observer,
                    (effective, response) -> executions.incrementAndGet());

            assertEquals(0, executions.get());
            verify(observer).onError(any());
            verify(observer, never()).onCompleted();
        }
    }

    @Test
    void shouldRejectUnknownStatementUuidWhenInterceptorIsConfigured() throws Exception {
        TestInterceptorPlugin plugin = new TestInterceptorPlugin("observer", (context, chain) -> chain.proceed());
        try (PluginManager manager = PluginManager.start(List.of(plugin),
                List.of(new PluginConfiguration("observer", true, 0, Set.of(), Map.of())))) {
            SessionManager sessionManager = mock(SessionManager.class);
            ActionContext actionContext = context();
            when(actionContext.getSessionManager()).thenReturn(sessionManager);
            StatementRequest statementRequest = request()
                    .setSession(SessionInfo.newBuilder().setConnHash("datasource").setSessionUUID("session"))
                    .setStatementUUID("unknown")
                    .setSql("UPDATE sample SET value = 1")
                    .build();
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            AtomicInteger executions = new AtomicInteger();

            SqlRequestProcessor.execute(manager, actionContext, statementRequest, "UPDATE", observer,
                    (effective, response) -> executions.incrementAndGet());

            assertEquals(0, executions.get());
            verify(observer).onError(any());
            verify(observer, never()).onCompleted();
        }
    }

    @Test
    void shouldNotAllowRewritesToIntroduceOrRemoveParameterMarkers() throws Exception {
        class MarkerPlugin implements OjpPlugin, RequestInterceptor {
            public String id() { return "markers"; }
            public String version() { return "1"; }
            public int apiMajorVersion() { return API_MAJOR_VERSION; }
            public void initialize(Map<String, String> config) { }
            public void shutdown() { }
            public void intercept(RequestContext request, InterceptorChain chain) throws Exception {
                SqlRequestContext sql = (SqlRequestContext) request;
                if (sql.originalSql().contains("?")) {
                    assertFalse(sql.canReplaceSql());
                    assertThrows(IllegalArgumentException.class, () -> sql.replaceSql("select 1"));
                } else {
                    assertThrows(IllegalArgumentException.class, () -> sql.replaceSql("select ?"));
                }
                chain.proceed();
            }
        }
        try (PluginManager manager = PluginManager.start(List.of(new MarkerPlugin()),
                List.of(new PluginConfiguration("markers", true, 0, Set.of(), Map.of())))) {
            for (String original : List.of("select ?", "select 1")) {
                StreamObserver<OpResult> observer = mock(StreamObserver.class);
                SqlRequestProcessor.execute(manager, context(), request().setSql(original).build(), "QUERY",
                        observer, (effective, response) -> {
                            assertEquals(original, effective.getSql());
                            response.onCompleted();
                        });
                verify(observer).onCompleted();
            }
        }
    }

    @Test
    void shouldNotSendSecondTerminalResponseIfActionThrowsAfterCompletion() throws Exception {
        try (PluginManager manager = manager()) {
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, context(), request().build(), "QUERY", observer, (effective, response) -> {
                response.onCompleted();
                throw new IllegalStateException("late failure");
            });
            verify(observer).onCompleted();
            verify(observer, never()).onError(any());
        }
    }

    @Test
    void shouldRejectNonfatalInterceptorErrorBeforeExecution() throws Exception {
        class ErrorPlugin implements OjpPlugin, RequestInterceptor {
            public String id() { return "error"; }
            public String version() { return "1"; }
            public int apiMajorVersion() { return API_MAJOR_VERSION; }
            public void initialize(Map<String, String> config) { }
            public void shutdown() { }
            public void intercept(RequestContext context, InterceptorChain chain) {
                throw new AssertionError("plugin failure");
            }
        }
        try (PluginManager manager = PluginManager.start(List.of(new ErrorPlugin()),
                List.of(new PluginConfiguration("error", true, 0, Set.of(), Map.of())))) {
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            AtomicInteger executions = new AtomicInteger();
            SqlRequestProcessor.execute(manager, context(), request().build(), "UPDATE", observer,
                    (effective, response) -> executions.incrementAndGet());
            verify(observer).onError(any());
            verify(observer, never()).onCompleted();
            assertEquals(0, executions.get());
        }
    }

    @Test
    void shouldNotSendSecondTerminalResponseIfActionThrowsNonfatalErrorAfterCompletion() throws Exception {
        try (PluginManager manager = manager()) {
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, context(), request().build(), "UPDATE", observer, (effective, response) -> {
                response.onCompleted();
                throw new AssertionError("late failure");
            });
            verify(observer).onCompleted();
            verify(observer, never()).onError(any());
        }
    }

    @Test
    void listenerOnlyPluginObservesEachTerminalResponseOnceWithoutChangingIt() throws Exception {
        List<RequestCompletion> events = new ArrayList<>();
        class Listener implements OjpPlugin, RequestCompletionListener {
            public String id() { return "listener"; }
            public String version() { return "1"; }
            public int apiMajorVersion() { return API_MAJOR_VERSION; }
            public void initialize(Map<String, String> config) { }
            public void shutdown() { }
            public void onRequestCompleted(RequestCompletion event) {
                events.add(event);
                throw new IllegalStateException("listener failure");
            }

        }
        try (PluginManager manager = PluginManager.start(List.of(new Listener()),
                List.of(new PluginConfiguration("listener", true, 0, Set.of(), Map.of())))) {
            StreamObserver<OpResult> success = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, context(), request().build(), "QUERY", success, (effective, response) -> {
                response.onCompleted();
                response.onError(new IllegalStateException("duplicate"));
            });
            verify(success).onCompleted();
            verify(success, never()).onError(any());
            assertEquals(1, events.size());
            assertEquals(true, events.get(0).successful());
            assertEquals("QUERY", events.get(0).requestType());

            StreamObserver<OpResult> failure = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, context(), request().build(), "UPDATE", failure,
                    (effective, response) -> response.onError(new IllegalStateException("database failure")));
            verify(failure).onError(any());
            assertEquals(2, events.size());
            assertEquals(false, events.get(1).successful());
        }
    }

    @Test
    void nonfatalListenerErrorCannotChangeSuccessfulResponse() throws Exception {
        class Listener implements OjpPlugin, RequestCompletionListener {
            public String id() { return "error-listener"; }
            public String version() { return "1"; }
            public int apiMajorVersion() { return API_MAJOR_VERSION; }
            public void initialize(Map<String, String> config) { }
            public void shutdown() { }
            public void onRequestCompleted(RequestCompletion event) { throw new AssertionError("listener failed"); }
        }
        try (PluginManager manager = PluginManager.start(List.of(new Listener()),
                List.of(new PluginConfiguration("error-listener", true, 0, Set.of(), Map.of())))) {
            StreamObserver<OpResult> observer = mock(StreamObserver.class);
            SqlRequestProcessor.execute(manager, context(), request().build(), "QUERY", observer,
                    (effective, response) -> response.onCompleted());
            verify(observer).onCompleted();
            verify(observer, never()).onError(any());
        }
    }

    @Test
    void shouldNotExecuteAfterClientCancellation() throws Exception {
        try (PluginManager manager = manager()) {
            Context.CancellableContext cancelled = Context.current().withCancellation();
            cancelled.cancel(null);
            Context previous = cancelled.attach();
            try {
                StreamObserver<OpResult> observer = mock(StreamObserver.class);
                AtomicInteger executions = new AtomicInteger();
                SqlRequestProcessor.execute(manager, context(), request().build(), "UPDATE", observer,
                        (effective, response) -> executions.incrementAndGet());
                assertEquals(0, executions.get());
                verify(observer).onError(any());
            } finally {
                cancelled.detach(previous);
            }
        }
    }
}
