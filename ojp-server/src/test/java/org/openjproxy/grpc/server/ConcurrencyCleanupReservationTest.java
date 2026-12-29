package org.openjproxy.grpc.server;

import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.SessionTerminationStatus;
import com.openjproxy.grpc.StatementServiceGrpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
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
