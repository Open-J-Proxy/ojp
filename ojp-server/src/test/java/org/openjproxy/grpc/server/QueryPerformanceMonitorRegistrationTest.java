package org.openjproxy.grpc.server;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryPerformanceMonitorRegistrationTest {

    @ParameterizedTest
    @EnumSource(SlowQueryClassificationMode.class)
    void shouldInitializeAndUpdateAverageWhenAnOperationIsRepeated(SlowQueryClassificationMode mode) {
        QueryPerformanceMonitor monitor = newMonitor(mode, 2);
        monitor.recordExecutionTime("fast", 10);
        monitor.recordExecutionTime("fast", 10);
        monitor.recordExecutionTime("query", 100);

        assertEquals(100, monitor.getOperationAverageTime("query"));
        assertEquals(55, monitor.getOverallAverageExecutionTime());
        assertFalse(monitor.isSlowOperation("query"));

        monitor.recordExecutionTime("query", 200);
        assertEquals(120, monitor.getOperationAverageTime("query"));
        assertEquals(55, monitor.getOverallAverageExecutionTime());
        assertTrue(monitor.isSlowOperation("query"));

        monitor.recordExecutionTime("query", 50);
        assertEquals(106, monitor.getOperationAverageTime("query"));
        assertEquals(2, monitor.getTrackedOperationCount());
        assertEquals(5, monitor.getTotalExecutionCount());

        monitor.clear();
        assertEquals(0, monitor.getOperationAverageTime("query"));
        assertEquals(0, monitor.getOverallAverageExecutionTime());
        assertEquals(0, monitor.getTotalExecutionCount());
        assertFalse(monitor.isSlowOperation("query"));

        monitor.recordExecutionTime("query", 240);
        assertEquals(240, monitor.getOperationAverageTime("query"));
        assertEquals(240, monitor.getOverallAverageExecutionTime());
        assertEquals(1, monitor.getTrackedOperationCount());
        assertEquals(1, monitor.getTotalExecutionCount());
        assertFalse(monitor.isSlowOperation("query"));
    }

    @ParameterizedTest
    @EnumSource(SlowQueryClassificationMode.class)
    void shouldCountEverySampleWhenThreadsRegisterTheSameOperation(SlowQueryClassificationMode mode) throws Exception {
        verifyConcurrentRegistration(mode, 1);
    }

    @ParameterizedTest
    @EnumSource(SlowQueryClassificationMode.class)
    void shouldCountEverySampleWhenThreadsRegisterDifferentOperations(SlowQueryClassificationMode mode) throws Exception {
        verifyConcurrentRegistration(mode, 4);
    }

    private static void verifyConcurrentRegistration(SlowQueryClassificationMode mode, int operations) throws Exception {
        int workers = 8;
        int executionsPerWorker = 32;
        int samplesPerOperation = workers / operations * executionsPerWorker;
        int minimumSamples = samplesPerOperation + 1;
        QueryPerformanceMonitor monitor = newMonitor(mode, minimumSamples);
        for (int i = 0; i < minimumSamples; i++) {
            monitor.recordExecutionTime("fast", 10);
        }
        List<String> keys = IntStream.range(0, operations).mapToObj(i -> "query-" + i).toList();
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(workers)) {
            for (int worker = 0; worker < workers; worker++) {
                int operation = worker % operations;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    for (int i = 0; i < executionsPerWorker; i++) {
                        monitor.recordExecutionTime(keys.get(operation), 200 + 10 * operation);
                    }
                    return null;
                }));
            }
            boolean allReady = ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            assertTrue(allReady);
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        }

        long total = minimumSamples + (long) workers * executionsPerWorker;
        assertEquals(total, monitor.getTotalExecutionCount());
        assertEquals(operations + 1, monitor.getTrackedOperationCount());

        for (int i = 0; i < operations; i++) {
            String key = keys.get(i);
            double expected = 200 + 10 * i;
            assertEquals(expected, monitor.getOperationAverageTime(key));
            // Classification crosses its sample threshold on exactly one further update.
            assertFalse(monitor.isSlowOperation(key), key);
            monitor.recordExecutionTime(key, expected);
            assertTrue(monitor.isSlowOperation(key), key);
        }
        assertEquals(total + operations, monitor.getTotalExecutionCount());
    }

    private static QueryPerformanceMonitor newMonitor(SlowQueryClassificationMode mode, int minimumSamples) {
        return new QueryPerformanceMonitor(300, () -> 10L, mode, 100,
                100, 5, 3, minimumSamples, 50, 0);
    }
}
