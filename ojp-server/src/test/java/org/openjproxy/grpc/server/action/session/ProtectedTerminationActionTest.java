package org.openjproxy.grpc.server.action.session;

import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.SessionTerminationStatus;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openjproxy.grpc.server.SessionManagerImpl;
import org.openjproxy.grpc.server.action.ActionContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProtectedTerminationActionTest {

    @Test
    void shouldRejectReplacementBeforeLookingUpSession() {
        var previous = new SessionManagerImpl();
        var replacement = spy(new SessionManagerImpl());
        assertNotEquals(previous.getIncarnationId(), replacement.getIncarnationId());
        var context = mock(ActionContext.class);
        when(context.getSessionManager()).thenReturn(replacement);
        var request = requestFor(previous);
        var observer = observer();

        TerminateSessionAction.getInstance().execute(context, request, observer);

        var error = ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(error.capture());
        assertEquals(Status.Code.FAILED_PRECONDITION, Status.fromThrowable(error.getValue()).getCode());
        verify(observer, never()).onNext(any());
        verify(replacement, never()).getSession(any());
    }

    @Test
    void shouldConfirmOwnerOfAlreadyRemovedSession() {
        var manager = new SessionManagerImpl();
        var context = mock(ActionContext.class);
        when(context.getSessionManager()).thenReturn(manager);
        var observer = observer();

        TerminateSessionAction.getInstance().execute(context, requestFor(manager), observer);

        var response = ArgumentCaptor.forClass(SessionTerminationStatus.class);
        verify(observer).onNext(response.capture());
        assertTrue(response.getValue().getTerminated());
        assertEquals(manager.getIncarnationId(), response.getValue().getValidatedOwnerIncarnationId());
        verify(observer).onCompleted();
        verify(observer, never()).onError(any());
    }

    private static SessionInfo requestFor(SessionManagerImpl manager) {
        return SessionInfo.newBuilder().setSessionUUID("removed")
                .setExpectedOwnerIncarnationId(manager.getIncarnationId()).build();
    }

    @SuppressWarnings("unchecked")
    private static StreamObserver<SessionTerminationStatus> observer() {
        return mock(StreamObserver.class);
    }
}
