package org.openjproxy.grpc.server.action.transaction;

import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.XaIsSameRMRequest;
import com.openjproxy.grpc.XaIsSameRMResponse;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openjproxy.grpc.server.Session;
import org.openjproxy.grpc.server.SessionManager;
import org.openjproxy.grpc.server.action.ActionContext;

import javax.transaction.xa.XAResource;
import javax.transaction.xa.XAException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class XaIsSameRMActionTest {
    private final SessionInfo first = SessionInfo.newBuilder().setSessionUUID("first").build();
    private final SessionInfo second = SessionInfo.newBuilder().setSessionUUID("second").build();
    private final ActionContext context = mock(ActionContext.class);
    private final SessionManager sessions = mock(SessionManager.class);
    private final Session firstSession = mock(Session.class);
    private final Session secondSession = mock(Session.class);
    private final XAResource firstResource = mock(XAResource.class);
    private final XAResource secondResource = mock(XAResource.class);
    @SuppressWarnings("unchecked")
    private final StreamObserver<XaIsSameRMResponse> observer = mock(StreamObserver.class);

    @BeforeEach
    void setUp() {
        when(context.getSessionManager()).thenReturn(sessions);
    }

    @Test
    void shouldReturnFalseWhenSecondSessionIsNotLocal() {
        validFirst();
        execute(second);
        verify(observer).onNext(XaIsSameRMResponse.newBuilder().setIsSame(false).build());
        verify(observer).onCompleted();
        verify(observer, never()).onError(any());
    }

    @Test
    void shouldReturnErrorWhenFirstSessionIsMissing() {
        execute(second);
        verify(observer).onError(any());
        verify(observer, never()).onNext(any());
    }

    @Test
    void shouldReturnErrorWhenFirstSessionIsNotXa() {
        when(sessions.getSession(first)).thenReturn(firstSession);
        execute(second);
        verify(observer).onError(any());
        verify(observer, never()).onNext(any());
    }

    @Test
    void shouldReturnErrorWhenFirstSessionHasNoXaResource() {
        when(sessions.getSession(first)).thenReturn(firstSession);
        when(firstSession.isXA()).thenReturn(true);
        execute(second);
        verify(observer).onError(any());
        verify(observer, never()).onNext(any());
    }

    @Test
    void shouldReturnErrorWhenSecondSessionIdIsEmpty() {
        validFirst();
        execute(SessionInfo.getDefaultInstance());
        verify(observer).onError(any());
        verify(observer, never()).onNext(any());
    }

    @Test
    void shouldReturnErrorWhenSecondSessionIsNotXa() {
        validFirst();
        when(sessions.getSession(second)).thenReturn(secondSession);
        execute(second);
        verify(observer).onError(any());
        verify(observer, never()).onNext(any());
    }

    @Test
    void shouldReturnErrorWhenSecondSessionHasNoXaResource() {
        validFirst();
        when(sessions.getSession(second)).thenReturn(secondSession);
        when(secondSession.isXA()).thenReturn(true);
        execute(second);
        verify(observer).onError(any());
        verify(observer, never()).onNext(any());
    }

    @Test
    void shouldDelegateWhenBothSessionsAreLocal() throws Exception {
        validSessions();
        when(firstResource.isSameRM(secondResource)).thenReturn(true);
        execute(second);
        verify(observer).onNext(XaIsSameRMResponse.newBuilder().setIsSame(true).build());
        verify(observer).onCompleted();
    }

    @Test
    void shouldReturnBackendFalseWhenBothSessionsAreLocal() throws Exception {
        validSessions();
        when(firstResource.isSameRM(secondResource)).thenReturn(false);
        execute(second);
        verify(observer).onNext(XaIsSameRMResponse.newBuilder().setIsSame(false).build());
        verify(observer).onCompleted();
    }

    @Test
    void shouldReturnErrorWhenBackendComparisonFails() throws Exception {
        validSessions();
        when(firstResource.isSameRM(secondResource)).thenThrow(new XAException());
        execute(second);
        verify(observer).onError(any());
        verify(observer, never()).onNext(any());
    }

    private void validSessions() {
        validFirst();
        when(sessions.getSession(second)).thenReturn(secondSession);
        when(secondSession.isXA()).thenReturn(true);
        when(secondSession.getXaResource()).thenReturn(secondResource);
    }

    private void validFirst() {
        when(sessions.getSession(first)).thenReturn(firstSession);
        when(firstSession.isXA()).thenReturn(true);
        when(firstSession.getXaResource()).thenReturn(firstResource);
    }

    private void execute(SessionInfo compared) {
        XaIsSameRMAction.getInstance().execute(context, XaIsSameRMRequest.newBuilder()
                .setSession1(first).setSession2(compared).build(), observer);
    }
}
