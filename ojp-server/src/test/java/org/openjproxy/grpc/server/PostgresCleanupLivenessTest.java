package org.openjproxy.grpc.server;

import com.openjproxy.grpc.ConnectionDetails;
import com.openjproxy.grpc.PropertyEntry;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.SessionTerminationStatus;
import com.openjproxy.grpc.SqlErrorResponse;
import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.StatementRequest;
import com.openjproxy.grpc.StatementServiceGrpc;
import com.openjproxy.grpc.StatementServiceGrpc.StatementServiceBlockingStub;
import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.utils.DriverLoader;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "enablePostgresLivenessTests", matches = "true")
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(25)
class PostgresCleanupLivenessTest {
    private static final int LIMIT = 8;
    private static final int FAST_SLOTS = 4;

    @BeforeAll
    static void shouldLoadPostgresDriver() {
        String drivers = System.getProperty("ojp.liveness.drivers");
        assertNotNull(drivers, "Set ojp.liveness.drivers to the directory containing PgJDBC");
        assertTrue(DriverLoader.loadDriversFromPath(drivers));
    }

    private enum CloseCase {
        OVERLAP, CUSTOM_WAIT, DISABLED_WAIT, DUPLICATE, CLIENT_CANCEL, DEADLINE, DISCONNECT, SERVER_TIMEOUT,
        BACKLOG_FULL, ROLLBACK_ERROR
    }

    @ParameterizedTest(name = "virtual threads = {0}, platform workers = {1}")
    @CsvSource({"false, 4", "false, 8", "false, 12", "true, 8"})
    void shouldReleaseSessionAndResumeWaitingQueriesWhenNormalRpcCapacityIsSaturated(boolean virtual, int workers)
            throws Exception {
        var options = Map.of("ojp.server.slowQuerySegregation.enabled", "true",
                "ojp.server.slowQuerySegregation.fastSlotTimeout", "12000",
                "ojp.server.slowQuerySegregation.idleTimeout", "30000",
                "ojp.telemetry.enabled", "false");
        var previous = new HashMap<String, String>();
        for (var option : options.entrySet()) {
            previous.put(option.getKey(), System.setProperty(option.getKey(), option.getValue()));
        }
        try {
            exercise(virtual, workers);
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    @ParameterizedTest(name = "virtual threads = {0}, close case = {1}")
    @CsvSource({"false, OVERLAP", "true, OVERLAP", "false, DUPLICATE", "true, DUPLICATE",
            "false, CUSTOM_WAIT", "true, CUSTOM_WAIT", "false, DISABLED_WAIT", "true, DISABLED_WAIT",
            "false, CLIENT_CANCEL", "true, CLIENT_CANCEL", "false, DEADLINE", "true, DEADLINE",
            "false, DISCONNECT", "true, DISCONNECT", "false, SERVER_TIMEOUT", "true, SERVER_TIMEOUT",
            "false, BACKLOG_FULL", "true, BACKLOG_FULL", "false, ROLLBACK_ERROR", "true, ROLLBACK_ERROR"})
    void shouldAccountForContendedTerminations(boolean virtual, CloseCase closeCase) throws Exception {
        var options = new HashMap<>(Map.of("ojp.server.slowQuerySegregation.enabled", "true",
                "ojp.server.slowQuerySegregation.idleTimeout", "30000", "ojp.telemetry.enabled", "false"));
        switch (closeCase) {
            case CUSTOM_WAIT, SERVER_TIMEOUT -> options.put("ojp.server.terminationAdmissionWaitMillis", "300");
            case CLIENT_CANCEL, DEADLINE, BACKLOG_FULL -> options.put("ojp.server.terminationAdmissionWaitMillis", "2500");
            case DISABLED_WAIT -> options.put("ojp.server.terminationAdmissionWaitMillis", "0");
            default -> { }
        }
        var previous = new HashMap<String, String>();
        options.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
        try {
            exerciseConcurrentTermination(virtual, closeCase);
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    private void exerciseConcurrentTermination(boolean virtual, CloseCase closeCase) throws Exception {
        var config = new ServerConfiguration();
        var sessions = new SessionManagerImpl();
        var parkedQueries = new LinkedBlockingQueue<StreamObserver<OpResult>>();
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondSubmitted = new CountDownLatch(1);
        var firstOwner = new AtomicReference<String>();
        var submittedOwner = Context.<Boolean>key("close-contender");
        var service = new StatementServiceImpl(sessions,
                new CircuitBreakerRegistry(config.getCircuitBreakerTimeout(), config.getCircuitBreakerThreshold()),
                config, new HashMap<>()) {
            @Override
            public void executeQuery(StatementRequest request, StreamObserver<OpResult> observer) {
                if ("park".equals(request.getSql())) {
                    parkedQueries.add(observer);
                } else {
                    super.executeQuery(request, observer);
                }
            }

            @Override
            public void terminateSession(SessionInfo request, StreamObserver<SessionTerminationStatus> observer) {
                if (!Boolean.TRUE.equals(submittedOwner.get()) && request.getSessionUUID().equals(firstOwner.get())) {
                    firstEntered.countDown();
                    try {
                        if (!releaseFirst.await(10, TimeUnit.SECONDS)) {
                            observer.onError(Status.INTERNAL.withDescription("test gate timed out").asRuntimeException());
                            return;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        observer.onError(Status.CANCELLED.asRuntimeException());
                        return;
                    }
                }
                super.terminateSession(request, observer);
                if (Boolean.TRUE.equals(submittedOwner.get())) secondSubmitted.countDown();
            }
        };
        var context = (ActionContext) readField(StatementServiceImpl.class, service, "actionContext");
        var throttle = ConcurrencyThrottleInterceptor.withTerminationBacklog(LIMIT, virtual ? Integer.MAX_VALUE : LIMIT,
                config.getTerminationAdmissionWaitMillis());
        var executor = virtual ? Executors.newVirtualThreadPerTaskExecutor() : Executors.newFixedThreadPool(LIMIT);
        var clients = Executors.newVirtualThreadPerTaskExecutor();
        var marker = Metadata.Key.of("x-close-contender", Metadata.ASCII_STRING_MARSHALLER);
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .executor(executor).addService(service).intercept(throttle).intercept(new ServerInterceptor() {
                    @Override
                    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                            Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                        if (headers.containsKey(marker)) {
                            return Contexts.interceptCall(
                                    Context.current().withValue(submittedOwner, true), call, headers, next);
                        }
                        return next.startCall(call, headers);
                    }
                }).build().start();
        var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try {
            var stub = StatementServiceGrpc.newBlockingStub(channel);
            var first = query(stub, connect(stub));
            var second = closeCase == CloseCase.DUPLICATE ? first : query(stub, connect(stub));
            firstOwner.set(first.getSessionUUID());
            if (closeCase == CloseCase.ROLLBACK_ERROR) {
                installRollbackFailure(sessions.getSession(second));
            }
            var pool = (HikariDataSource) context.getDatasourceMap().values().iterator().next();
            var slots = context.getAdmissionControlManagers().values().iterator().next().getSlotManager();
            var permits = (Semaphore) readField(slots, "fastOperationSemaphore");
            int owners = closeCase == CloseCase.DUPLICATE ? 1 : 2;
            assertEquals(owners, pool.getHikariPoolMXBean().getActiveConnections());
            assertEquals(owners, slots.getActiveFastOperations());
            assertEquals(FAST_SLOTS - owners, permits.availablePermits());
            assertEquals(owners, sessions.getAllSessions().size());

            // Keep normal RPCs admitted without blocking the worker that must reach the interceptor.
            var normalCalls = new ArrayList<Future<?>>();
            for (int i = 0; i < LIMIT - 1; i++) {
                normalCalls.add(clients.submit(() -> stub.withDeadlineAfter(10, TimeUnit.SECONDS)
                        .executeQuery(StatementRequest.newBuilder().setSession(first).setSql("park").build())
                        .forEachRemaining(ignored -> { })));
                await(() -> throttle.getCurrentInFlightRequests() == normalCalls.size(), "normal RPC never admitted");
            }
            var held = clients.submit(() -> terminate(stub, first));
            assertTrue(firstEntered.await(3, TimeUnit.SECONDS), "reserved termination did not enter");
            assertEquals(LIMIT, throttle.getCurrentInFlightRequests());

            var metadata = new Metadata();
            metadata.put(marker, "true");
            var contenderChannel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
            var contender = StatementServiceGrpc.newBlockingStub(contenderChannel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
            var pendingTerminations = (Queue<?>) readField(throttle, "pendingTerminations");
            try (var clientContext = Context.current().withCancellation()) {
                var secondClose = clients.submit(() -> clientContext.call(() -> contender
                        .withDeadlineAfter(closeCase == CloseCase.DEADLINE ? 600 : 3500, TimeUnit.MILLISECONDS)
                        .terminateSession(second)));
                if (closeCase != CloseCase.DISABLED_WAIT) {
                    assertTrue(secondSubmitted.await(2, TimeUnit.SECONDS), "second termination did not reach the server");
                    assertEquals(LIMIT, throttle.getCurrentInFlightRequests());
                }
                switch (closeCase) {
                    case OVERLAP, CUSTOM_WAIT, DUPLICATE -> {
                        releaseFirst.countDown();
                        held.get(3, TimeUnit.SECONDS);
                        assertTrue(secondClose.get(3, TimeUnit.SECONDS).getTerminated());
                    }
                    case BACKLOG_FULL -> {
                        var otherContenders = new ArrayList<Future<?>>();
                        for (int i = 1; i < LIMIT; i++) {
                            otherContenders.add(clients.submit(() -> terminate(contender, second)));
                        }
                        await(() -> pendingCount(throttle, pendingTerminations) == LIMIT, "backlog did not fill");
                        var rejection = assertThrows(StatusRuntimeException.class, () -> terminate(contender, second));
                        assertEquals(Status.Code.RESOURCE_EXHAUSTED, rejection.getStatus().getCode());
                        releaseFirst.countDown();
                        held.get(3, TimeUnit.SECONDS);
                        assertTrue(secondClose.get(3, TimeUnit.SECONDS).getTerminated());
                        for (var other : otherContenders) other.get(3, TimeUnit.SECONDS);
                    }
                    case ROLLBACK_ERROR -> {
                        releaseFirst.countDown();
                        held.get(3, TimeUnit.SECONDS);
                        var error = assertThrows(ExecutionException.class, () -> secondClose.get(3, TimeUnit.SECONDS));
                        assertEquals(Status.Code.INTERNAL, Status.fromThrowable(error.getCause()).getCode());
                        var trailers = Status.trailersFromThrowable(error.getCause());
                        assertNotNull(trailers);
                        var failure = trailers.get(ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance()));
                        assertNotNull(failure);
                        assertEquals("injected rollback failure", failure.getReason());
                        assertEquals(0, sessions.getAllSessions().size());
                        assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                        assertEquals(FAST_SLOTS, permits.availablePermits());
                        terminate(stub, second);
                    }
                    case CLIENT_CANCEL, DEADLINE, DISCONNECT, SERVER_TIMEOUT, DISABLED_WAIT -> {
                        if (closeCase == CloseCase.CLIENT_CANCEL) clientContext.cancel(null);
                        if (closeCase == CloseCase.DISCONNECT) contenderChannel.shutdownNow();
                        var error = assertThrows(ExecutionException.class, () -> secondClose.get(3, TimeUnit.SECONDS));
                        var code = Status.fromThrowable(error.getCause()).getCode();
                        if (closeCase == CloseCase.CLIENT_CANCEL) {
                            assertEquals(Status.Code.CANCELLED, code);
                        } else if (closeCase == CloseCase.DISCONNECT) {
                            assertEquals(Status.Code.UNAVAILABLE, code);
                        } else if (closeCase == CloseCase.DEADLINE) {
                            assertEquals(Status.Code.DEADLINE_EXCEEDED, code);
                        } else {
                            assertEquals(Status.Code.RESOURCE_EXHAUSTED, code);
                        }
                        assertEquals(closeCase == CloseCase.DISABLED_WAIT ? 1 : 0, secondSubmitted.getCount());
                        await(() -> pendingCount(throttle, pendingTerminations) == 0, "abandoned wait did not drain");
                        synchronized (throttle) {
                            assertEquals(0, readField(throttle, "reservedBacklogEntries"));
                            assertEquals(LIMIT, throttle.getCurrentInFlightRequests());
                        }
                        releaseFirst.countDown();
                        held.get(3, TimeUnit.SECONDS);
                        await(() -> throttle.getCurrentInFlightRequests() == LIMIT - 1, "remaining RPCs did not settle");
                        assertNotNull(sessions.getSession(second), "abandoned termination must leave the session available");
                        assertEquals(1, pool.getHikariPoolMXBean().getActiveConnections());
                        assertEquals(FAST_SLOTS - 1, permits.availablePermits());
                        terminate(stub, second);
                    }
                }
            } finally {
                contenderChannel.shutdownNow();
            }

            for (int i = 0; i < LIMIT - 1; i++) {
                var parked = parkedQueries.poll(3, TimeUnit.SECONDS);
                assertNotNull(parked);
                parked.onCompleted();
            }
            for (var normal : normalCalls) normal.get(3, TimeUnit.SECONDS);
            await(() -> throttle.getCurrentInFlightRequests() == 0, "RPCs did not drain");
            assertEquals(0, sessions.getAllSessions().size());
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            assertEquals(0, slots.getActiveFastOperations());
            assertEquals(FAST_SLOTS, permits.availablePermits());
        } finally {
            releaseFirst.countDown();
            channel.shutdownNow();
            server.shutdownNow();
            executor.shutdownNow();
            clients.shutdownNow();
            server.awaitTermination(3, TimeUnit.SECONDS);
            executor.awaitTermination(3, TimeUnit.SECONDS);
            for (var session : new ArrayList<>(sessions.getAllSessions())) sessions.terminateSession(session.getSessionInfo());
            for (var pool : context.getDatasourceMap().values()) if (pool instanceof HikariDataSource hikari) hikari.close();
            service.shutdown();
        }
    }

    private void exercise(boolean virtual, int workers) throws Exception {
        var config = new ServerConfiguration();
        var sessions = new SessionManagerImpl();
        var service = new StatementServiceImpl(sessions,
                new CircuitBreakerRegistry(config.getCircuitBreakerTimeout(), config.getCircuitBreakerThreshold()),
                config, new HashMap<>());
        var context = (ActionContext) readField(service, "actionContext");
        var throttle = ConcurrencyThrottleInterceptor.withTerminationBacklog(LIMIT,
                virtual ? Integer.MAX_VALUE : workers, config.getTerminationAdmissionWaitMillis());
        var executor = virtual ? Executors.newVirtualThreadPerTaskExecutor() : Executors.newFixedThreadPool(workers);
        var clients = Executors.newVirtualThreadPerTaskExecutor();
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .executor(executor).addService(service).intercept(throttle).build().start();
        var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try {
            var stub = StatementServiceGrpc.newBlockingStub(channel);
            var owners = new ArrayList<SessionInfo>();
            for (int i = 0; i < FAST_SLOTS; i++) owners.add(query(stub, connect(stub)));
            var pool = (HikariDataSource) context.getDatasourceMap().values().iterator().next();
            var slots = context.getAdmissionControlManagers().values().iterator().next().getSlotManager();
            var fastQueue = (Semaphore) readField(slots, "fastOperationSemaphore");
            assertEquals(FAST_SLOTS, slots.getFastSlots());
            assertEquals(1, slots.getSlowSlots());
            assertEquals(FAST_SLOTS, pool.getHikariPoolMXBean().getActiveConnections());
            assertEquals(FAST_SLOTS, slots.getActiveFastOperations());
            assertEquals(FAST_SLOTS, sessions.getAllSessions().size());

            var pending = new ArrayList<SessionInfo>();
            for (int i = 0; i < LIMIT; i++) pending.add(connect(stub));
            var rejected = new AtomicInteger();
            var futures = new ArrayList<Future<Boolean>>();
            for (var session : pending) futures.add(clients.submit(() -> {
                SessionInfo acquired;
                try {
                    acquired = query(stub, session);
                } catch (StatusRuntimeException failure) {
                    if (failure.getStatus().getCode() != Status.Code.RESOURCE_EXHAUSTED) throw failure;
                    rejected.incrementAndGet();
                    return false;
                }
                terminate(stub, acquired);
                return true;
            }));
            await(() -> fastQueue.getQueueLength() + rejected.get() == LIMIT
                    && throttle.getCurrentInFlightRequests() == fastQueue.getQueueLength(), "normal calls did not settle");

            // A single released owner slot lets waiting calls make progress one at a time.
            var owner = owners.removeFirst();
            terminate(stub, owner);
            assertTrue(sessions.getSession(owner) == null, "original session must be removed");
            int succeeded = 0;
            for (var future : futures) if (future.get(5, TimeUnit.SECONDS)) succeeded++;
            int normalCapacity = (virtual ? LIMIT : Math.min(LIMIT, workers)) - 1;
            assertEquals(normalCapacity, succeeded);
            assertEquals(LIMIT - normalCapacity, rejected.get());
            for (var remaining : owners) terminate(stub, remaining);
            terminate(stub, owner); // Repeated termination must preserve accounting.
            await(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0 && sessions.getAllSessions().isEmpty()
                    && slots.getActiveFastOperations() == 0 && slots.getActiveSlowOperations() == 0
                    && throttle.getCurrentInFlightRequests() == 0 && fastQueue.getQueueLength() == 0,
                    "resource accounting did not return to baseline");
            terminate(stub, query(stub, connect(stub)));
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
            executor.shutdownNow();
            clients.shutdownNow();
            server.awaitTermination(3, TimeUnit.SECONDS);
            executor.awaitTermination(3, TimeUnit.SECONDS);
            for (var session : new ArrayList<>(sessions.getAllSessions())) sessions.terminateSession(session.getSessionInfo());
            for (var pool : context.getDatasourceMap().values()) if (pool instanceof HikariDataSource hikari) hikari.close();
            service.shutdown();
        }
    }

    private static int pendingCount(ConcurrencyThrottleInterceptor throttle, Queue<?> pendingTerminations) {
        synchronized (throttle) {
            return pendingTerminations.size();
        }
    }

    private static void installRollbackFailure(Session session) throws Exception {
        var physicalLease = session.getConnection();
        physicalLease.setAutoCommit(false);
        var wrapped = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if ("rollback".equals(method.getName())) {
                        throw new SQLException("injected rollback failure");
                    }
                    try {
                        return method.invoke(physicalLease, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        var primary = Session.class.getDeclaredField("primaryConnection");
        primary.setAccessible(true);
        primary.set(session, wrapped);
    }

    private static SessionInfo connect(StatementServiceBlockingStub stub) {
        String url = System.getenv("OJP_LIVENESS_URL");
        assertNotNull(url, "Set OJP_LIVENESS_URL to an isolated PostgreSQL database");
        assertTrue(url.startsWith("jdbc:postgresql:"));
        return stub.withDeadlineAfter(3, TimeUnit.SECONDS).connect(ConnectionDetails.newBuilder()
                .setUrl(url).setUser(System.getenv("OJP_LIVENESS_USER")).setPassword(System.getenv("OJP_LIVENESS_PASSWORD"))
                .setClientUUID(UUID.randomUUID().toString())
                .addProperties(PropertyEntry.newBuilder().setKey("ojp.connection.pool.maximumPoolSize").setStringValue("5"))
                .addProperties(PropertyEntry.newBuilder().setKey("ojp.connection.pool.minimumIdle").setStringValue("5"))
                .build());
    }

    private static SessionInfo query(StatementServiceBlockingStub stub, SessionInfo session) {
        var results = stub.withDeadlineAfter(8, TimeUnit.SECONDS).executeQuery(StatementRequest.newBuilder()
                .setSession(session).setSql("SELECT 1").build());
        var first = results.next();
        assertTrue(first.hasQueryResult());
        results.forEachRemaining(ignored -> { });
        return first.getSession();
    }

    private static void terminate(StatementServiceBlockingStub stub, SessionInfo session) {
        assertTrue(stub.withDeadlineAfter(2, TimeUnit.SECONDS).terminateSession(session).getTerminated());
    }

    private static Object readField(Object object, String name) throws ReflectiveOperationException {
        return readField(object.getClass(), object, name);
    }

    private static Object readField(Class<?> type, Object object, String name) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), message);
    }
}
