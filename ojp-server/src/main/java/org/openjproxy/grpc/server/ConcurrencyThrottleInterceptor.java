package org.openjproxy.grpc.server;

import com.openjproxy.grpc.StatementServiceGrpc;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import lombok.extern.slf4j.Slf4j;
import org.openjproxy.grpc.TerminationRejection;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Interceptor that limits concurrent in-flight gRPC requests and fast-fails when overloaded.
 */
@Slf4j
public class ConcurrencyThrottleInterceptor implements ServerInterceptor {

    private static final String TERMINATE_SESSION = StatementServiceGrpc.getTerminateSessionMethod().getFullMethodName();

    private final int maxConcurrentRequests;
    private final int maxNormalRequests;
    private int currentInFlightRequests;
    private int normalInFlightRequests;

    public ConcurrencyThrottleInterceptor(int maxConcurrentRequests) {
        this(maxConcurrentRequests, Integer.MAX_VALUE);
    }

    ConcurrencyThrottleInterceptor(int maxConcurrentRequests, int executorThreads) {
        this.maxConcurrentRequests = maxConcurrentRequests;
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
            log.warn("Request rejected due to concurrency limit: method={}, inFlight={}, maxConcurrentRequests={}",
                    methodName, getCurrentInFlightRequests(), maxConcurrentRequests);
            Metadata trailers = new Metadata();
            if (cleanup) {
                trailers.put(TerminationRejection.REASON, TerminationRejection.GLOBAL_RPC_LIMIT);
            }
            call.close(Status.RESOURCE_EXHAUSTED.withDescription("Server overloaded: too many concurrent requests"),
                    trailers);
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
        }
    }

    /**
     * Exposed for tests to validate in-flight accounting.
     */
    synchronized int getCurrentInFlightRequests() {
        return currentInFlightRequests;
    }
}
