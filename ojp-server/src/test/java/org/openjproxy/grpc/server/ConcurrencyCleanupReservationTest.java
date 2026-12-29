package org.openjproxy.grpc.server;

import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.SessionTerminationStatus;
import com.openjproxy.grpc.StatementServiceGrpc;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ConcurrencyCleanupReservationTest {
    @Test
    void shouldReserveCleanupRoomAndEnforceTheTotalLimit() {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(3, 3, 0);
        var normal = normalMethod();
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var handlerCalls = new AtomicInteger();
        var acceptedCall = new AtomicReference<ServerCall<SessionInfo, SessionTerminationStatus>>();
        ServerCallHandler<SessionInfo, SessionTerminationStatus> accept = (call, headers) -> {
            handlerCalls.incrementAndGet();
            acceptedCall.set(call);
            return new ServerCall.Listener<>() { };
        };

        var first = interceptor.interceptCall(call(normal), new Metadata(), accept);
        var second = interceptor.interceptCall(call(normal), new Metadata(), accept);
        var excessNormal = call(normal);
        interceptor.interceptCall(excessNormal, new Metadata(), accept);
        assertRejected(excessNormal);

        var cleanupListener = interceptor.interceptCall(call(cleanup), new Metadata(), accept);
        var trackedCleanup = acceptedCall.get();
        assertEquals(3, interceptor.getCurrentInFlightRequests());
        var excessCleanup = call(cleanup);
        interceptor.interceptCall(excessCleanup, new Metadata(), accept);
        assertRejected(excessCleanup);
        assertEquals(3, handlerCalls.get(), "zero must reject without starting a deferred call");

        trackedCleanup.close(Status.OK, new Metadata());
        cleanupListener.onCancel();
        assertEquals(2, interceptor.getCurrentInFlightRequests());
        first.onCancel();
        second.onCancel();
        assertEquals(0, interceptor.getCurrentInFlightRequests());
    }

    @Test
    void shouldReservePlatformExecutionRoomWhenTheRpcLimitIsHigher() {
        var interceptor = new ConcurrencyThrottleInterceptor(8, 4);
        var normal = normalMethod();
        ServerCallHandler<SessionInfo, SessionTerminationStatus> accept = (call, headers) -> new ServerCall.Listener<>() { };
        var accepted = new ArrayList<ServerCall.Listener<SessionInfo>>();
        for (int i = 0; i < 3; i++) {
            accepted.add(interceptor.interceptCall(call(normal), new Metadata(), accept));
        }
        var rejected = call(normal);
        interceptor.interceptCall(rejected, new Metadata(), accept);
        assertRejected(rejected);
        assertEquals(3, interceptor.getCurrentInFlightRequests());

        assertThrows(IllegalStateException.class, () -> interceptor.interceptCall(
                call(StatementServiceGrpc.getTerminateSessionMethod()), new Metadata(), (call, headers) -> {
                    throw new IllegalStateException("handler initialization failed");
                }));
        assertEquals(3, interceptor.getCurrentInFlightRequests());
        accepted.forEach(ServerCall.Listener::onCancel);
        assertEquals(0, interceptor.getCurrentInFlightRequests());
    }

    @Test
    void shouldBoundAndExpireBacklogEntriesBeforeReadingUnaryMessages() throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, 200);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var handlerCalls = new AtomicInteger();
        ServerCallHandler<SessionInfo, SessionTerminationStatus> accept = (call, headers) -> {
            handlerCalls.incrementAndGet();
            return new ServerCall.Listener<>() { };
        };
        var normal = interceptor.interceptCall(call(normalMethod()), new Metadata(), accept);
        var reservedCleanup = interceptor.interceptCall(call(cleanup), new Metadata(), accept);

        var incomplete = call(cleanup);
        var otherIncomplete = call(cleanup);
        var expired = new CountDownLatch(2);
        for (var pending : List.of(incomplete, otherIncomplete)) {
            doAnswer(invocation -> {
                expired.countDown();
                return null;
            }).when(pending).close(any(Status.class), any(Metadata.class));
            interceptor.interceptCall(pending, new Metadata(), accept);
        }

        var excess = call(cleanup);
        interceptor.interceptCall(excess, new Metadata(), accept);
        assertRejected(excess);
        assertEquals(4, handlerCalls.get());
        assertEquals(2, interceptor.getCurrentInFlightRequests());

        assertTrue(expired.await(900, TimeUnit.MILLISECONDS), "incomplete termination did not expire");
        assertRejected(incomplete);
        assertRejected(otherIncomplete);
        normal.onCancel();
        reservedCleanup.onCancel();
        interceptor.interceptCall(call(cleanup), new Metadata(), accept).onCancel();
        assertEquals(5, handlerCalls.get());
        assertEquals(0, interceptor.getCurrentInFlightRequests());
    }

    @Test
    void shouldCompleteAtMostOnceWhenCapacityReturnsAtExpiry() throws Exception {
        int waitMillis = 100;
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, waitMillis);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var active = interceptor.interceptCall(call(cleanup), new Metadata(),
                (call, headers) -> new ServerCall.Listener<>() { });
        var contender = call(cleanup);
        var outcome = new AtomicReference<Status.Code>();
        var completed = new CountDownLatch(1);
        var waiter = new AtomicReference<Thread>();
        var executions = new AtomicInteger();
        doAnswer(invocation -> {
            outcome.set(invocation.<Status>getArgument(0).getCode());
            waiter.set(Thread.currentThread());
            completed.countDown();
            return null;
        }).when(contender).close(any(Status.class), any(Metadata.class));

        try (var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            var returned = new AtomicReference<Future<?>>();
            interceptor.interceptCall(contender, new Metadata(), (tracked, headers) -> {
                ConcurrencyThrottleInterceptor.runTermination(() -> {
                    executions.incrementAndGet();
                    tracked.close(Status.OK, new Metadata());
                });
                returned.set(scheduler.schedule(active::onCancel, waitMillis, TimeUnit.MILLISECONDS));
                return new ServerCall.Listener<>() { };
            });
            assertTrue(completed.await(3, TimeUnit.SECONDS));
            returned.get().get(3, TimeUnit.SECONDS);
        }

        var code = outcome.get();
        assertTrue(code == Status.Code.OK || code == Status.Code.RESOURCE_EXHAUSTED);
        assertEquals(code == Status.Code.OK ? 1 : 0, executions.get());
        verify(contender).getMethodDescriptor();
        verify(contender).close(any(Status.class), any(Metadata.class));
        verifyNoMoreInteractions(contender);

        assertTrue(waiter.get().join(Duration.ofSeconds(3)), "deferred termination did not finish");
        assertEquals(0, interceptor.getCurrentInFlightRequests());
        var admitted = interceptor.interceptCall(call(cleanup), new Metadata(),
                (call, headers) -> new ServerCall.Listener<>() { });
        assertEquals(1, interceptor.getCurrentInFlightRequests());
        admitted.onCancel();
        assertEquals(0, interceptor.getCurrentInFlightRequests());
    }

    @Test
    void shouldAdmitWaitingTerminationWhileAnotherTerminationRemainsActive() throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(3, 3, 1_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        ServerCallHandler<SessionInfo, SessionTerminationStatus> accept =
                (call, headers) -> new ServerCall.Listener<>() { };
        var ordinary = interceptor.interceptCall(call(normalMethod()), new Metadata(), accept);
        var retained = interceptor.interceptCall(call(cleanup), new Metadata(), accept);
        var released = interceptor.interceptCall(call(cleanup), new Metadata(), accept);
        var pending = call(cleanup);
        var waiter = new AtomicReference<Thread>();
        var finished = new CountDownLatch(1);
        doAnswer(invocation -> {
            finished.countDown();
            return null;
        }).when(pending).close(any(Status.class), any(Metadata.class));

        try {
            interceptor.interceptCall(pending, new Metadata(), (tracked, headers) -> {
                ConcurrencyThrottleInterceptor.runTermination(() -> {
                    waiter.set(Thread.currentThread());
                    tracked.close(Status.OK, new Metadata());
                });
                return new ServerCall.Listener<>() { };
            });
            assertEquals(3, interceptor.getCurrentInFlightRequests());
            released.onCancel();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            verify(pending).close(argThat(status -> status.getCode() == Status.Code.OK), any(Metadata.class));
            assertTrue(waiter.get().join(Duration.ofSeconds(2)));
            assertEquals(2, interceptor.getCurrentInFlightRequests());
        } finally {
            released.onCancel();
            retained.onCancel();
            ordinary.onCancel();
        }
        assertEquals(0, interceptor.getCurrentInFlightRequests());
    }

    @Test
    void shouldStopWaitingTerminationsBeforeForcedShutdown() throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, 1_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var active = interceptor.interceptCall(call(cleanup), new Metadata(),
                (tracked, headers) -> new ServerCall.Listener<>() { });
        var pending = call(cleanup);
        var executions = new AtomicInteger();
        var waiter = new AtomicReference<Thread>();
        var finished = new CountDownLatch(1);
        doAnswer(invocation -> {
            waiter.set(Thread.currentThread());
            finished.countDown();
            return null;
        }).when(pending).close(any(Status.class), any(Metadata.class));

        try {
            interceptor.interceptCall(pending, new Metadata(), (tracked, headers) -> {
                ConcurrencyThrottleInterceptor.runTermination(() -> executions.incrementAndGet());
                return new ServerCall.Listener<>() { };
            });
            interceptor.stopTerminationWaiting();
        } finally {
            active.onCancel();
        }

        assertTrue(finished.await(2, TimeUnit.SECONDS));
        verify(pending).close(argThat(status -> status.getCode() == Status.Code.UNAVAILABLE), any(Metadata.class));
        assertTrue(waiter.get().join(Duration.ofSeconds(2)));
        assertEquals(0, executions.get());
        assertEquals(0, interceptor.getCurrentInFlightRequests());
    }

    @ParameterizedTest
    @CsvSource({"false, true", "true, false", "true, true"})
    void shouldRejectUncommittedWaiterThatAcquiredPermits(boolean cancelled, boolean forcedShutdown)
            throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, 5_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var holder = interceptor.interceptCall(call(cleanup), new Metadata(), (tracked, headers) ->
                new ServerCall.Listener<>() { });
        var pending = call(cleanup);
        var result = new AtomicReference<Status>();
        var finished = new CountDownLatch(1);
        var executions = new AtomicInteger();
        doAnswer(invocation -> {
            result.set(invocation.getArgument(0));
            finished.countDown();
            return null;
        }).when(pending).close(any(Status.class), any(Metadata.class));

        var slots = (Semaphore) field(interceptor, "terminationSlots");
        try (var context = Context.current().withCancellation()) {
            context.run(() -> interceptor.interceptCall(pending, new Metadata(), (tracked, headers) -> {
                ConcurrencyThrottleInterceptor.runTermination(executions::incrementAndGet);
                return new ServerCall.Listener<>() { };
            }));
            await(slots::hasQueuedThreads);
            synchronized (field(interceptor, "waitingLock")) {
                holder.onCancel();
                await(() -> slots.availablePermits() == 0 && interceptor.getCurrentInFlightRequests() == 1);
                if (cancelled) {
                    context.cancel(null);
                }
                if (forcedShutdown) {
                    interceptor.stopTerminationWaiting();
                }
            }
            await(() -> interceptor.getCurrentInFlightRequests() == 0 && slots.availablePermits() == 1);
            assertEquals(0, executions.get());
            assertEquals(0, interceptor.getWaitingTerminationCount());
            if (cancelled) {
                verify(pending, never()).close(any(Status.class), any(Metadata.class));
            } else {
                assertTrue(finished.await(2, TimeUnit.SECONDS));
                assertEquals(Status.Code.UNAVAILABLE, result.get().getCode());
            }
        } finally {
            holder.onCancel();
            interceptor.stopTerminationWaiting();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldRejectIfClientDeadlineExpiresBeforeAdmissionCommit(boolean forcedShutdown) throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, 5_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var holder = interceptor.interceptCall(call(cleanup), new Metadata(), (tracked, headers) ->
                new ServerCall.Listener<>() { });
        var elapsed = new AtomicLong();
        var clock = new Deadline.Ticker() {
            @Override
            public long nanoTime() {
                return elapsed.get();
            }
        };
        var pending = call(cleanup);
        var closed = new CountDownLatch(1);
        var executions = new AtomicInteger();
        doAnswer(invocation -> {
            closed.countDown();
            return null;
        }).when(pending).close(any(Status.class), any(Metadata.class));

        var slots = (Semaphore) field(interceptor, "terminationSlots");
        try (var scheduler = Executors.newSingleThreadScheduledExecutor();
                var context = Context.current().withDeadline(Deadline.after(10, TimeUnit.SECONDS, clock), scheduler)) {
            context.run(() -> interceptor.interceptCall(pending, new Metadata(), (tracked, headers) -> {
                ConcurrencyThrottleInterceptor.runTermination(executions::incrementAndGet);
                return new ServerCall.Listener<>() { };
            }));
            await(slots::hasQueuedThreads);
            synchronized (field(interceptor, "waitingLock")) {
                holder.onCancel();
                await(() -> slots.availablePermits() == 0 && interceptor.getCurrentInFlightRequests() == 1);
                elapsed.set(TimeUnit.SECONDS.toNanos(11));
                if (forcedShutdown) {
                    interceptor.stopTerminationWaiting();
                }
            }
            assertTrue(closed.await(2, TimeUnit.SECONDS));
            var expected = forcedShutdown ? Status.Code.UNAVAILABLE : Status.Code.DEADLINE_EXCEEDED;
            verify(pending).close(argThat(status -> status.getCode() == expected), any(Metadata.class));
            await(() -> interceptor.getCurrentInFlightRequests() == 0 && slots.availablePermits() == 1);
            assertEquals(0, executions.get());
            assertEquals(0, interceptor.getWaitingTerminationCount());
            assertEquals(1, slots.availablePermits());
        } finally {
            holder.onCancel();
            interceptor.stopTerminationWaiting();
        }
    }

    @Test
    void shouldDrainWaiterRegisteredBeforeShutdownWhoseDispatchHasNotReturned() throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, 5_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var holder = interceptor.interceptCall(call(cleanup), new Metadata(), (tracked, headers) ->
                new ServerCall.Listener<>() { });
        var pending = call(cleanup);
        var registered = new CountDownLatch(1);
        var resumeDispatch = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var executions = new AtomicInteger();
        doAnswer(invocation -> {
            closed.countDown();
            return null;
        }).when(pending).close(any(Status.class), any(Metadata.class));
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var dispatch = threads.submit(() -> interceptor.interceptCall(pending, new Metadata(), (tracked, headers) -> {
                registered.countDown();
                try {
                    assertTrue(resumeDispatch.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                ConcurrencyThrottleInterceptor.runTermination(executions::incrementAndGet);
                return new ServerCall.Listener<>() { };
            }));
            try {
                assertTrue(registered.await(2, TimeUnit.SECONDS));
                assertEquals(1, interceptor.getWaitingTerminationCount());
                interceptor.stopTerminationWaiting();
                holder.onCancel();
            } finally {
                resumeDispatch.countDown();
                holder.onCancel();
            }
            dispatch.get(2, TimeUnit.SECONDS);
            assertTrue(closed.await(2, TimeUnit.SECONDS));
            verify(pending).close(argThat(status -> status.getCode() == Status.Code.UNAVAILABLE), any(Metadata.class));
            assertEquals(0, executions.get());
            assertEquals(0, interceptor.getWaitingTerminationCount());
            assertEquals(0, interceptor.getCurrentInFlightRequests());
        }
    }

    @Test
    void shouldAllowAnAdmittedWaiterToFinishDuringForcedShutdown() throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, 5_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var holder = interceptor.interceptCall(call(cleanup), new Metadata(), (tracked, headers) ->
                new ServerCall.Listener<>() { });
        var pending = call(cleanup);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        doAnswer(invocation -> {
            completed.countDown();
            return null;
        }).when(pending).close(any(Status.class), any(Metadata.class));
        try {
            interceptor.interceptCall(pending, new Metadata(), (tracked, headers) -> {
                ConcurrencyThrottleInterceptor.runTermination(() -> {
                    started.countDown();
                    try {
                        assertTrue(finish.await(2, TimeUnit.SECONDS));
                        tracked.close(Status.OK, new Metadata());
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        tracked.close(Status.CANCELLED, new Metadata());
                    }
                });
                return new ServerCall.Listener<>() { };
            });
            holder.onCancel();
            assertTrue(started.await(2, TimeUnit.SECONDS));
            interceptor.stopTerminationWaiting();
            assertEquals(0, interceptor.getWaitingTerminationCount());
            assertEquals(1, interceptor.getCurrentInFlightRequests());
            var afterCutoff = call(cleanup);
            interceptor.interceptCall(afterCutoff, new Metadata(), (tracked, headers) -> {
                throw new AssertionError("call entered after forced shutdown");
            });
            verify(afterCutoff).close(argThat(status -> status.getCode() == Status.Code.UNAVAILABLE),
                    any(Metadata.class));
        } finally {
            holder.onCancel();
            finish.countDown();
        }
        assertTrue(completed.await(2, TimeUnit.SECONDS));
        verify(pending).close(argThat(status -> status.getCode() == Status.Code.OK), any(Metadata.class));
        var slots = (Semaphore) field(interceptor, "terminationSlots");
        await(() -> interceptor.getCurrentInFlightRequests() == 0 && slots.availablePermits() == 1);
        var afterDrain = call(cleanup);
        interceptor.interceptCall(afterDrain, new Metadata(), (tracked, headers) -> {
            throw new AssertionError("call entered after forced shutdown with spare capacity");
        });
        verify(afterDrain).close(argThat(status -> status.getCode() == Status.Code.UNAVAILABLE), any(Metadata.class));
        assertEquals(0, interceptor.getCurrentInFlightRequests());
        assertEquals(1, slots.availablePermits());
    }

    @Test
    void shouldReserveReleasedSlotsForQueuedTerminationsWhenLaterCallsArrive() throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(4, 4, 5_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        ServerCallHandler<SessionInfo, SessionTerminationStatus> accept =
                (tracked, headers) -> new ServerCall.Listener<>() { };
        var ordinary = List.of(interceptor.interceptCall(call(normalMethod()), new Metadata(), accept),
                interceptor.interceptCall(call(normalMethod()), new Metadata(), accept));
        var active = List.of(interceptor.interceptCall(call(cleanup), new Metadata(), accept),
                interceptor.interceptCall(call(cleanup), new Metadata(), accept));
        var slots = (Semaphore) field(interceptor, "executionSlots");
        var firstTwo = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var started = ConcurrentHashMap.<Integer>newKeySet();
        try (var cancelled = Context.current().withCancellation();
                var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            cancelled.run(() -> startPending(interceptor, -1, started, firstTwo, release));
            await(() -> slots.getQueueLength() == 1);
            startPending(interceptor, 1, started, firstTwo, release);
            var terminationSlots = (Semaphore) field(interceptor, "terminationSlots");
            await(() -> terminationSlots.getQueueLength() == 1);
            startPending(interceptor, 2, started, firstTwo, release);
            await(() -> terminationSlots.getQueueLength() == 2);
            cancelled.cancel(null);
            await(() -> interceptor.getWaitingTerminationCount() == 2 && slots.getQueueLength() == 1
                    && terminationSlots.getQueueLength() == 1);

            var newcomers = callers.submit(() -> {
                for (int i = 3; i < 11; i++) {
                    startPending(interceptor, i, started, firstTwo, release);
                }
            });
            try {
                active.forEach(ServerCall.Listener::onCancel);
                assertTrue(firstTwo.await(2, TimeUnit.SECONDS));
                assertEquals(Set.of(1, 2), started);
            } finally {
                release.countDown();
            }
            newcomers.get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            active.forEach(ServerCall.Listener::onCancel);
            ordinary.forEach(ServerCall.Listener::onCancel);
        }
        await(() -> interceptor.getWaitingTerminationCount() == 0 && interceptor.getCurrentInFlightRequests() == 0);
        assertFalse(started.contains(-1), "cancelled waiter executed");
    }

    private static void startPending(ConcurrencyThrottleInterceptor interceptor, int id, Set<Integer> started,
            CountDownLatch firstTwo, CountDownLatch release) {
        interceptor.interceptCall(call(StatementServiceGrpc.getTerminateSessionMethod()), new Metadata(),
                (tracked, headers) -> {
                    ConcurrencyThrottleInterceptor.runTermination(() -> {
                        started.add(id);
                        firstTwo.countDown();
                        try {
                            assertTrue(release.await(3, TimeUnit.SECONDS));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        } finally {
                            tracked.close(Status.OK, new Metadata());
                        }
                    });
                    return new ServerCall.Listener<>() { };
                });
    }

    @Test
    void shouldReleaseWaitingPositionIfDispatchRejects() {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, 5_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var holder = interceptor.interceptCall(call(cleanup), new Metadata(), (tracked, headers) ->
                new ServerCall.Listener<>() { });
        var pending = call(cleanup);
        var metadata = new Metadata();
        try {
            assertThrows(RejectedExecutionException.class,
                    () -> interceptor.interceptCall(pending, metadata, (tracked, headers) -> {
                        throw new RejectedExecutionException("test dispatch");
                    }));
            assertEquals(0, interceptor.getWaitingTerminationCount());
            assertEquals(1, interceptor.getCurrentInFlightRequests());
        } finally {
            holder.onCancel();
        }
        assertEquals(0, interceptor.getCurrentInFlightRequests());
    }

    @Test
    void shouldReleaseBothPermitsIfDeferredHandlerThrows() throws Exception {
        var interceptor = ConcurrencyThrottleInterceptor.withTerminationBacklog(2, 2, 5_000);
        var cleanup = StatementServiceGrpc.getTerminateSessionMethod();
        var holder = interceptor.interceptCall(call(cleanup), new Metadata(), (tracked, headers) ->
                new ServerCall.Listener<>() { });
        var pending = call(cleanup);
        var closed = new CountDownLatch(1);
        doAnswer(invocation -> {
            closed.countDown();
            return null;
        }).when(pending).close(any(Status.class), any(Metadata.class));
        try {
            interceptor.interceptCall(pending, new Metadata(), (tracked, headers) -> {
                ConcurrencyThrottleInterceptor.runTermination(() -> {
                    throw new IllegalStateException("test deferred handler");
                });
                return new ServerCall.Listener<>() { };
            });
        } finally {
            holder.onCancel();
        }
        assertTrue(closed.await(2, TimeUnit.SECONDS));
        verify(pending).close(argThat(status -> status.getCode() == Status.Code.INTERNAL), any(Metadata.class));
        var slots = (Semaphore) field(interceptor, "terminationSlots");
        await(() -> interceptor.getCurrentInFlightRequests() == 0 && slots.availablePermits() == 1);
        assertEquals(0, interceptor.getWaitingTerminationCount());
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(100_000);
        }
        assertTrue(condition.getAsBoolean(), "admission state did not converge");
    }

    private static MethodDescriptor<SessionInfo, SessionTerminationStatus> normalMethod() {
        return StatementServiceGrpc.getTerminateSessionMethod().toBuilder()
                .setFullMethodName("test.Service/normal").build();
    }

    @SuppressWarnings("unchecked")
    private static ServerCall<SessionInfo, SessionTerminationStatus> call(
            MethodDescriptor<SessionInfo, SessionTerminationStatus> method) {
        ServerCall<SessionInfo, SessionTerminationStatus> call = mock(ServerCall.class);
        when(call.getMethodDescriptor()).thenReturn(method);
        return call;
    }

    private static void assertRejected(ServerCall<SessionInfo, SessionTerminationStatus> call) {
        verify(call).close(argThat(status -> status.getCode() == Status.Code.RESOURCE_EXHAUSTED), any(Metadata.class));
    }
}
