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

import java.util.ArrayDeque;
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
    private final int maxNormalRequests;
    private final int maxPendingTerminations;
    private final long terminationAdmissionWaitNanos;
    private final ArrayDeque<DeferredTermination> pendingTerminations = new ArrayDeque<>();
    private int currentInFlightRequests;
    private int normalInFlightRequests;
    private int reservedBacklogEntries;
    private boolean terminationWaitingStopped;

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
        this.maxPendingTerminations = maxPendingTerminations;
        this.terminationAdmissionWaitNanos = TimeUnit.MILLISECONDS.toNanos(terminationAdmissionWaitMillis);
        int sharedCapacity = Math.min(maxConcurrentRequests, executorThreads);
        this.maxNormalRequests = sharedCapacity > 1 ? sharedCapacity - 1 : sharedCapacity;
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
            var pending = cleanup && terminationAdmissionWaitNanos > 0 ? reserveBacklogEntry() : null;
            if (pending != null) {
                return deferCall(call, headers, next, pending);
            }
            log.warn("Request rejected due to concurrency limit: method={}, inFlight={}, maxConcurrentRequests={}",
                    methodName, getCurrentInFlightRequests(), maxConcurrentRequests);
            call.close(OVERLOADED, new Metadata());
            return new ServerCall.Listener<>() { };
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

    private synchronized boolean tryAcquire(boolean cleanup) {
        // Normal calls can block on permits owned by sessions that only termination can release.
        if (currentInFlightRequests >= maxConcurrentRequests
                || (cleanup && (!pendingTerminations.isEmpty() || !hasTerminationRoom()))
                || (!cleanup && normalInFlightRequests >= maxNormalRequests)) {
            return false;
        }
        currentInFlightRequests++;
        if (!cleanup) {
            normalInFlightRequests++;
        }
        return true;
    }

    private synchronized void releaseRequestCounter(AtomicBoolean requestReleased, boolean cleanup) {
        if (requestReleased.compareAndSet(false, true)) {
            currentInFlightRequests--;
            if (!cleanup) {
                normalInFlightRequests--;
            }
            wakePendingTerminations();
        }
    }

    static void runTermination(Runnable terminate) {
        var pending = DEFERRED_TERMINATION.get();
        if (pending == null) {
            terminate.run();
        } else {
            pending.limiter.enqueueTermination(pending, Context.current().wrap(terminate));
        }
    }

    private <ReqT, RespT> ServerCall.Listener<ReqT> deferCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next, DeferredTermination pending) {
        var context = Context.current();
        long expires = System.nanoTime() + terminationAdmissionWaitNanos;
        var callClosed = new AtomicBoolean();
        var trackingCall = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                if (callClosed.compareAndSet(false, true)) {
                    discardBacklogEntry(pending);
                    super.close(status, trailers);
                }
            }
        };

        Context.CancellationListener onCancel = ignored -> discardBacklogEntry(pending);
        context.addListener(onCancel, Runnable::run);
        try {
            var listener = Contexts.interceptCall(context.withValue(DEFERRED_TERMINATION, pending),
                    trackingCall, headers, next);
            // A shared Platform Thread must stay available for the callbacks holding RPC slots.
            Thread.startVirtualThread(context.wrap(() -> {
                Runnable terminate = null;
                try {
                    terminate = awaitTerminationSlot(pending, expires);
                    if (!context.isCancelled()) {
                        if (terminate != null) {
                            terminate.run();
                        } else {
                            trackingCall.close(unavailableTerminationStatus(), new Metadata());
                        }
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    if (!context.isCancelled()) {
                        trackingCall.close(Status.CANCELLED, new Metadata());
                    }
                } finally {
                    if (terminate != null) {
                        releaseDeferredExecution();
                    } else {
                        discardBacklogEntry(pending);
                    }
                    context.removeListener(onCancel);
                }
            }));
            return listener;
        } catch (RuntimeException | Error failure) {
            context.removeListener(onCancel);
            discardBacklogEntry(pending);
            throw failure;
        }
    }

    private synchronized DeferredTermination reserveBacklogEntry() {
        if (terminationWaitingStopped || reservedBacklogEntries >= maxPendingTerminations) {
            return null;
        }
        reservedBacklogEntries++;
        return new DeferredTermination(this);
    }

    private synchronized void enqueueTermination(DeferredTermination pending, Runnable terminate) {
        if (pending.reserved) {
            pending.terminate = terminate;
            pendingTerminations.addLast(pending);
            wakePendingTerminations();
        }
    }

    private synchronized Runnable awaitTerminationSlot(DeferredTermination pending, long expires)
            throws InterruptedException {
        while (pending.reserved && !terminationWaitingStopped) {
            long remaining = expires - System.nanoTime();
            if (remaining <= 0) {
                discardBacklogEntry(pending);
                return null;
            }
            // Only complete requests compete in FIFO order.
            if (pendingTerminations.peekFirst() == pending
                    && hasTerminationRoom()) {
                currentInFlightRequests++;
                discardBacklogEntry(pending);
                return pending.terminate;
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return null;
    }

    private synchronized void discardBacklogEntry(DeferredTermination pending) {
        if (pending.reserved) {
            pending.reserved = false;
            reservedBacklogEntries--;
            pendingTerminations.remove(pending);
            notifyAll();
        }
    }

    synchronized void stopTerminationWaiting() {
        terminationWaitingStopped = true;
        notifyAll();
    }

    private synchronized Status unavailableTerminationStatus() {
        return terminationWaitingStopped ? Status.UNAVAILABLE.withDescription("Server shutting down") : OVERLOADED;
    }

    private synchronized void releaseDeferredExecution() {
        currentInFlightRequests--;
        wakePendingTerminations();
    }

    private boolean hasTerminationRoom() {
        // Keep at least one execution slot available to ordinary calls when the limit permits it.
        // The execution limit is independent of whether backlog waiting is enabled.
        int maxActiveTerminations = maxPendingTerminations == 0 ? maxConcurrentRequests
                : Math.max(1, maxConcurrentRequests - 1);
        return currentInFlightRequests < maxConcurrentRequests
                && currentInFlightRequests - normalInFlightRequests < maxActiveTerminations;
    }

    private synchronized void wakePendingTerminations() {
        if (!pendingTerminations.isEmpty()) {
            notifyAll();
        }
    }

    private static final class DeferredTermination {
        final ConcurrencyThrottleInterceptor limiter;
        boolean reserved = true;
        Runnable terminate;

        DeferredTermination(ConcurrencyThrottleInterceptor limiter) {
            this.limiter = limiter;
        }
    }

    /**
     * Exposed for tests to validate in-flight accounting.
     */
    synchronized int getCurrentInFlightRequests() {
        return currentInFlightRequests;
    }
}
