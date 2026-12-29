package org.openjproxy.grpc.server;

import com.openjproxy.grpc.ConnectionDetails;
import com.openjproxy.grpc.PropertyEntry;
import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.StatementRequest;
import com.openjproxy.grpc.StatementServiceGrpc;
import com.openjproxy.grpc.StatementServiceGrpc.StatementServiceBlockingStub;
import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.utils.DriverLoader;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "enablePostgresLivenessTests", matches = "true")
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(30)
class PostgresUnequalCapacityCleanupLivenessTest {
    private static final int FAST_SLOTS = 4;
    private static final int NORMAL_CAPACITY = 3;
    private static final int QUERY_DEADLINE_SECONDS = 12;

    @BeforeAll
    static void shouldLoadPostgresDriver() {
        String drivers = System.getProperty("ojp.liveness.drivers");
        assertNotNull(drivers, "Set ojp.liveness.drivers to the directory containing PgJDBC");
        assertTrue(DriverLoader.loadDriversFromPath(drivers));
    }

    @ParameterizedTest(name = "{0} platform workers, {1} global RPCs")
    @CsvSource({"4, 8", "8, 4"})
    void shouldReleaseSessionAndResumeWaitingQueriesWhenCapacitiesDiffer(int workers, int rpcLimit)
            throws Exception {
        var options = Map.of("ojp.server.virtualThreads.enabled", "false",
                "ojp.server.threadPoolSize", Integer.toString(workers),
                "ojp.server.maxConcurrentRequests", Integer.toString(rpcLimit),
                "ojp.server.slowQuerySegregation.enabled", "true",
                "ojp.server.slowQuerySegregation.fastSlotTimeout", "15000",
                "ojp.server.slowQuerySegregation.idleTimeout", "30000",
                "ojp.telemetry.enabled", "false");
        var previous = new HashMap<String, String>();
        options.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
        try {
            exercise(new ServerConfiguration());
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    private static void exercise(ServerConfiguration config) throws Exception {
        var sessions = new SessionManagerImpl();
        var service = new StatementServiceImpl(sessions,
                new CircuitBreakerRegistry(config.getCircuitBreakerTimeout(), config.getCircuitBreakerThreshold()),
                config, new HashMap<>());
        var context = (ActionContext) readField(service, "actionContext");
        var executor = Executors.newFixedThreadPool(config.getThreadPoolSize());
        var throttle = new ConcurrencyThrottleInterceptor(config.getMaxConcurrentRequests(),
                config.getThreadPoolSize());
        var clients = Executors.newVirtualThreadPerTaskExecutor();
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .executor(executor).addService(service).intercept(throttle).build().start();
        var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try {
            var stub = StatementServiceGrpc.newBlockingStub(channel);
            var owners = new ArrayList<SessionInfo>();
            for (int i = 0; i < FAST_SLOTS; i++) {
                owners.add(query(stub, connect(stub), QUERY_DEADLINE_SECONDS));
            }
            var pool = (HikariDataSource) context.getDatasourceMap().values().iterator().next();
            var slots = context.getAdmissionControlManagers().values().iterator().next().getSlotManager();
            var fast = (Semaphore) readField(slots, "fastOperationSemaphore");
            assertEquals(FAST_SLOTS, slots.getFastSlots());
            assertEquals(FAST_SLOTS, slots.getActiveFastOperations());
            assertEquals(FAST_SLOTS, pool.getHikariPoolMXBean().getActiveConnections());
            assertEquals(0, fast.availablePermits());
            await(() -> throttle.getCurrentInFlightRequests() == 0, "setup RPCs did not drain");

            var pending = new ArrayList<SessionInfo>();
            for (int i = 0; i <= NORMAL_CAPACITY; i++) {
                pending.add(connect(stub));
            }
            var completed = new ExecutorCompletionService<SessionInfo>(clients);
            var waiting = new ArrayList<Future<SessionInfo>>();
            for (int i = 0; i < NORMAL_CAPACITY; i++) {
                var session = pending.get(i);
                waiting.add(completed.submit(() -> query(stub, session, QUERY_DEADLINE_SECONDS)));
            }
            await(() -> fast.getQueueLength() == NORMAL_CAPACITY
                            && throttle.getCurrentInFlightRequests() == NORMAL_CAPACITY,
                    "three normal RPCs did not block on fast admission");

            var rejected = assertThrows(StatusRuntimeException.class,
                    () -> query(stub, pending.getLast(), 2));
            assertEquals(Status.Code.RESOURCE_EXHAUSTED, rejected.getStatus().getCode());
            assertEquals(NORMAL_CAPACITY, fast.getQueueLength());
            assertTrue(waiting.stream().noneMatch(Future::isDone));

            var owner = owners.removeFirst();
            var lease = sessions.getConnection(owner);
            assertNotNull(lease);
            assertFalse(lease.isClosed());
            terminate(stub, owner);
            assertNull(sessions.getSession(owner));
            assertTrue(lease.isClosed(), "termination must return the owner's Hikari lease");

            // Keep each resumed query's session open until it proves that one permit was returned.
            for (int remaining = NORMAL_CAPACITY - 1; remaining >= 0; remaining--) {
                var resumed = completed.poll(2, TimeUnit.SECONDS);
                assertNotNull(resumed, "a waiting query must resume before its deadline");
                var acquired = resumed.get();
                assertEquals(remaining, fast.getQueueLength());
                assertEquals(FAST_SLOTS, slots.getActiveFastOperations());
                assertEquals(0, fast.availablePermits());
                terminate(stub, acquired);
            }
            for (var session : owners) {
                terminate(stub, session);
            }
            BooleanSupplier restored = () -> sessions.getAllSessions().isEmpty()
                    && pool.getHikariPoolMXBean().getActiveConnections() == 0
                    && pool.getHikariPoolMXBean().getThreadsAwaitingConnection() == 0
                    && slots.getActiveFastOperations() == 0 && slots.getActiveSlowOperations() == 0
                    && fast.availablePermits() == FAST_SLOTS && fast.getQueueLength() == 0
                    && throttle.getCurrentInFlightRequests() == 0;
            await(restored, "resource accounting did not return to baseline");
            terminate(stub, query(stub, connect(stub), 3));
            await(restored, "independent query did not return resources to baseline");
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
            executor.shutdownNow();
            clients.shutdownNow();
            server.awaitTermination(3, TimeUnit.SECONDS);
            executor.awaitTermination(3, TimeUnit.SECONDS);
            for (var session : new ArrayList<>(sessions.getAllSessions())) {
                sessions.terminateSession(session.getSessionInfo());
            }
            for (var pool : context.getDatasourceMap().values()) {
                if (pool instanceof HikariDataSource hikari) hikari.close();
            }
            service.shutdown();
        }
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

    private static SessionInfo query(StatementServiceBlockingStub stub, SessionInfo session, int deadlineSeconds) {
        var results = stub.withDeadlineAfter(deadlineSeconds, TimeUnit.SECONDS).executeQuery(StatementRequest.newBuilder()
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
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), message);
    }
}
