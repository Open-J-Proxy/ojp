package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.SessionInfo;
import org.junit.jupiter.api.Test;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.SessionLifecycleEvent;
import org.openjproxy.extension.SessionLifecycleListener;
import org.openjproxy.grpc.server.SessionManagerImpl;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionLifecycleTest {
    private static final class Listener implements OjpPlugin, SessionLifecycleListener {
        private final String id;
        private final List<SessionLifecycleEvent> events;
        private final boolean fail;

        private Listener(String id, List<SessionLifecycleEvent> events, boolean fail) {
            this.id = id;
            this.events = events;
            this.fail = fail;
        }

        public String id() { return id; }
        public String version() { return "1"; }
        public int apiMajorVersion() { return API_MAJOR_VERSION; }
        public void initialize(Map<String, String> config) { }
        public void shutdown() { }
        public void onSessionLifecycle(SessionLifecycleEvent event) {
            if (fail) {
                throw new AssertionError("listener failed");
            }
            events.add(event);
        }
    }

    @Test
    void emitsScopedEventsExactlyOnceDespiteConcurrentTerminationAndListenerFailure() throws Exception {
        List<SessionLifecycleEvent> events = Collections.synchronizedList(new ArrayList<>());
        Listener failing = new Listener("failing", events, true);
        Listener healthy = new Listener("healthy", events, false);
        try (PluginManager plugins = PluginManager.start(List.of(failing, healthy), List.of(
                new PluginConfiguration("failing", true, 0, Set.of("production"), Map.of()),
                new PluginConfiguration("healthy", true, 1, Set.of("production"), Map.of())))) {
            assertTrue(plugins.hasSessionListeners());
            SessionManagerImpl sessions = new SessionManagerImpl();
            sessions.setSessionLifecycleObserver((session, created) -> plugins.notifySessionLifecycle(
                    session.getConnHash().equals("production-hash") ? "production" : "other",
                    session.getConnHash(), session.getSessionUUID(), session.getIsXA(), created));
            Connection connection = mock(Connection.class);
            when(connection.getAutoCommit()).thenReturn(true);
            SessionInfo info = sessions.createSession("client", "production-hash", connection);

            ExecutorService workers = Executors.newFixedThreadPool(8);
            CountDownLatch start = new CountDownLatch(1);
            try {
                List<Future<?>> tasks = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    tasks.add(workers.submit(() -> {
                        start.await();
                        sessions.terminateSession(info);
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> task : tasks) {
                    task.get();
                }
            } finally {
                workers.shutdownNow();
            }
            assertEquals(2, events.size());
            assertEquals(SessionLifecycleEvent.Kind.CREATED, events.get(0).kind());
            assertEquals(SessionLifecycleEvent.Kind.REMOVED, events.get(1).kind());
            assertEquals(info.getSessionUUID(), events.get(0).sessionId());
            assertEquals(info.getSessionUUID(), events.get(1).sessionId());
            assertEquals("production", events.get(0).datasourceName());
            verify(connection, times(1)).close();

            Connection other = mock(Connection.class);
            when(other.getAutoCommit()).thenReturn(true);
            SessionInfo ignored = sessions.createSession("client", "other-hash", other);
            sessions.terminateSession(ignored);
            assertEquals(2, events.size());

            SessionInfo xa = sessions.createDeferredXASession("client", "production-hash");
            sessions.terminateSession(xa);
            assertEquals(4, events.size());
            assertTrue(events.get(2).xa());
            assertTrue(events.get(3).xa());
        }
    }

    @Test
    void preservesRollbackFailureAndNotifiesRemovalAfterCleanup() throws Exception {
        List<SessionLifecycleEvent> events = new ArrayList<>();
        try (PluginManager plugins = PluginManager.start(List.of(new Listener("events", events, false)),
                List.of(new PluginConfiguration("events", true, 0, Set.of(), Map.of())))) {
            SessionManagerImpl sessions = new SessionManagerImpl();
            sessions.setSessionLifecycleObserver((session, created) -> plugins.notifySessionLifecycle(
                    "production", session.getConnHash(), session.getSessionUUID(), session.getIsXA(), created));
            Connection connection = mock(Connection.class);
            when(connection.getAutoCommit()).thenReturn(false);
            SQLException failure = new SQLException("rollback failed", "40001", 17);
            doThrow(failure).when(connection).rollback();
            SessionInfo info = sessions.createSession("client", "hash", connection);
            assertSame(failure, assertThrows(SQLException.class, () -> sessions.terminateSession(info)));
            verify(connection).close();
            assertEquals(List.of(SessionLifecycleEvent.Kind.CREATED, SessionLifecycleEvent.Kind.REMOVED),
                    events.stream().map(SessionLifecycleEvent::kind).toList());
        }
    }
}
