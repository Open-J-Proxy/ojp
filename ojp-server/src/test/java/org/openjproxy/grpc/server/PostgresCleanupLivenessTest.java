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
import org.junit.jupiter.params.provider.ValueSource;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.utils.DriverLoader;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

    @ParameterizedTest(name = "virtual threads = {0}")
    @ValueSource(booleans = {false, true})
    void shouldReleaseSessionAndResumeWaitingQueriesWhenNormalRpcCapacityIsSaturated(boolean virtual)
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
            exercise(virtual);
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    private void exercise(boolean virtual) throws Exception {
        var config = new ServerConfiguration();
        var sessions = new SessionManagerImpl();
        var service = new StatementServiceImpl(sessions,
                new CircuitBreakerRegistry(config.getCircuitBreakerTimeout(), config.getCircuitBreakerThreshold()),
                config, new HashMap<>());
        var context = (ActionContext) readField(service, "actionContext");
        var throttle = new ConcurrencyThrottleInterceptor(LIMIT);
        var executor = virtual ? Executors.newVirtualThreadPerTaskExecutor() : Executors.newFixedThreadPool(LIMIT);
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
            assertEquals(LIMIT - 1, succeeded);
            assertEquals(1, rejected.get());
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
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), message);
    }
}
