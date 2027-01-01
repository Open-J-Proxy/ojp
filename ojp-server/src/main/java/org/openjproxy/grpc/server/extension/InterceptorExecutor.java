package org.openjproxy.grpc.server.extension;

import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;

/**
 * Executes a preordered set of interceptors around one synchronous operation.
 */
public final class InterceptorExecutor {
    private static final Logger logger = LoggerFactory.getLogger(InterceptorExecutor.class);

    private final List<RequestInterceptor> interceptors;
    private final ThreadLocal<Boolean> executing = ThreadLocal.withInitial(() -> false);

    public InterceptorExecutor(List<RequestInterceptor> interceptors) {
        this.interceptors = List.copyOf(interceptors);
    }

    public boolean isEmpty() {
        return interceptors.isEmpty();
    }

    /**
     * The terminal operation must propagate its failure rather than send a failure
     * response and return normally. Response ownership remains with the caller.
     */
    public void execute(RequestContext context, Operation operation) throws Exception {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(operation, "operation");
        if (interceptors.isEmpty()) {
            operation.run();
            return;
        }
        if (Boolean.TRUE.equals(executing.get())) {
            throw new IllegalStateException("Recursive interceptor execution is not permitted");
        }
        executing.set(true);
        try {
            Invocation invocation = new Invocation(context, operation);
            invoke(invocation, 0);
        } finally {
            executing.remove();
        }
    }

    private void invoke(Invocation invocation, int index) throws Exception {
        if (index == interceptors.size()) {
            invocation.operation.run();
            invocation.completed = true;
            return;
        }

        Continuation continuation = new Continuation(invocation, index + 1);
        Throwable interceptorFailure = null;
        try {
            interceptors.get(index).intercept(invocation.context, continuation);
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable exception) {
            interceptorFailure = exception;
        } finally {
            continuation.active = false;
        }

        if (continuation.failure != null) {
            if (interceptorFailure != null && interceptorFailure != continuation.failure) {
                continuation.failure.addSuppressed(interceptorFailure);
            }
            rethrow(continuation.failure);
        }
        if (interceptorFailure != null) {
            if (invocation.completed) {
                logger.warn("Interceptor failed after the operation completed", interceptorFailure);
                return;
            }
            rethrow(interceptorFailure);
        }
        if (!continuation.called) {
            throw new IllegalStateException("Interceptor returned without proceeding or rejecting the request");
        }
    }

    private static void rethrow(Throwable failure) throws Exception {
        if (failure instanceof Exception exception) {
            throw exception;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new RuntimeException(failure);
    }

    @FunctionalInterface
    public interface Operation {
        void run() throws Exception;
    }

    private static final class Invocation {
        private final RequestContext context;
        private final Operation operation;
        private boolean completed;

        private Invocation(RequestContext context, Operation operation) {
            this.context = context;
            this.operation = operation;
        }
    }

    private final class Continuation implements InterceptorChain {
        private final Invocation invocation;
        private final int index;
        private final Thread owner = Thread.currentThread();
        private boolean active = true;
        private boolean called;
        private Throwable failure;

        private Continuation(Invocation invocation, int index) {
            this.invocation = invocation;
            this.index = index;
        }

        @Override
        public void proceed() throws Exception {
            if (Thread.currentThread() != owner || !active) {
                throw new IllegalStateException("Continuation is outside its execution scope");
            }
            if (called) {
                throw new IllegalStateException("Continuation has already been invoked");
            }
            called = true;
            try {
                invoke(invocation, index);
            } catch (Throwable exception) {
                failure = exception;
                rethrow(exception);
            }
        }
    }
}
