package org.openjproxy.grpc.server;

import com.openjproxy.grpc.StatementServiceGrpc;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import lombok.extern.slf4j.Slf4j;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Interceptor that limits concurrent in-flight gRPC requests and fast-fails when overloaded.
 */
@Slf4j
public class ConcurrencyThrottleInterceptor implements ServerInterceptor {

    private static final String TERMINATE_SESSION = StatementServiceGrpc.getTerminateSessionMethod().getFullMethodName();

    private static final Context.Key<DeferredTermination> DEFERRED_TERMINATION =
            Context.key("ojp-deferred-termination");
    private static final Status OVERLOADED = Status.RESOURCE_EXHAUSTED
            .withDescription("Server overloaded: too many concurrent requests");

    private final int maxConcurrentRequests;
    private static final Status SHUTTING_DOWN = Status.UNAVAILABLE.withDescription("Server shutting down");

    private final Semaphore executionSlots;
    private final Semaphore normalSlots;
    private final Semaphore terminationSlots;
    private final int maxPendingTerminations;
    private final Object waitingLock = new Object();
    // Registry for bounded admission and forced-shutdown interruption. Semaphores order acquisition.
    private final Set<DeferredTermination> waiting = new HashSet<>();
    private volatile boolean terminationWaitingStopped;
    private final long terminationAdmissionWaitNanos;

    public ConcurrencyThrottleInterceptor(int maxConcurrentRequests) {
        this(maxConcurrentRequests, Integer.MAX_VALUE);
    }

    ConcurrencyThrottleInterceptor(int maxConcurrentRequests, int executorThreads) {
        this(maxConcurrentRequests, executorThreads, 0, 0);
    }

    static ConcurrencyThrottleInterceptor withTerminationBacklog(int maxConcurrentRequests, int executorThreads,
            int terminationAdmissionWaitMillis) {
        int backlog = maxConcurrentRequests > 1 ? Math.min(maxConcurrentRequests, 64) : 0;
        return new ConcurrencyThrottleInterceptor(maxConcurrentRequests, executorThreads, backlog,
                terminationAdmissionWaitMillis);
    }

    private ConcurrencyThrottleInterceptor(int maxConcurrentRequests, int executorThreads, int maxPendingTerminations,
            int terminationAdmissionWaitMillis) {
        this.maxConcurrentRequests = maxConcurrentRequests;
        this.terminationAdmissionWaitNanos = TimeUnit.MILLISECONDS.toNanos(terminationAdmissionWaitMillis);
        int sharedCapacity = Math.min(maxConcurrentRequests, executorThreads);
        executionSlots = new Semaphore(Math.max(0, maxConcurrentRequests), true);
        normalSlots = new Semaphore(Math.max(0, sharedCapacity > 1 ? sharedCapacity - 1 : sharedCapacity));
        terminationSlots = new Semaphore(maxPendingTerminations == 0 ? Math.max(0, maxConcurrentRequests)
                : Math.max(1, maxConcurrentRequests - 1), true);
        this.maxPendingTerminations = maxPendingTerminations;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
            Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        if (maxConcurrentRequests <= 0) {
            return next.startCall(call, headers);
        }

        String methodName = call.getMethodDescriptor().getFullMethodName();
        boolean cleanup = TERMINATE_SESSION.equals(methodName);
        if (!tryAcquire(cleanup)) {
            var pending = cleanup && terminationAdmissionWaitNanos > 0 ? reserveWaiter() : null;
            if (pending != null) {
                return deferCall(call, headers, next, pending);
            }
            if (!cleanup) {
                log.warn("Request rejected due to concurrency limit: method={}, inFlight={}, maxConcurrentRequests={}",
                        methodName, getCurrentInFlightRequests(), maxConcurrentRequests);
            }
            return reject(call, cleanup && terminationWaitingStopped ? SHUTTING_DOWN : OVERLOADED);
        }
        // The volatile read commits immediate admission against the forced-shutdown cutoff.
        if (cleanup && terminationWaitingStopped) {
            releaseExecution(true);
            return reject(call, SHUTTING_DOWN);
        }

        AtomicBoolean requestReleased = new AtomicBoolean(false);
        ServerCall<ReqT, RespT> trackingCall = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                releaseRequestCounter(requestReleased, cleanup);
                super.close(status, trailers);
            }
        };

        ServerCall.Listener<ReqT> listener;
        try {
            listener = next.startCall(trackingCall, headers);
        } catch (RuntimeException | Error failure) {
            releaseRequestCounter(requestReleased, cleanup);
            throw failure;
        }
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(listener) {
            @Override
            public void onCancel() {
                releaseRequestCounter(requestReleased, cleanup);
                super.onCancel();
            }
        };
    }

    private boolean tryAcquire(boolean cleanup) {
        if (!cleanup) {
            if (!normalSlots.tryAcquire()) {
                return false;
            }
            if (executionSlots.tryAcquire()) {
                return true;
            }
            normalSlots.release();
            return false;
        }

        try {
            // Timed zero honours semaphore fairness, even on the immediate path.
            if (!terminationSlots.tryAcquire(0, TimeUnit.NANOSECONDS)) {
                return false;
            }
            boolean acquired = false;
            try {
                acquired = executionSlots.tryAcquire(0, TimeUnit.NANOSECONDS);
                return acquired;
            } finally {
                if (!acquired) {
                    terminationSlots.release();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void releaseRequestCounter(AtomicBoolean requestReleased, boolean cleanup) {
        if (requestReleased.compareAndSet(false, true)) {
            releaseExecution(cleanup);
        }
    }

    private void releaseExecution(boolean cleanup) {
        executionSlots.release();
        (cleanup ? terminationSlots : normalSlots).release();
    }

    private static <T, R> ServerCall.Listener<T> reject(ServerCall<T, R> call, Status status) {
        call.close(status, new Metadata());
        return new ServerCall.Listener<>() { };
    }

    static void runTermination(Runnable terminate) {
        var pending = DEFERRED_TERMINATION.get();
        if (pending == null) {
            terminate.run();
        } else {
            pending.terminate = Context.current().wrap(terminate);
            pending.ready.countDown();
        }
    }

    private DeferredTermination reserveWaiter() {
        synchronized (waitingLock) {
            if (terminationWaitingStopped || waiting.size() >= maxPendingTerminations) {
                return null;
            }
            var pending = new DeferredTermination();
            waiting.add(pending);
            return pending;
        }
    }

    private <T, R> ServerCall.Listener<T> deferCall(ServerCall<T, R> call, Metadata headers,
            ServerCallHandler<T, R> next, DeferredTermination pending) {
        var context = Context.current();
        long budget = terminationAdmissionWaitNanos;
        if (context.getDeadline() != null) {
            budget = Math.min(budget, context.getDeadline().timeRemaining(TimeUnit.NANOSECONDS));
        }
        long expires = System.nanoTime() + Math.max(0, budget);
        var callClosed = new AtomicBoolean();
        var trackingCall = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                if (callClosed.compareAndSet(false, true)) {
                    cancelWait(pending);
                    super.close(status, trailers);
                }
            }
        };
        Context.CancellationListener onCancel = ignored -> cancelWait(pending);
        try {
            var waiter = Thread.ofVirtual().unstarted(context.wrap(
                    () -> runDeferred(pending, context, onCancel, trackingCall, expires)));
            synchronized (waitingLock) {
                pending.waiter = waiter;
            }
            context.addListener(onCancel, Runnable::run);
            var listener = Contexts.interceptCall(context.withValue(DEFERRED_TERMINATION, pending),
                    trackingCall, headers, next);
            // Shared workers must stay available for callbacks on already admitted RPCs.
            waiter.start();
            return listener;
        } catch (RuntimeException | Error failure) {
            removeWaiter(pending);
            context.removeListener(onCancel);
            throw failure;
        }
    }

    private void runDeferred(DeferredTermination pending, Context context, Context.CancellationListener onCancel,
            ServerCall<?, ?> call, long expires) {
        boolean acquired = false;
        boolean registered = true;
        try {
            acquired = !pending.cancelled && !terminationWaitingStopped && awaitTerminationSlot(pending, expires);
            Status rejection = finishWaiting(pending, context, expires, acquired);
            registered = false;
            context.removeListener(onCancel);

            if (!context.isCancelled()) {
                if (rejection == null) {
                    pending.terminate.run();
                } else {
                    call.close(rejection, new Metadata());
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!context.isCancelled()) {
                call.close(terminationWaitingStopped ? SHUTTING_DOWN : Status.CANCELLED, new Metadata());
            }
        } catch (RuntimeException failure) {
            log.error("Deferred termination failed", failure);
            call.close(Status.INTERNAL, new Metadata());
        } finally {
            if (registered) {
                removeWaiter(pending);
                context.removeListener(onCancel);
            }
            if (acquired) {
                releaseExecution(true);
            }
        }
    }

    private Status finishWaiting(DeferredTermination pending, Context context, long expires, boolean acquired) {
        synchronized (waitingLock) {
            waiting.remove(pending);
            if (terminationWaitingStopped) {
                return SHUTTING_DOWN;
            }
            if (pending.cancelled || context.isCancelled()) {
                return Status.CANCELLED;
            }
            if (context.getDeadline() != null && context.getDeadline().isExpired()) {
                return Status.DEADLINE_EXCEEDED;
            }
            // Commit only after both permits are held, under the same lock that publishes the cutoff.
            return acquired && expires - System.nanoTime() > 0 ? null : OVERLOADED;
        }
    }

    private void cancelWait(DeferredTermination pending) {
        synchronized (waitingLock) {
            if (waiting.contains(pending)) {
                pending.cancelled = true;
                pending.interrupt();
            }
        }
    }

    private void removeWaiter(DeferredTermination pending) {
        synchronized (waitingLock) {
            waiting.remove(pending);
        }
    }

    void stopTerminationWaiting() {
        synchronized (waitingLock) {
            terminationWaitingStopped = true;
            waiting.forEach(DeferredTermination::interrupt);
        }
    }

    int getWaitingTerminationCount() {
        synchronized (waitingLock) {
            return waiting.size();
        }
    }

    private boolean awaitTerminationSlot(DeferredTermination pending, long expires) throws InterruptedException {
        if (!pending.ready.await(expires - System.nanoTime(), TimeUnit.NANOSECONDS)
                || !terminationSlots.tryAcquire(expires - System.nanoTime(), TimeUnit.NANOSECONDS)) {
            return false;
        }
        boolean acquired = false;
        try {
            acquired = executionSlots.tryAcquire(expires - System.nanoTime(), TimeUnit.NANOSECONDS);
            return acquired;
        } finally {
            if (!acquired) {
                terminationSlots.release();
            }
        }
    }

    private static final class DeferredTermination {
        private final CountDownLatch ready = new CountDownLatch(1);
        private volatile boolean cancelled;
        private Thread waiter;
        private Runnable terminate;

        private void interrupt() {
            if (waiter != null) {
                waiter.interrupt();
            }
        }
    }

    /** Exposed for tests to validate in-flight accounting. */
    int getCurrentInFlightRequests() {
        return Math.max(0, maxConcurrentRequests) - executionSlots.availablePermits();
    }
}
