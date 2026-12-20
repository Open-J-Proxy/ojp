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
import org.openjproxy.grpc.TerminationRejection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TerminationRejectionMarkerTest {

    @Test
    void shouldMarkOnlyTerminationRejectedBeforeDispatchAtGlobalLimit() {
        var interceptor = new ConcurrencyThrottleInterceptor(2, 2);
        var termination = StatementServiceGrpc.getTerminateSessionMethod();
        var normal = termination.toBuilder().setFullMethodName("test.Service/normal").build();
        ServerCallHandler<SessionInfo, SessionTerminationStatus> accept =
                (call, headers) -> new ServerCall.Listener<>() { };

        var activeNormal = interceptor.interceptCall(call(normal), new Metadata(), accept);
        var excessNormal = call(normal);
        interceptor.interceptCall(excessNormal, new Metadata(), TerminationRejectionMarkerTest::unexpectedDispatch);
        assertRejection(excessNormal, false);

        var activeTermination = interceptor.interceptCall(call(termination), new Metadata(), accept);
        var excessTermination = call(termination);
        interceptor.interceptCall(excessTermination, new Metadata(), TerminationRejectionMarkerTest::unexpectedDispatch);
        assertRejection(excessTermination, true);

        activeTermination.onCancel();
        var handlerFailure = call(termination);
        interceptor.interceptCall(handlerFailure, new Metadata(), (call, headers) -> {
            call.close(Status.RESOURCE_EXHAUSTED, new Metadata());
            return new ServerCall.Listener<>() { };
        });
        assertRejection(handlerFailure, false);
        activeNormal.onCancel();
        assertEquals(0, interceptor.getCurrentInFlightRequests());
    }

    private static ServerCall.Listener<SessionInfo> unexpectedDispatch(
            ServerCall<SessionInfo, SessionTerminationStatus> call, Metadata headers) {
        throw new AssertionError("Rejected RPC reached its handler");
    }

    @SuppressWarnings("unchecked")
    private static ServerCall<SessionInfo, SessionTerminationStatus> call(
            MethodDescriptor<SessionInfo, SessionTerminationStatus> method) {
        ServerCall<SessionInfo, SessionTerminationStatus> call = mock(ServerCall.class);
        when(call.getMethodDescriptor()).thenReturn(method);
        return call;
    }

    private static void assertRejection(ServerCall<SessionInfo, SessionTerminationStatus> call, boolean marked) {
        verify(call).close(argThat(status -> status.getCode() == Status.Code.RESOURCE_EXHAUSTED),
                argThat(trailers -> marked
                        ? TerminationRejection.GLOBAL_RPC_LIMIT.equals(trailers.get(TerminationRejection.REASON))
                        : !trailers.containsKey(TerminationRejection.REASON)));
    }
}
