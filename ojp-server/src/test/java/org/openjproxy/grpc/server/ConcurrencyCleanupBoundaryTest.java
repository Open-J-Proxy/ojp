package org.openjproxy.grpc.server;

import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.SessionTerminationStatus;
import com.openjproxy.grpc.StatementServiceGrpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConcurrencyCleanupBoundaryTest {

    @Test
    void shouldAdmitOneNormalCallWhenOnlyOneSlotCanBeServed() {
        assertSingleNormalSlot(1, 4);
        assertSingleNormalSlot(8, 1);
    }

    @Test
    void shouldBypassAdmissionAccountingWhenTheGlobalCapIsDisabled() {
        var limiter = new ConcurrencyThrottleInterceptor(0, 1);
        var listener = limiter.interceptCall(normalCall(), new Metadata(), accept());
        assertEquals(0, limiter.getCurrentInFlightRequests());
        listener.onCancel();
        assertEquals(0, limiter.getCurrentInFlightRequests());
    }

    private static void assertSingleNormalSlot(int global, int workers) {
        var limiter = new ConcurrencyThrottleInterceptor(global, workers);
        var first = limiter.interceptCall(normalCall(), new Metadata(), accept());
        limiter.interceptCall(normalCall(), new Metadata(), (call, headers) -> {
            throw new AssertionError("A second normal call was admitted");
        });
        assertEquals(1, limiter.getCurrentInFlightRequests());
        first.onCancel();
        assertEquals(0, limiter.getCurrentInFlightRequests());
    }

    private static ServerCallHandler<SessionInfo, SessionTerminationStatus> accept() {
        return (call, headers) -> new ServerCall.Listener<>() { };
    }

    @SuppressWarnings("unchecked")
    private static ServerCall<SessionInfo, SessionTerminationStatus> normalCall() {
        ServerCall<SessionInfo, SessionTerminationStatus> call = mock(ServerCall.class);
        when(call.getMethodDescriptor()).thenReturn(StatementServiceGrpc.getTerminateSessionMethod().toBuilder()
                .setFullMethodName("test.Service/normal").build());
        return call;
    }
}
