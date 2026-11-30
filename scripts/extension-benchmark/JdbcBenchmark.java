import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/** Fixed-duration JDBC workload with bounded latency samples. */
public final class JdbcBenchmark {
    private static final int MAX_SAMPLES = 1_000_000;

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException("Usage: JdbcBenchmark URL THREADS WARMUP_SECONDS SECONDS RECONNECT");
        }
        String url = args[0];
        int threads = Integer.parseInt(args[1]);
        int warmup = Integer.parseInt(args[2]);
        int duration = Integer.parseInt(args[3]);
        boolean reconnect = Boolean.parseBoolean(args[4]);
        if (threads < 1 || warmup < 1 || duration < 1) {
            throw new IllegalArgumentException("Threads and durations must be positive");
        }
        DriverManager.getDriver(url);
        Properties credentials = new Properties();
        credentials.setProperty("user", System.getenv().getOrDefault("OJP_BENCH_USER", ""));
        credentials.setProperty("password", System.getenv().getOrDefault("OJP_BENCH_PASSWORD", ""));
        String sql = System.getenv().getOrDefault("OJP_BENCH_SQL", "SELECT 1");
        run(url, credentials, sql, threads, warmup, reconnect, false);
        run(url, credentials, sql, threads, duration, reconnect, true);
    }

    private static void run(String url, Properties credentials, String sql, int threads, int seconds,
                            boolean reconnect, boolean report) throws Exception {
        long[] samples = new long[MAX_SAMPLES];
        AtomicInteger sampleCount = new AtomicInteger();
        LongAdder success = new LongAdder();
        LongAdder errors = new LongAdder();
        AtomicReference<String> firstError = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        Future<?>[] workers = new Future<?>[threads];
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        try {
            for (int i = 0; i < threads; i++) {
                workers[i] = executor.submit(() -> {
                    start.await();
                    Connection persistent = reconnect ? null : DriverManager.getConnection(url, credentials);
                    try {
                        while (System.nanoTime() < deadline) {
                            long before = System.nanoTime();
                            try {
                                if (reconnect) {
                                    try (Connection connection = DriverManager.getConnection(url, credentials)) {
                                        query(connection, sql);
                                    }
                                } else {
                                    query(persistent, sql);
                                }
                                success.increment();
                            } catch (SQLException failure) {
                                errors.increment();
                                firstError.compareAndSet(null, failure.getClass().getName() + " SQLState=" + failure.getSQLState());
                            } finally {
                                int index = sampleCount.getAndIncrement();
                                if (index < MAX_SAMPLES) {
                                    samples[index] = System.nanoTime() - before;
                                }
                            }
                        }
                    } finally {
                        if (persistent != null) {
                            persistent.close();
                        }
                    }
                    return null;
                });
            }
            start.countDown();
            for (Future<?> worker : workers) {
                worker.get();
            }
        } finally {
            executor.shutdownNow();
        }
        if (report) {
            int count = Math.min(sampleCount.get(), MAX_SAMPLES);
            if (count == 0) {
                throw new IllegalStateException("No requests were recorded");
            }
            Arrays.sort(samples, 0, count);
            System.out.printf("success=%d errors=%d throughput=%.2f/s p50=%.3fms p95=%.3fms p99=%.3fms samples=%d%n",
                    success.sum(), errors.sum(), (success.sum() + errors.sum()) / (double) seconds,
                    percentile(samples, count, 0.50), percentile(samples, count, 0.95),
                    percentile(samples, count, 0.99), count);
            if (firstError.get() != null) {
                System.out.println("first error: " + firstError.get());
            }
        }
    }

    private static void query(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            while (result.next()) {
                result.getObject(1);
            }
        }
    }

    private static double percentile(long[] samples, int count, double percentile) {
        return samples[(int) Math.ceil(count * percentile) - 1] / 1_000_000.0;
    }
}
