package org.openjproxy.grpc.server.action.session;

import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.SessionInfo;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openjproxy.grpc.server.ServerConfiguration;
import org.openjproxy.grpc.server.SessionManager;
import org.openjproxy.grpc.server.action.ActionContext;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResultSetFirstBlockMetadataTest {
    @Test
    void shouldSendAvailableMetadataOnlyOnceAcrossFetches() throws SQLException {
        var context = mock(ActionContext.class);
        var manager = mock(SessionManager.class);
        var config = mock(ServerConfiguration.class);
        var result = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        @SuppressWarnings("unchecked")
        StreamObserver<OpResult> observer = mock(StreamObserver.class);
        var session = SessionInfo.newBuilder().setConnHash("h2").build();
        var attributes = new java.util.HashMap<String, Object>();

        when(context.getSessionManager()).thenReturn(manager);
        when(context.getServerConfiguration()).thenReturn(config);
        when(context.getDbNameMap()).thenReturn(Map.of("h2", DbName.H2));
        when(config.getResultsetRowsPerBlock()).thenReturn(1);
        when(manager.getResultSet(session, "rs")).thenReturn(result);
        when(manager.getAttr(any(), anyString())).thenAnswer(call -> attributes.get(call.getArgument(1)));
        doAnswer(call -> {
            attributes.put(call.getArgument(1), call.getArgument(2));
            return null;
        }).when(manager).registerAttr(any(), anyString(), any());
        when(result.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnName(1)).thenReturn("base_name");
        when(metadata.getColumnLabel(1)).thenReturn("alias");
        when(metadata.getColumnType(1)).thenReturn(Types.INTEGER);
        when(metadata.getScale(1)).thenThrow(new SQLException("not supported"));
        when(result.next()).thenReturn(true, true);
        when(result.getObject(1)).thenReturn(1, 2);

        ResultSetHelper.handleResultSet(context, session, "rs", observer, 1);
        ResultSetHelper.handleResultSet(context, session, "rs", observer, 1);

        var blocks = ArgumentCaptor.forClass(OpResult.class);
        verify(observer, times(2)).onNext(blocks.capture());
        var first = blocks.getAllValues().get(0).getQueryResult().getColumnMetadata(0);
        assertEquals("base_name", first.getName());
        assertEquals("alias", first.getLabel());
        assertEquals(Types.INTEGER, first.getJdbcType());
        assertFalse(first.hasScale());
        assertTrue(first.hasPrecision());
        assertEquals(0, blocks.getAllValues().get(1).getQueryResult().getColumnMetadataCount());
        verify(metadata).getColumnLabel(1);
    }
}
