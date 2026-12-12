package org.openjproxy.grpc.server.action.streaming;

import com.google.protobuf.ByteString;
import com.openjproxy.grpc.LobDataBlock;
import com.openjproxy.grpc.LobReference;
import com.openjproxy.grpc.LobType;
import com.openjproxy.grpc.ReadLobRequest;
import com.openjproxy.grpc.SessionInfo;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.openjproxy.grpc.server.SessionManager;
import org.openjproxy.grpc.server.action.ActionContext;

import java.sql.Clob;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReadLobActionTest {

    @Test
    void shouldReturnEmptyBlockWhenClobHasNoCharacters() throws Exception {
        SessionInfo session = SessionInfo.newBuilder().setSessionUUID("test-session").build();
        Clob clob = mock(Clob.class);
        when(clob.length()).thenReturn(0L);
        SessionManager sessionManager = mock(SessionManager.class);
        when(sessionManager.<Clob>getLob(session, "empty-clob")).thenReturn(clob);
        ActionContext context = mock(ActionContext.class);
        when(context.getSessionManager()).thenReturn(sessionManager);
        ReadLobRequest request = ReadLobRequest.newBuilder()
                .setLobReference(LobReference.newBuilder()
                        .setSession(session)
                        .setUuid("empty-clob")
                        .setLobType(LobType.LT_CLOB))
                .setPosition(1)
                .setLength(Integer.MAX_VALUE)
                .build();
        @SuppressWarnings("unchecked")
        StreamObserver<com.openjproxy.grpc.LobDataBlock> responseObserver = mock(StreamObserver.class);

        ReadLobAction.getInstance().execute(context, request, responseObserver);

        verify(clob, never()).getCharacterStream(1, 0);
        verify(responseObserver).onNext(org.mockito.ArgumentMatchers.argThat(
                (LobDataBlock block) -> block.getData().equals(ByteString.EMPTY)));
        verify(responseObserver).onCompleted();
    }
}
