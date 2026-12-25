package org.openjproxy.grpc.server.action.resource;

import com.openjproxy.grpc.CallResourceRequest;
import com.openjproxy.grpc.CallResourceResponse;
import com.openjproxy.grpc.CallType;
import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.ResourceType;
import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.TargetCall;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openjproxy.grpc.server.HydratedResultSetMetadata;
import org.openjproxy.grpc.server.SessionManager;
import org.openjproxy.grpc.server.action.ActionContext;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CallResourceActionDb2MetadataTest {
    @Test
    void shouldDiscardPrefetchMarkerWhenResultSetIsClosed() throws Exception {
        SessionInfo session = SessionInfo.newBuilder().setConnHash("h2").build();
        ActionContext context = mock(ActionContext.class);
        SessionManager sessions = mock(SessionManager.class);
        ResultSet resultSet = mock(ResultSet.class);
        @SuppressWarnings("unchecked")
        StreamObserver<CallResourceResponse> observer = mock(StreamObserver.class);
        when(context.getDbNameMap()).thenReturn(Map.of("h2", DbName.H2));
        when(context.getSessionManager()).thenReturn(sessions);
        when(sessions.getResultSet(session, "rs")).thenReturn(resultSet);

        CallResourceRequest request = CallResourceRequest.newBuilder()
                .setSession(session)
                .setResourceType(ResourceType.RES_RESULT_SET)
                .setResourceUUID("rs")
                .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_CLOSE))
                .build();
        CallResourceAction.getInstance().execute(context, request, observer);

        verify(resultSet).close();
        verify(sessions).removeAttr(session, "rsMetadataSent|rs");
        verify(observer).onCompleted();
    }

    @Test
    void shouldCaptureMetadataForUnfetchedDb2ResultSet() throws Exception {
        SessionInfo session = SessionInfo.newBuilder().setConnHash("db2").build();
        ActionContext context = mock(ActionContext.class);
        SessionManager sessions = mock(SessionManager.class);
        ResultSet resultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        @SuppressWarnings("unchecked")
        StreamObserver<CallResourceResponse> observer = mock(StreamObserver.class);
        when(context.getDbNameMap()).thenReturn(Map.of("db2", DbName.DB2));
        when(context.getSessionManager()).thenReturn(sessions);
        when(sessions.getResultSet(session, "rs")).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);

        CallResourceRequest request = CallResourceRequest.newBuilder()
                .setSession(session)
                .setResourceType(ResourceType.RES_RESULT_SET)
                .setResourceUUID("rs")
                .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_GET).setResourceName("MetaData")
                        .setNextCall(TargetCall.newBuilder().setCallType(CallType.CALL_GET)
                                .setResourceName("ColumnCount")))
                .build();
        CallResourceAction.getInstance().execute(context, request, observer);

        verify(sessions).registerAttr(eq(session), eq("rsMetadata|rs"), any(HydratedResultSetMetadata.class));
        ArgumentCaptor<CallResourceResponse> response = ArgumentCaptor.forClass(CallResourceResponse.class);
        verify(observer).onNext(response.capture());
        assertEquals(1, response.getValue().getValues(0).getIntValue());
        verify(observer).onCompleted();
    }
}
