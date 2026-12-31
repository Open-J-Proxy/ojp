package org.openjproxy.jdbc.h2;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.openjproxy.jdbc.PerformanceMetrics;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Opt-in open-loop test that detects performance degradation in gRPC admission
 * ({@code ojp.server.maxConcurrentRequests}). It compares a run against a baseline recorded on
 * the same machine. See {@code documents/code-contributions/GRPC_ADMISSION_PERFORMANCE_TEST.md}.
 *
 * <p>Open loop: request number {@code i} is due at {@code start + i / rate}, however slow earlier
 * requests are. Latency is measured from that due time, so waiting on the client side counts.
 * "Clients" is the number of open connections, which bounds the requests in flight.
 */
@EnabledIfSystemProperty(named = "enableAdmissionPerfTest", matches = "true")
class H2AdmissionPerformanceIntegrationTest {

    static {
        // The driver logs every rejected call; that would distort the load generator.
        System.setProperty("org.slf4j.simpleLogger.log.org.openjproxy",
                System.getProperty("admissionPerf.clientLogLevel", "off"));
        // The driver's background health check is a connect() RPC, so a server at its request cap
        // rejects it. The driver then marks the only server DOWN and fails every later request.
        System.setProperty("ojp.redistribution.enabled", "false");
    }

    private static final int MAX_CONCURRENT_REQUESTS = 32;
    private static final int THREAD_POOL_SIZE = 64;
    private static final int POOL_SIZE = 100;
    private static final int ADMISSION_QUEUE_DEPTH = 10_000;
    private static final int[] CLIENTS = {16, 24, 48};
    private static final int ROWS = 1000;
    private static final String QUERY = "SELECT name FROM admission_perf WHERE id = ";
    private static final String SERVER_HEAP = "-Xmx512m";

    private final int ratePerClient = Integer.getInteger("admissionPerf.ratePerClient", 100);
    private final int warmupSeconds = Integer.getInteger("admissionPerf.warmupSeconds", 10);
    private final int runSeconds = Integer.getInteger("admissionPerf.runSeconds", 10);
    private final int runs = Integer.getInteger("admissionPerf.runs", 5);

    @Test
    void shouldNotDegradeGrpcAdmissionPerformance() throws Exception {
        Path repoRoot = Paths.get("..").toAbsolutePath().normalize();
        Path jar = DedicatedOjpServer.locateJar(repoRoot);
        Path drivers = Paths.get(System.getProperty("admissionPerf.driversPath",
                repoRoot.resolve("ojp-server/ojp-libs").toString()));
        Path resultsFile = Paths.get(System.getProperty("admissionPerf.resultsFile",
                "target/admission-perf-results.json"));
        String baselineProperty = System.getProperty("admissionPerf.baseline", "");
        String recordProperty = System.getProperty("admissionPerf.recordBaseline", "");

        AdmissionPerfReport report = new AdmissionPerfReport();
        report.settings.putAll(settings());

        // Fail before spending minutes on load if the comparison cannot happen.
        AdmissionPerfReport baseline = null;
        if (!baselineProperty.isEmpty()) {
            baseline = AdmissionPerfReport.read(Paths.get(baselineProperty));
            AdmissionPerfReport.requireSameSettings(report.settings, baseline);
        }
        AdmissionPerfReport.Tolerances tolerances = new AdmissionPerfReport.Tolerances(
                doubleProperty("admissionPerf.tolerance.p95Percent", 75),
                doubleProperty("admissionPerf.tolerance.p99Percent", 50),
                doubleProperty("admissionPerf.tolerance.throughputPercent", 10),
                doubleProperty("admissionPerf.tolerance.rejectionPoints", 2));

        Map<String, LongAdder> errors = new ConcurrentHashMap<>();
        for (boolean virtualThreads : new boolean[]{false, true}) {
            runServerMode(virtualThreads, jar, drivers, report, errors);
        }

        System.out.println(report.summaryTable());
        report.write(resultsFile);
        System.out.println("Results written to " + resultsFile.toAbsolutePath());

        // Includes warm-up: its timings are discarded, but an unexpected error there still matters.
        if (!errors.isEmpty()) {
            fail("Requests failed with errors other than RESOURCE_EXHAUSTED (message=count): " + errors);
        }
        assertTrue(report.scenarios.stream().flatMap(s -> s.runs.stream()).allMatch(r -> r.p95Ms > 0),
                "A run had no successful requests");

        if (!recordProperty.isEmpty()) {
            report.write(Paths.get(recordProperty));
            System.out.println("Baseline recorded to " + Paths.get(recordProperty).toAbsolutePath());
        }
        if (baseline != null) {
            List<String> regressions = report.regressionsAgainst(baseline, tolerances);
            if (!regressions.isEmpty()) {
                fail("Performance degraded compared with " + baselineProperty + ":\n  "
                        + String.join("\n  ", regressions));
            }
            System.out.println("No degradation compared with " + baselineProperty);
        }
    }

    private Map<String, String> settings() throws IOException {
        return Map.ofEntries(
                Map.entry("loadModel", "open-loop"),
                Map.entry("ratePerClientPerSecond", String.valueOf(ratePerClient)),
                Map.entry("warmupSeconds", String.valueOf(warmupSeconds)),
                Map.entry("runSeconds", String.valueOf(runSeconds)),
                Map.entry("runs", String.valueOf(runs)),
                Map.entry("clients", java.util.Arrays.toString(CLIENTS)),
                Map.entry("maxConcurrentRequests", String.valueOf(MAX_CONCURRENT_REQUESTS)),
                Map.entry("threadPoolSize", String.valueOf(THREAD_POOL_SIZE)),
                Map.entry("poolSize", String.valueOf(POOL_SIZE)),
                Map.entry("admissionQueueDepth", String.valueOf(ADMISSION_QUEUE_DEPTH)),
                Map.entry("query", QUERY + "<id>"),
                Map.entry("rows", String.valueOf(ROWS)),
                Map.entry("serverHeap", SERVER_HEAP),
                Map.entry("javaVersion", System.getProperty("java.version")),
                Map.entry("os", System.getProperty("os.name") + " " + System.getProperty("os.arch")),
                Map.entry("processors", String.valueOf(Runtime.getRuntime().availableProcessors())),
                Map.entry("host", InetAddress.getLocalHost().getHostName()));
    }

    private void runServerMode(boolean virtualThreads, Path jar, Path drivers, AdmissionPerfReport report,
                               Map<String, LongAdder> errors) throws Exception {
        String mode = virtualThreads ? "virtual" : "platform";
        List<String> jvmArgs = List.of(SERVER_HEAP, "-Duser.timezone=UTC",
                "-Dojp.server.maxConcurrentRequests=" + MAX_CONCURRENT_REQUESTS,
                "-Dojp.server.threadPoolSize=" + THREAD_POOL_SIZE,
                "-Dojp.server.virtualThreads.enabled=" + virtualThreads,
                "-Dojp.server.admissionControl.maxQueueDepth=" + ADMISSION_QUEUE_DEPTH,
                "-Dojp.server.slowQuerySegregation.enabled=false",
                "-Dojp.telemetry.enabled=false",
                "-Dojp.tracing.enabled=false");
        Path log = Paths.get("target", "admission-perf-server-" + mode + ".log");

        try (DedicatedOjpServer server = DedicatedOjpServer.start(jar, drivers, jvmArgs, log)) {
            String url = "jdbc:ojp[localhost:" + server.port()
                    + "]_h2:mem:admission_perf;DB_CLOSE_DELAY=-1";
            seed(url);
            for (int clients : CLIENTS) {
                String name = mode + "-" + clients;
                ExecutorService workers = Executors.newFixedThreadPool(clients);
                try {
                    runWithFreshConnections(server, url, clients, workers, warmupSeconds, errors);
                    List<AdmissionPerfReport.Metrics> results = new ArrayList<>();
                    for (int run = 1; run <= runs; run++) {
                        results.add(runWithFreshConnections(server, url, clients, workers, runSeconds, errors));
                        System.out.println("Finished " + name + " run " + run);
                    }
                    report.scenarios.add(new AdmissionPerfReport.Scenario(name, results));
                } finally {
                    workers.shutdownNow();
                }
            }
        }
    }

    /**
     * Connections are opened and primed before the load starts, so setup is never timed. They are
     * not reused between runs because the server keeps every result set until its session closes;
     * long-lived sessions would exhaust the server heap within a few minutes.
     */
    private AdmissionPerfReport.Metrics runWithFreshConnections(
            DedicatedOjpServer server, String url, int clients, ExecutorService workers, int seconds,
            Map<String, LongAdder> errors) throws Exception {
        List<Connection> connections = new ArrayList<>();
        try {
            for (int i = 0; i < clients; i++) {
                Connection connection = connect(url);
                connections.add(connection);
                try (Statement statement = connection.createStatement()) {
                    query(statement, i);
                }
            }
            return runLoad(server, connections, workers, seconds, errors);
        } finally {
            for (Connection connection : connections) {
                try {
                    connection.close();
                } catch (SQLException e) {
                    // Recorded, not thrown, so it cannot hide why the run failed.
                    recordError(errors, e);
                }
            }
        }
    }

    private static void recordError(Map<String, LongAdder> errors, Exception error) {
        // Session and UUID values are masked so identical errors group together.
        errors.computeIfAbsent(String.valueOf(error).replaceAll("[0-9a-f-]{36}", "<id>"), key -> new LongAdder())
                .increment();
    }

    private static Connection connect(String url) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", "sa");
        properties.setProperty("password", "");
        properties.setProperty("ojp.jdbc.clientThrottle.mode", "off");
        properties.setProperty("ojp.connection.pool.maximumPoolSize", String.valueOf(POOL_SIZE));
        properties.setProperty("ojp.connection.pool.minimumIdle", String.valueOf(POOL_SIZE));
        properties.setProperty("ojp.connection.pool.idleTimeout", "600000");
        return DriverManager.getConnection(url, properties);
    }

    private static void seed(String url) throws SQLException {
        try (Connection connection = connect(url); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE admission_perf (id INT PRIMARY KEY, name VARCHAR(64))");
            statement.execute("INSERT INTO admission_perf SELECT X, 'name-' || X FROM SYSTEM_RANGE(1, "
                    + ROWS + ")");
        }
    }

    private static void query(Statement statement, int requestNumber) throws SQLException {
        try (ResultSet resultSet = statement.executeQuery(QUERY + (requestNumber % ROWS + 1))) {
            if (!resultSet.next()) {
                throw new SQLException("Query returned no row");
            }
        }
    }

    /** What one worker saw during a run. */
    private static final class WorkerResult {
        final List<Long> successNanos = new ArrayList<>();
        int rejected;
        int otherErrors;
        long lastFinishedNanos;
    }

    private AdmissionPerfReport.Metrics runLoad(DedicatedOjpServer server, List<Connection> connections,
                                                ExecutorService workers, int seconds,
                                                Map<String, LongAdder> errors)
            throws InterruptedException, ExecutionException {
        long rate = (long) ratePerClient * connections.size();
        int total = Math.toIntExact(rate * seconds);
        long intervalNanos = TimeUnit.SECONDS.toNanos(1) / rate;
        AtomicInteger nextRequest = new AtomicInteger();

        Duration cpuBefore = server.cpuTime();
        long start = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20);
        List<Callable<WorkerResult>> tasks = new ArrayList<>();
        for (Connection connection : connections) {
            tasks.add(() -> {
                WorkerResult result = new WorkerResult();
                try (Statement statement = connection.createStatement()) {
                    for (int i = nextRequest.getAndIncrement(); i < total; i = nextRequest.getAndIncrement()) {
                        long due = start + i * intervalNanos;
                        long wait;
                        while ((wait = due - System.nanoTime()) > 0) {
                            LockSupport.parkNanos(wait);
                        }
                        try {
                            query(statement, i);
                            result.successNanos.add(System.nanoTime() - due);
                        } catch (SQLException | RuntimeException e) {
                            if (isRejection(e)) {
                                result.rejected++;
                            } else {
                                result.otherErrors++;
                                recordError(errors, e);
                            }
                        }
                        result.lastFinishedNanos = System.nanoTime();
                    }
                }
                return result;
            });
        }

        List<Long> latencies = new ArrayList<>(total);
        AdmissionPerfReport.Metrics metrics = new AdmissionPerfReport.Metrics();
        long end = start;
        // A wedged server must fail the test, not hang it.
        for (Future<WorkerResult> future : workers.invokeAll(tasks, seconds + 60L, TimeUnit.SECONDS)) {
            if (future.isCancelled()) {
                server.close();
                fail("Load did not finish in time; see the server log in target/");
            }
            WorkerResult result = future.get();
            latencies.addAll(result.successNanos);
            metrics.rejected += result.rejected;
            metrics.otherErrors += result.otherErrors;
            end = Math.max(end, result.lastFinishedNanos);
        }
        Duration cpuUsed = server.cpuTime().minus(cpuBefore);

        Collections.sort(latencies);
        int successes = latencies.size();
        metrics.p95Ms = PerformanceMetrics.calculatePercentile(latencies, 95) / 1e6;
        metrics.p99Ms = PerformanceMetrics.calculatePercentile(latencies, 99) / 1e6;
        // The schedule lasts at least "seconds", even if the last request finished slightly earlier.
        double elapsedSeconds = Math.max(end - start, TimeUnit.SECONDS.toNanos(seconds)) / 1e9;
        metrics.successPerSecond = successes / elapsedSeconds;
        metrics.rejectedPercent = 100.0 * metrics.rejected / total;
        metrics.serverCpuMsPerSuccess = successes == 0 ? 0 : cpuUsed.toNanos() / 1e6 / successes;
        return metrics;
    }

    private static boolean isRejection(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof StatusRuntimeException) {
                return ((StatusRuntimeException) cause).getStatus().getCode() == Status.Code.RESOURCE_EXHAUSTED;
            }
        }
        return false;
    }

    private static double doubleProperty(String name, double defaultValue) {
        return Double.parseDouble(System.getProperty(name, String.valueOf(defaultValue)));
    }
}
