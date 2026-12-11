package org.openjproxy.grpc.server.extension;

import org.junit.jupiter.api.Test;
import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.RequestRejectedException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class InterceptorExecutorTest {
    private final RequestContext context = mock(RequestContext.class);

    @Test
    void shouldInvokeInOrderAndUnwindInReverse() throws Exception {
        List<String> events = new ArrayList<>();
        RequestInterceptor first = (ctx, chain) -> {
            events.add("first-before");
            chain.proceed();
            events.add("first-after");
        };
        RequestInterceptor second = (ctx, chain) -> {
            events.add("second-before");
            chain.proceed();
            events.add("second-after");
        };

        new InterceptorExecutor(List.of(first, second)).execute(context, () -> events.add("operation"));

        assertEquals(List.of("first-before", "second-before", "operation", "second-after", "first-after"), events);
    }

    @Test
    void shouldNeverRunOperationTwice() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        RequestInterceptor interceptor = (ctx, chain) -> {
            chain.proceed();
            assertThrows(IllegalStateException.class, chain::proceed);
        };
        new InterceptorExecutor(List.of(interceptor)).execute(context, executions::incrementAndGet);
        assertEquals(1, executions.get());
    }

    @Test
    void shouldRejectWithoutExecuting() {
        AtomicInteger executions = new AtomicInteger();
        RequestInterceptor interceptor = (ctx, chain) -> {
            throw new RequestRejectedException("rejected");
        };
        InterceptorExecutor executor = new InterceptorExecutor(List.of(interceptor));
        assertThrows(RequestRejectedException.class, () -> executor.execute(context, executions::incrementAndGet));
        assertEquals(0, executions.get());
    }

    @Test
    void shouldRejectImplicitShortCircuit() {
        InterceptorExecutor executor = new InterceptorExecutor(List.of((ctx, chain) -> { }));
        assertThrows(IllegalStateException.class, () -> executor.execute(context, () -> { }));
    }

    @Test
    void shouldRejectEscapedOrCrossThreadContinuation() throws Exception {
        AtomicReference<InterceptorChain> saved = new AtomicReference<>();
        try (var pool = Executors.newSingleThreadExecutor()) {
            RequestInterceptor interceptor = (ctx, chain) -> {
                saved.set(chain);
                ExecutionException error = assertThrows(ExecutionException.class,
                        () -> pool.submit(() -> {
                            chain.proceed();
                            return null;
                        }).get());
                assertEquals(IllegalStateException.class, error.getCause().getClass());
                chain.proceed();
            };
            new InterceptorExecutor(List.of(interceptor)).execute(context, () -> { });
        }
        assertThrows(IllegalStateException.class, saved.get()::proceed);
    }

    @Test
    void shouldPreserveDatabaseFailureEvenWhenInterceptorSwallowsIt() {
        SQLException failure = new SQLException("database error", "42000", 99);
        RequestInterceptor interceptor = (ctx, chain) -> {
            try {
                chain.proceed();
            } catch (Exception ignored) {
                // Simulate a plugin incorrectly swallowing the database exception.
            }
        };
        InterceptorExecutor executor = new InterceptorExecutor(List.of(interceptor));
        assertSame(failure, assertThrows(SQLException.class, () -> executor.execute(context, () -> {
            throw failure;
        })));
    }

    @Test
    void shouldNotReportPostExecutionPluginFailureAsDatabaseFailure() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        RequestInterceptor interceptor = (ctx, chain) -> {
            chain.proceed();
            throw new IllegalStateException("after execution");
        };
        new InterceptorExecutor(List.of(interceptor)).execute(context, executions::incrementAndGet);
        assertEquals(1, executions.get());
    }

    @Test
    void shouldIsolateNonfatalErrorAfterSuccessfulExecution() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        RequestInterceptor interceptor = (ctx, chain) -> {
            chain.proceed();
            throw new AssertionError("after execution");
        };
        new InterceptorExecutor(List.of(interceptor)).execute(context, executions::incrementAndGet);
        assertEquals(1, executions.get());
    }

    @Test
    void shouldPreserveNonfatalExecutionErrorEvenWhenInterceptorSwallowsIt() {
        AssertionError failure = new AssertionError("execution error");
        RequestInterceptor interceptor = (ctx, chain) -> {
            try {
                chain.proceed();
            } catch (AssertionError ignored) {
                // Simulate a plugin incorrectly swallowing the execution error.
            }
        };
        InterceptorExecutor executor = new InterceptorExecutor(List.of(interceptor));
        assertSame(failure, assertThrows(AssertionError.class, () -> executor.execute(context, () -> {
            throw failure;
        })));
    }

    @Test
    void shouldNotSuppressFatalErrorAfterExecution() {
        OutOfMemoryError failure = new OutOfMemoryError("fatal");
        RequestInterceptor interceptor = (ctx, chain) -> {
            chain.proceed();
            throw failure;
        };
        InterceptorExecutor executor = new InterceptorExecutor(List.of(interceptor));
        assertSame(failure, assertThrows(OutOfMemoryError.class, () -> executor.execute(context, () -> { })));
    }

    @Test
    void shouldPropagateFatalExecutionErrorEvenWhenInterceptorSwallowsIt() {
        OutOfMemoryError failure = new OutOfMemoryError("fatal");
        RequestInterceptor interceptor = (ctx, chain) -> {
            try {
                chain.proceed();
            } catch (OutOfMemoryError ignored) {
                // Simulate a plugin incorrectly swallowing a fatal execution error.
            }
        };
        InterceptorExecutor executor = new InterceptorExecutor(List.of(interceptor));
        assertSame(failure, assertThrows(OutOfMemoryError.class, () -> executor.execute(context, () -> {
            throw failure;
        })));
    }

    @Test
    void shouldRejectRecursiveExecution() {
        AtomicReference<InterceptorExecutor> executor = new AtomicReference<>();
        RequestInterceptor interceptor = (ctx, chain) -> executor.get().execute(ctx, () -> { });
        executor.set(new InterceptorExecutor(List.of(interceptor)));
        assertThrows(IllegalStateException.class, () -> executor.get().execute(context, () -> { }));
    }
}
