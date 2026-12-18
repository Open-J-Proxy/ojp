package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.SessionInfo;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.TransactionLifecycleEvent;
import org.openjproxy.extension.TransactionLifecycleListener;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.SessionManager;
import org.openjproxy.grpc.server.Session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class TransactionEventObserverTest {
    private static final class Listener implements OjpPlugin, TransactionLifecycleListener {
        private final String id;
        private final List<TransactionLifecycleEvent> events;
        private final boolean fail;

        private Listener(String id, List<TransactionLifecycleEvent> events, boolean fail) {
            this.id = id;
            this.events = events;
            this.fail = fail;
        }

        @Test
        void bypassesObservationWithoutListeners() {
            ActionContext context = mock(ActionContext.class);
            @SuppressWarnings("unchecked")
            StreamObserver<String> delegate = mock(StreamObserver.class);
            assertSame(delegate, TransactionEventObserver.observe(PluginManager.empty(), context,
                    SessionInfo.getDefaultInstance(), TransactionLifecycleEvent.Operation.ROLLBACK, delegate,
                    value -> new TransactionEventObserver.Outcome(null, true, null)));
            verifyNoMoreInteractions(context, delegate);
        }

        public String id() { return id; }
        public String version() { return "1"; }
        public int apiMajorVersion() { return API_MAJOR_VERSION; }
        public void initialize(Map<String, String> config) { }
        public void shutdown() { }
        public void onTransactionLifecycle(TransactionLifecycleEvent event) {
            if (fail) {
                throw new AssertionError("listener failed");
            }
            events.add(event);
        }
    }

    @Test
    void deliversOneScopedEventAndPreservesTerminalResponseDespiteListenerFailure() throws Exception {
        List<TransactionLifecycleEvent> events = new ArrayList<>();
        try (PluginManager manager = PluginManager.start(
                List.of(new Listener("failing", events, true), new Listener("healthy", events, false)),
                List.of(new PluginConfiguration("failing", true, 0, Set.of("production"), Map.of()),
                        new PluginConfiguration("healthy", true, 1, Set.of("production"), Map.of())))) {
            ActionContext context = mock(ActionContext.class);
            when(context.getSessionManager()).thenReturn(mock(SessionManager.class));
            when(context.getDatasourceNames()).thenReturn(Map.of("hash", "production", "other", "other"));
            SessionInfo session = SessionInfo.newBuilder().setConnHash("hash").setSessionUUID("session").build();
            @SuppressWarnings("unchecked")
            StreamObserver<String> delegate = mock(StreamObserver.class);
            StreamObserver<String> observer = TransactionEventObserver.observe(manager, context, session,
                    TransactionLifecycleEvent.Operation.XA_PREPARE, delegate,
                    value -> new TransactionEventObserver.Outcome(session, true, 3));
            observer.onNext("prepared");
            observer.onCompleted();
            observer.onCompleted();
            observer.onError(new IllegalStateException("duplicate"));
            observer.onNext("late");
            verify(delegate).onNext("prepared");
            verify(delegate, times(1)).onCompleted();
            verifyNoMoreInteractions(delegate);
            assertEquals(1, events.size());
            TransactionLifecycleEvent event = events.get(0);
            assertEquals(TransactionLifecycleEvent.Operation.XA_PREPARE, event.operation());
            assertEquals("hash", event.datasourceId());
            assertEquals("production", event.datasourceName());
            assertEquals("session", event.sessionId());
            assertTrue(event.successful());
            assertEquals(3, event.prepareResult().orElseThrow());

            SessionInfo other = session.toBuilder().setConnHash("other").build();
            assertSame(delegate, TransactionEventObserver.observe(manager, context, other,
                    TransactionLifecycleEvent.Operation.ROLLBACK, delegate,
                    value -> new TransactionEventObserver.Outcome(other, true, null)));
        }
    }

    @Test
    void preservesOriginalFailureAndReportsUnsuccessfulOutcome() throws Exception {
        List<TransactionLifecycleEvent> events = new ArrayList<>();
        try (PluginManager manager = PluginManager.start(List.of(new Listener("listener", events, false)),
                List.of(new PluginConfiguration("listener", true, 0, Set.of(), Map.of())))) {
            ActionContext context = mock(ActionContext.class);
            when(context.getSessionManager()).thenReturn(mock(SessionManager.class));
            when(context.getDatasourceNames()).thenReturn(Map.of("hash", "production"));
            SessionInfo session = SessionInfo.newBuilder().setConnHash("hash").setSessionUUID("session").build();
            @SuppressWarnings("unchecked")
            StreamObserver<String> delegate = mock(StreamObserver.class);
            StreamObserver<String> observer = TransactionEventObserver.observe(manager, context, session,
                    TransactionLifecycleEvent.Operation.COMMIT, delegate,
                    value -> new TransactionEventObserver.Outcome(session, true, null));
            RuntimeException failure = new RuntimeException("database failure");
            observer.onError(failure);
            verify(delegate).onError(failure);
            assertEquals(1, events.size());
            assertFalse(events.get(0).successful());
            assertTrue(events.get(0).prepareResult().isEmpty());
        }
    }

    @Test
    void reportsUnsuccessfulResponseAndUsesResponseSession() throws Exception {
        List<TransactionLifecycleEvent> events = new ArrayList<>();
        try (PluginManager manager = PluginManager.start(List.of(new Listener("listener", events, false)),
                List.of(new PluginConfiguration("listener", true, 0, Set.of(), Map.of())))) {
            ActionContext context = mock(ActionContext.class);
            when(context.getSessionManager()).thenReturn(mock(SessionManager.class));
            when(context.getDatasourceNames()).thenReturn(Map.of("hash", "production"));
            SessionInfo request = SessionInfo.newBuilder().setConnHash("hash").build();
            SessionInfo response = request.toBuilder().setSessionUUID("created").build();
            @SuppressWarnings("unchecked")
            StreamObserver<String> delegate = mock(StreamObserver.class);
            StreamObserver<String> observer = TransactionEventObserver.observe(manager, context, request,
                    TransactionLifecycleEvent.Operation.XA_START, delegate,
                    value -> new TransactionEventObserver.Outcome(response, false, null));
            observer.onNext("unsuccessful");
            observer.onCompleted();
            assertEquals(1, events.size());
            assertFalse(events.get(0).successful());
            assertEquals("created", events.get(0).sessionId());
        }
    }

    @Test
    void selectsListenerFromRegisteredSessionWithoutBlockingRollback() throws Exception {
        List<TransactionLifecycleEvent> events = new ArrayList<>();
        try (PluginManager manager = PluginManager.start(List.of(new Listener("listener", events, false)),
                List.of(new PluginConfiguration("listener", true, 0, Set.of("production"), Map.of())))) {
            ActionContext context = mock(ActionContext.class);
            SessionManager sessions = mock(SessionManager.class);
            Session actual = mock(Session.class);
            SessionInfo request = SessionInfo.newBuilder().setConnHash("untrusted").setSessionUUID("session").build();
            when(context.getSessionManager()).thenReturn(sessions);
            when(sessions.getSession(request)).thenReturn(actual);
            when(actual.getConnectionHash()).thenReturn("hash");
            when(context.getDatasourceNames()).thenReturn(Map.of("hash", "production"));
            @SuppressWarnings("unchecked")
            StreamObserver<String> delegate = mock(StreamObserver.class);
            StreamObserver<String> observer = TransactionEventObserver.observe(manager, context, request,
                    TransactionLifecycleEvent.Operation.ROLLBACK, delegate,
                    value -> new TransactionEventObserver.Outcome(request, true, null));
            observer.onNext("rolled back");
            observer.onCompleted();
            verify(delegate).onCompleted();
            assertEquals(1, events.size());
            assertEquals("hash", events.get(0).datasourceId());
            assertEquals("production", events.get(0).datasourceName());
        }
    }
}
