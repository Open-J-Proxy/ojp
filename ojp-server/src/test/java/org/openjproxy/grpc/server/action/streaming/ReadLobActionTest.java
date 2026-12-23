package org.openjproxy.grpc.server.action.streaming;

import com.google.protobuf.ByteString;
import com.openjproxy.grpc.LobDataBlock;
import com.openjproxy.grpc.LobReference;
import com.openjproxy.grpc.LobType;
import com.openjproxy.grpc.ReadLobRequest;
import com.openjproxy.grpc.SessionInfo;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.openjproxy.grpc.server.SessionManager;
import org.openjproxy.grpc.server.action.ActionContext;

import javax.sql.rowset.serial.SerialBlob;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.SQLFeatureNotSupportedException;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReadLobActionTest {

    @ParameterizedTest
    @EnumSource(value = LobType.class, names = {"LT_BLOB", "LT_CLOB"})
    void shouldReturnEmptyBlockWithoutOpeningJdbcRangeForEmptyLob(LobType type) throws Exception {
        SessionInfo session = SessionInfo.newBuilder().setSessionUUID("test-session").build();
        Blob blob = mock(Blob.class);
        Clob clob = mock(Clob.class);
        when(blob.getBinaryStream(anyLong(), anyLong())).thenThrow(new SQLFeatureNotSupportedException());
        when(clob.getCharacterStream(anyLong(), anyLong())).thenThrow(new SQLFeatureNotSupportedException());
        SessionManager sessionManager = mock(SessionManager.class);
        when(sessionManager.getLob(session, "empty-lob")).thenReturn(type == LobType.LT_BLOB ? blob : clob);
        ActionContext context = mock(ActionContext.class);
        when(context.getSessionManager()).thenReturn(sessionManager);
        ReadLobRequest request = ReadLobRequest.newBuilder()
                .setLobReference(LobReference.newBuilder()
                        .setSession(session)
                        .setUuid("empty-lob")
                        .setLobType(type))
                .setPosition(1)
                .setLength(Integer.MAX_VALUE)
                .build();
        @SuppressWarnings("unchecked")
        StreamObserver<LobDataBlock> responseObserver = mock(StreamObserver.class);

        ReadLobAction.getInstance().execute(context, request, responseObserver);

        verify(blob, never()).getBinaryStream(anyLong(), anyLong());
        verify(clob, never()).getCharacterStream(anyLong(), anyLong());
        verify(responseObserver).onNext(argThat(
                (LobDataBlock block) -> block.getPosition() == 0 && block.getData().equals(ByteString.EMPTY)));
        verify(responseObserver).onCompleted();
    }

    @Test
    void shouldReturnOnlyRequestedBytesWhenBlobHasContent() throws Exception {
        SessionInfo session = SessionInfo.newBuilder().setSessionUUID("test-session").build();
        Blob blob = new SerialBlob(new byte[]{10, 20, 30, 40, 50});
        SessionManager sessionManager = mock(SessionManager.class);
        when(sessionManager.<Blob>getLob(session, "blob")).thenReturn(blob);
        ActionContext context = mock(ActionContext.class);
        when(context.getSessionManager()).thenReturn(sessionManager);
        ReadLobRequest request = ReadLobRequest.newBuilder()
                .setLobReference(LobReference.newBuilder()
                        .setSession(session)
                        .setUuid("blob")
                        .setLobType(LobType.LT_BLOB))
                .setPosition(2)
                .setLength(2)
                .build();
        @SuppressWarnings("unchecked")
        StreamObserver<LobDataBlock> responseObserver = mock(StreamObserver.class);

        ReadLobAction.getInstance().execute(context, request, responseObserver);

        verify(responseObserver).onNext(argThat(
                block -> block.getData().equals(ByteString.copyFrom(new byte[]{20, 30}))));
        verify(responseObserver).onCompleted();
    }
}
