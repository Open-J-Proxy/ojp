package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.CallResourceRequest;
import com.openjproxy.grpc.CallResourceResponse;
import com.openjproxy.grpc.CallType;
import com.openjproxy.grpc.ResourceType;
import com.openjproxy.grpc.SqlErrorResponse;
import com.openjproxy.grpc.TargetCall;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.ResultSetLifecycleEvent;
import org.openjproxy.extension.ResultSetLifecycleListener;
import org.openjproxy.grpc.server.SessionManagerImpl;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.action.resource.CallResourceAction;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResultSetLifecycleTest {
    private record Listener(String id, List<ResultSetLifecycleEvent> events, boolean fail)
            implements OjpPlugin, ResultSetLifecycleListener {
        public String version() { return "1"; }
        public int apiMajorVersion() { return API_MAJOR_VERSION; }
        public void initialize(Map<String, String> config) { }
        public void shutdown() { }
        public void onResultSetLifecycle(ResultSetLifecycleEvent event) {
            if (fail) {
                throw new AssertionError("listener failed");
            }
            events.add(event);
        }
    }

    @Test
    void emitsScopedEventsOnceAndInRegistrationRemovalOrder() throws Exception {
        List<ResultSetLifecycleEvent> events = Collections.synchronizedList(new ArrayList<>());
        try (PluginManager plugins = PluginManager.start(
                List.of(new Listener("failing", events, true), new Listener("healthy", events, false)),
                List.of(new PluginConfiguration("failing", true, 0, Set.of("production"), Map.of()),
                        new PluginConfiguration("healthy", true, 1, Set.of("production"), Map.of())))) {
            SessionManagerImpl sessions = new SessionManagerImpl();
            sessions.setResultSetLifecycleObserver((session, resultSetId, kind) ->
                    plugins.notifyResultSetLifecycle(session.getConnHash().equals("hash") ? "production" : "other",
                            session.getConnHash(), session.getSessionUUID(), resultSetId, kind));
            Connection connection = mock(Connection.class);
            when(connection.getAutoCommit()).thenReturn(true);
            SessionInfo info = sessions.createSession("client", "hash", connection);
            String id = sessions.registerResultSet(info, mock(ResultSet.class));
            try (var workers = Executors.newFixedThreadPool(8)) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> tasks = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    tasks.add(workers.submit(() -> {
                        start.await();
                        sessions.resultSetExhausted(info, id);
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> task : tasks) {
                    task.get();
                }

            }
            sessions.resultSetExplicitlyClosed(info, id);
            sessions.resultSetExplicitlyClosed(info, id);
            sessions.terminateSession(info);
            sessions.resultSetExhausted(info, id);
            assertEquals(List.of(ResultSetLifecycleEvent.Kind.REGISTERED, ResultSetLifecycleEvent.Kind.EXHAUSTED,
                            ResultSetLifecycleEvent.Kind.EXPLICIT_CLOSE_SUCCEEDED, ResultSetLifecycleEvent.Kind.REMOVED),
                    events.stream().map(ResultSetLifecycleEvent::kind).toList());
            assertEquals(List.of(id, id, id, id), events.stream().map(ResultSetLifecycleEvent::resultSetId).toList());
            assertEquals("production", events.get(0).datasourceName());
            assertEquals(info.getSessionUUID(), events.get(0).sessionId());

            Connection other = mock(Connection.class);
            when(other.getAutoCommit()).thenReturn(true);
            SessionInfo ignored = sessions.createSession("client", "other", other);
            String otherId = sessions.registerResultSet(ignored, mock(ResultSet.class));
            sessions.resultSetExhausted(ignored, otherId);
            sessions.terminateSession(ignored);
            assertEquals(4, events.size());
        }
    }

    @Test
    void failedExplicitCloseDoesNotEmitSuccessOrMaskDatabaseError() throws Exception {
        List<ResultSetLifecycleEvent.Kind> events = new ArrayList<>();
        SessionManagerImpl sessions = new SessionManagerImpl();
        sessions.setResultSetLifecycleObserver((session, resultSetId, kind) -> events.add(kind));
        Connection connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(true);
        SessionInfo info = sessions.createSession("client", "hash", connection);
        ResultSet resultSet = mock(ResultSet.class);
        doThrow(new SQLException("close failed", "42000", 37)).when(resultSet).close();
        String id = sessions.registerResultSet(info, resultSet);
        ActionContext context = mock(ActionContext.class);
        when(context.getSessionManager()).thenReturn(sessions);
        when(context.getDbNameMap()).thenReturn(Map.of());
        @SuppressWarnings("unchecked")
        StreamObserver<CallResourceResponse> observer = mock(StreamObserver.class);
        CallResourceAction.getInstance().execute(context, CallResourceRequest.newBuilder().setSession(info)
                .setResourceType(ResourceType.RES_RESULT_SET).setResourceUUID(id)
                .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_CLOSE)).build(), observer);
        ArgumentCaptor<Throwable> failure = ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(failure.capture());
        verify(observer, never()).onCompleted();
        Metadata trailers = Status.trailersFromThrowable(failure.getValue());
        SqlErrorResponse sqlError = trailers.get(ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance()));
        assertEquals("42000", sqlError.getSqlState());
        assertEquals(37, sqlError.getVendorCode());
        sessions.terminateSession(info);
        assertEquals(List.of(ResultSetLifecycleEvent.Kind.REGISTERED, ResultSetLifecycleEvent.Kind.REMOVED), events);
    }

    @Test
    void concurrentExhaustionAndTerminationNeverNotifyAfterRemoval() throws Exception {
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        SessionManagerImpl sessions = new SessionManagerImpl();
        sessions.setResultSetLifecycleObserver((session, id, kind) -> events.add(id + "|" + kind));
        try (var workers = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 16; i++) {
                Connection connection = mock(Connection.class);
                when(connection.getAutoCommit()).thenReturn(true);
                SessionInfo info = sessions.createSession("client", "hash", connection);
                String id = sessions.registerResultSet(info, mock(ResultSet.class));
                CountDownLatch start = new CountDownLatch(1);
                Future<?> exhaustion = workers.submit(() -> {
                    start.await();
                    sessions.resultSetExhausted(info, id);
                    return null;
                });
                Future<?> removal = workers.submit(() -> {
                    start.await();
                    sessions.terminateSession(info);
                    return null;
                });
                start.countDown();
                exhaustion.get();
                removal.get();
                List<String> observed = events.stream().filter(event -> event.startsWith(id + "|")).toList();
                assertEquals(id + "|REGISTERED", observed.get(0));
                assertEquals(id + "|REMOVED", observed.get(observed.size() - 1));
                assertEquals(1, observed.stream().filter(event -> event.equals(id + "|REMOVED")).count());
            }
        }
    }
}
