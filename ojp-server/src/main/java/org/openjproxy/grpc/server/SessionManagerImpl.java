package org.openjproxy.grpc.server;

import com.openjproxy.grpc.SessionInfo;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.openjproxy.grpc.server.cache.CacheConfiguration;
import org.openjproxy.extension.ResultSetLifecycleEvent;

import javax.sql.DataSource;
import javax.sql.XAConnection;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

@Slf4j
public class SessionManagerImpl implements SessionManager {

    private static final String PREPARED_SQL_PREFIX = "org.openjproxy.prepared-sql:";
    private Map<String, String> connectionHashMap = new ConcurrentHashMap<>();
    private Map<String, Session> sessionMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, AtomicInteger>> clientRefCounts = new ConcurrentHashMap<>();
    private final Map<String, CacheConfiguration> cacheConfigurationMap;
    private volatile BiConsumer<SessionInfo, Boolean> sessionLifecycleObserver;
    private volatile ResultSetLifecycleObserver resultSetLifecycleObserver;
    private volatile boolean trackPreparedStatementSql;
    private final Map<String, Map<String, EnumSet<ResultSetLifecycleEvent.Kind>>> resultSetEvents =
            new ConcurrentHashMap<>();

    /**
     * Default constructor - no cache configuration support.
     * Used for backward compatibility with existing code.
     */
    public SessionManagerImpl() {
        this(null);
    }

    /**
     * Constructor with cache configuration map.
     *
     * @param cacheConfigurationMap Map of connection hash to cache configuration (can be null)
     */
    public SessionManagerImpl(Map<String, CacheConfiguration> cacheConfigurationMap) {
        this.cacheConfigurationMap = cacheConfigurationMap;
    }

    @Override
    public void setSessionLifecycleObserver(BiConsumer<SessionInfo, Boolean> observer) {
        this.sessionLifecycleObserver = observer;
    }

    @Override
    public void setResultSetLifecycleObserver(ResultSetLifecycleObserver observer) {
        resultSetLifecycleObserver = observer;
        if (observer == null) {
            resultSetEvents.clear();
        }
    }

    private void notifyResultSetLifecycle(SessionInfo session, String id, ResultSetLifecycleEvent.Kind kind) {
        ResultSetLifecycleObserver observer = resultSetLifecycleObserver;
        if (observer != null) {
            try {
                observer.onEvent(session, id, kind);
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable exception) {
                log.warn("Result-set lifecycle observer failed", exception);
            }
        }
    }

    // Registration must share the session monitor used by termination and XA operations.
    @SuppressWarnings("java:S2445")
    private SessionInfo registerSession(Session session) {
        SessionInfo info = session.getSessionInfo();
        if (sessionLifecycleObserver == null) {
            sessionMap.put(session.getSessionUUID(), session);
            return info;
        }
        synchronized (session) {
            sessionMap.put(session.getSessionUUID(), session);
            notifySessionLifecycle(info, true);
        }
        return info;
    }

    private void notifySessionLifecycle(SessionInfo session, boolean created) {
        BiConsumer<SessionInfo, Boolean> observer = sessionLifecycleObserver;
        if (observer != null) {
            try {
                observer.accept(session, created);
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable exception) {
                log.warn("Session lifecycle observer failed", exception);
            }
        }
    }

    @Override
    public void registerClientUUID(String connectionHash, String clientUUID) {
        log.debug("Registering client uuid {}", clientUUID);
        this.connectionHashMap.put(clientUUID, connectionHash);
        clientRefCounts.computeIfAbsent(connectionHash, k -> new ConcurrentHashMap<>())
            .compute(clientUUID, (k, v) -> {
                if (v == null) {
                    return new AtomicInteger(1);
                }
                v.incrementAndGet();
                return v;
            });
    }

    @Override
    public void deregisterClientUUID(String connectionHash, String clientUUID) {
        ConcurrentHashMap<String, AtomicInteger> perConnHash = clientRefCounts.get(connectionHash);
        if (perConnHash == null) {
            return;
        }
        perConnHash.compute(clientUUID, (k, v) -> {
            if (v == null) {
                return null;
            }
            return v.decrementAndGet() <= 0 ? null : v;
        });
        if (perConnHash.isEmpty()) {
            clientRefCounts.remove(connectionHash, perConnHash);
        }
    }

    @Override
    public int getClientCount(String connectionHash) {
        ConcurrentHashMap<String, AtomicInteger> perConnHash = clientRefCounts.get(connectionHash);
        // Return 1 as default: assume at least one client for fair-share calculation
        return (perConnHash == null || perConnHash.isEmpty()) ? 1 : perConnHash.size();
    }

    @Override
    public SessionInfo createSession(String clientUUID, Connection connection) {
        log.debug("Create session for client uuid {}", clientUUID);
        String connectionHash = connectionHashMap.get(clientUUID);
        CacheConfiguration cacheConfig = getCacheConfiguration(connectionHash);
        Session session = new Session(connection, connectionHash, clientUUID, false, null, cacheConfig);
        log.debug("Session {} created for client uuid {}", session.getSessionUUID(), clientUUID);
        return registerSession(session);
    }

    @Override
    public SessionInfo createSession(String clientUUID, String connHash, Connection connection) {
        log.info("Create session for client uuid {} with connHash {}", clientUUID, connHash);
        CacheConfiguration cacheConfig = getCacheConfiguration(connHash);
        Session session = new Session(connection, connHash, clientUUID, false, null, cacheConfig);
        log.info("Session {} created for client uuid {}", session.getSessionUUID(), clientUUID);
        return registerSession(session);
    }

    @Override
    public SessionInfo createSession(String clientUUID, DataSource primaryDataSource, DataSource replicaDataSource) {
        log.info("Create lazy dual-datasource session for client uuid {}", clientUUID);
        String connectionHash = connectionHashMap.get(clientUUID);
        CacheConfiguration cacheConfig = getCacheConfiguration(connectionHash);
        Session session = new Session(primaryDataSource, replicaDataSource, connectionHash, clientUUID, cacheConfig);
        log.info("Lazy session {} created for client uuid {}", session.getSessionUUID(), clientUUID);
        return registerSession(session);
    }

    @Override
    public SessionInfo createSession(String clientUUID, String connHash, DataSource primaryDataSource, DataSource replicaDataSource) {
        log.info("Create lazy dual-datasource session for client uuid {} with connHash {}", clientUUID, connHash);
        CacheConfiguration cacheConfig = getCacheConfiguration(connHash);
        Session session = new Session(primaryDataSource, replicaDataSource, connHash, clientUUID, cacheConfig);
        log.info("Lazy session {} created for client uuid {}", session.getSessionUUID(), clientUUID);
        return registerSession(session);
    }

    @Override
    public SessionInfo createXASession(String clientUUID, Connection connection, XAConnection xaConnection) {
        log.debug("Create XA session for client uuid {}", clientUUID);
        String connectionHash = connectionHashMap.get(clientUUID);
        CacheConfiguration cacheConfig = getCacheConfiguration(connectionHash);
        Session session = new Session(connection, connectionHash, clientUUID, true, xaConnection, cacheConfig);
        log.debug("XA Session {} created for client uuid {}", session.getSessionUUID(), clientUUID);
        return registerSession(session);
    }

    @Override
    public SessionInfo createDeferredXASession(String clientUUID, String connectionHash) {
        log.debug("Create deferred XA session for client uuid {}", clientUUID);
        CacheConfiguration cacheConfig = getCacheConfiguration(connectionHash);
        // Create session without XAConnection - will be bound later via bindXAConnection()
        Session session = new Session(null, connectionHash, clientUUID, true, null, cacheConfig);
        log.debug("Deferred XA Session {} created for client uuid {}", session.getSessionUUID(), clientUUID);
        return registerSession(session);
    }

    /**
     * Retrieves cache configuration for the given connection hash.
     * Returns null if no configuration is found or if cache configuration map is not set.
     *
     * @param connectionHash the connection hash
     * @return the cache configuration, or null if not found
     */
    private CacheConfiguration getCacheConfiguration(String connectionHash) {
        if (cacheConfigurationMap == null || connectionHash == null) {
            return null;
        }
        return cacheConfigurationMap.get(connectionHash);
    }

    @Override
    public Session getSession(SessionInfo sessionInfo) {
        return this.sessionMap.get(sessionInfo.getSessionUUID());
    }

    @Override
    public Connection getConnection(SessionInfo sessionInfo) {
        log.debug("Getting a connection for session {}", sessionInfo.getSessionUUID());
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        return session != null ? session.getConnection() : null;
    }

    @Override
    public String registerResultSet(SessionInfo sessionInfo, ResultSet rs) {
        String uuid = UUID.randomUUID().toString();
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        if (resultSetLifecycleObserver == null) {
            session.addResultSet(uuid, rs);
            return uuid;
        }
        synchronized (session) {
            if (sessionMap.get(sessionInfo.getSessionUUID()) != session) {
                throw new IllegalStateException("Session is closed");
            }
            session.addResultSet(uuid, rs);
            resultSetEvents.computeIfAbsent(sessionInfo.getSessionUUID(), ignored -> new HashMap<>())
                    .put(uuid, EnumSet.of(ResultSetLifecycleEvent.Kind.REGISTERED));
            notifyResultSetLifecycle(session.getSessionInfo(), uuid, ResultSetLifecycleEvent.Kind.REGISTERED);
            if (resultSetLifecycleObserver == null) {
                resultSetEvents.remove(sessionInfo.getSessionUUID());
            }
        }
        return uuid;
    }

    @Override
    public void resultSetExhausted(SessionInfo session, String resultSetId) {
        markResultSetLifecycle(session, resultSetId, ResultSetLifecycleEvent.Kind.EXHAUSTED);
    }

    @Override
    public void resultSetExplicitlyClosed(SessionInfo session, String resultSetId) {
        markResultSetLifecycle(session, resultSetId, ResultSetLifecycleEvent.Kind.EXPLICIT_CLOSE_SUCCEEDED);
    }

    private void markResultSetLifecycle(SessionInfo info, String id, ResultSetLifecycleEvent.Kind kind) {
        if (resultSetLifecycleObserver == null) {
            return;
        }
        Session session = sessionMap.get(info.getSessionUUID());
        if (session == null) {
            return;
        }
        synchronized (session) {
            Map<String, EnumSet<ResultSetLifecycleEvent.Kind>> events = resultSetEvents.get(info.getSessionUUID());
            EnumSet<ResultSetLifecycleEvent.Kind> state = events == null ? null : events.get(id);
            if (state != null && state.add(kind)) {
                notifyResultSetLifecycle(session.getSessionInfo(), id, kind);
            }
        }
    }

    @Override
    public ResultSet getResultSet(SessionInfo sessionInfo, String uuid) {
        return this.sessionMap.get(sessionInfo.getSessionUUID()).getResultSet(uuid);
    }

    @Override
    public String registerStatement(SessionInfo sessionInfo, Statement stmt) {
        String uuid = UUID.randomUUID().toString();
        this.sessionMap.get(sessionInfo.getSessionUUID()).addStatement(uuid, stmt);
        return uuid;
    }

    @Override
    public Statement getStatement(SessionInfo sessionInfo, String uuid) {
        return this.sessionMap.get(sessionInfo.getSessionUUID()).getStatement(uuid);
    }

    @Override
    public String registerPreparedStatement(SessionInfo sessionInfo, PreparedStatement ps) {
        return registerPreparedStatement(sessionInfo, ps, null);
    }

    @Override
    public String registerPreparedStatement(SessionInfo sessionInfo, PreparedStatement ps, String sql) {
        String uuid = UUID.randomUUID().toString();
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        session.addPreparedStatement(uuid, ps);
        if (trackPreparedStatementSql && sql != null) {
            session.addAttr(PREPARED_SQL_PREFIX + uuid, sql);
        }
        return uuid;
    }

    @Override
    public void setPreparedStatementSqlTracking(boolean enabled) {
        trackPreparedStatementSql = enabled;
    }

    @Override
    public String getPreparedStatementSql(SessionInfo sessionInfo, String uuid) {
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        return session == null ? null : (String) session.getAttr(PREPARED_SQL_PREFIX + uuid);
    }

    @Override
    public PreparedStatement getPreparedStatement(SessionInfo sessionInfo, String uuid) {
        return this.sessionMap.get(sessionInfo.getSessionUUID()).getPreparedStatement(uuid);
    }

    @Override
    public String registerCallableStatement(SessionInfo sessionInfo, CallableStatement cs) {
        String uuid = UUID.randomUUID().toString();
        this.sessionMap.get(sessionInfo.getSessionUUID()).addCallableStatement(uuid, cs);
        return uuid;
    }

    @Override
    public CallableStatement getCallableStatement(SessionInfo sessionInfo, String uuid) {
        return this.sessionMap.get(sessionInfo.getSessionUUID()).getCallableStatement(uuid);
    }

    @Override
    public void registerLob(SessionInfo sessionInfo, Object lob, String lobUuid) {
        log.debug("Registering LOB with UUID {} for session {}", lobUuid, sessionInfo.getSessionUUID());
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        if (session == null) {
            log.error("Attempting to register LOB {} on null session {}", lobUuid, sessionInfo.getSessionUUID());
            throw new RuntimeException("Session not found: " + sessionInfo.getSessionUUID());
        }
        session.addLob(lobUuid, lob);
    }

    @Override
    public <T> T getLob(SessionInfo sessionInfo, String uuid) {
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        if (session == null) {
            log.error("Attempting to get LOB {} from null session {}", uuid, sessionInfo.getSessionUUID());
            return null;
        }
        T lob = (T) session.getLob(uuid);
        if (lob == null) {
            log.warn("LOB with UUID {} not found in session {}", uuid, sessionInfo.getSessionUUID());
        }
        return lob;
    }

    @Override
    public Collection<Object> getLobs(SessionInfo sessionInfo) {
        return (Collection<Object>) this.sessionMap.get(sessionInfo.getSessionUUID()).getAllLobs();
    }

    @Override
    public void releaseLobs(SessionInfo sessionInfo, Collection<String> lobUuids) {
        if (sessionInfo == null || lobUuids == null || lobUuids.isEmpty()) {
            return;
        }
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        if (session == null) {
            return;
        }
        for (String uuid : lobUuids) {
            if (session.releaseLob(uuid)) {
                log.debug("Released LOB {} from session {}", uuid, sessionInfo.getSessionUUID());
            }
        }
    }

    @Override
    public void terminateSession(SessionInfo sessionInfo) throws SQLException {
        log.debug("Terminating session -> {}", sessionInfo.getSessionUUID());
        Session targetSession = this.sessionMap.get(sessionInfo.getSessionUUID());

        // Handle case where session doesn't exist on this server (multinode scenario)
        if (targetSession == null) {
            log.warn("Session {} not found on this server - may have been created on another server or already terminated",
                    sessionInfo.getSessionUUID());
            return;
        }

        synchronized (targetSession) {
            if (this.sessionMap.get(sessionInfo.getSessionUUID()) != targetSession) {
                return;
            }
            SessionInfo eventSession = sessionLifecycleObserver == null && resultSetLifecycleObserver == null
                    ? null : targetSession.getSessionInfo();
            try {
                if (!sessionInfo.getClientUUID().isEmpty()) {
                    deregisterClientUUID(sessionInfo.getConnHash(), sessionInfo.getClientUUID());
                }

                try {
                    // Roll back dangling local transactions using the physical connection state.
                    // XA branches must be completed through XAResource, not JDBC rollback.
                    if (!targetSession.isXA() && !targetSession.getConnection().getAutoCommit()) {
                        log.debug("Rolling back active transaction on session termination");
                        targetSession.getConnection().rollback();
                    }
                } finally {
                    targetSession.terminate();
                }
            } finally {
                if (this.sessionMap.remove(sessionInfo.getSessionUUID(), targetSession)) {
                    Map<String, EnumSet<ResultSetLifecycleEvent.Kind>> events = resultSetLifecycleObserver == null
                            ? null : resultSetEvents.remove(sessionInfo.getSessionUUID());
                    if (events != null && eventSession != null) {
                        for (String id : events.keySet()) {
                            notifyResultSetLifecycle(eventSession, id, ResultSetLifecycleEvent.Kind.REMOVED);
                        }
                    }
                    if (eventSession != null) {
                        notifySessionLifecycle(eventSession, false);
                    }
                }
            }
        }
    }

    @SneakyThrows
    @Override
    public void waitLobStreamsConsumption(SessionInfo sessionInfo) {
        log.debug("Check if there are any binary stream lobs in session");
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        List<LobDataBlocksInputStream> binaryStreamsLobs = session.getAllLobs().stream()
                .filter((o) -> o instanceof LobDataBlocksInputStream)
                .map(LobDataBlocksInputStream.class::cast).toList();
        log.debug("{} binary stream lobs found ", binaryStreamsLobs.size());
        for (LobDataBlocksInputStream lob : binaryStreamsLobs) {
            log.debug("Verifying that lob {} is fully consumed.", lob.getUuid());
            while (!lob.getFullyConsumed().get()) {
                Thread.sleep(10);
            }
            log.debug("Lob {} fully consumed.", lob.getUuid());
            //During postgres tests it was found out that if the update is executed immediately after the lob injection
            //the lob is not yet set in the prepared statement, this thread sleep currently is required as per there is
            // no way to be sure that the prepared statement is ready, as this only affects Binary streams (not blobs or
            // clobs), the MVP will use this solution.
            // TODO attempt reengineering.
            Thread.sleep(100);
            log.debug("Binary stream lob finished");
        }
    }

    @Override
    public void registerAttr(SessionInfo sessionInfo, String key, Object value) {
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        session.addAttr(key, value);
    }

    @Override
    public Object getAttr(SessionInfo sessionInfo, String key) {
        Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
        return session.getAttr(key);
    }

    @Override
    public void updateSessionActivity(SessionInfo sessionInfo) {
        if (sessionInfo != null && sessionInfo.getSessionUUID() != null && !sessionInfo.getSessionUUID().isEmpty()) {
            Session session = this.sessionMap.get(sessionInfo.getSessionUUID());
            if (session != null) {
                session.updateActivity();
            }
        }
    }

    @Override
    public Collection<Session> getAllSessions() {
        return this.sessionMap.values();
    }

}
