package org.openjproxy.grpc.server.action.session;

import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.SessionInfo;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openjproxy.grpc.server.ServerConfiguration;
import org.openjproxy.grpc.server.SessionManager;
import org.openjproxy.grpc.server.action.ActionContext;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResultSetHelperMetadataTest {
    private static final String RESULT_ID = "result";
    private static final SessionInfo SESSION = SessionInfo.newBuilder().setConnHash("postgres").build();

    private final ActionContext context = mock(ActionContext.class);
    private final ResultSet result = mock(ResultSet.class);
    private final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
    private final StreamObserver<OpResult> observer = mock();

    @BeforeEach
    void configureResultSet() throws SQLException {
        var manager = mock(SessionManager.class);
        var config = mock(ServerConfiguration.class);
        when(context.getSessionManager()).thenReturn(manager);
        when(context.getServerConfiguration()).thenReturn(config);
        when(context.getDbNameMap()).thenReturn(Map.of("postgres", DbName.POSTGRES));
        when(config.getResultsetRowsPerBlock()).thenReturn(2);
        when(manager.getResultSet(SESSION, RESULT_ID)).thenReturn(result);
        when(result.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnName(1)).thenReturn("id");
        when(metadata.getColumnName(2)).thenReturn("payload");
        when(metadata.getColumnType(1)).thenReturn(Types.INTEGER);
        when(metadata.getColumnTypeName(1)).thenReturn("int4");
        when(metadata.getColumnType(2)).thenReturn(Types.OTHER);
        when(metadata.getColumnTypeName(2)).thenReturn("jsonb");
    }

    @Test
    void shouldResolveEachColumnOnceAcrossStreamingBlocks() throws SQLException {
        when(result.next()).thenReturn(true, true, true, false);
        when(result.getObject(1)).thenReturn(1, 2, 3);
        when(result.getString(2)).thenReturn("{\"n\": 1}", null, "{\"n\": 3}");

        ResultSetHelper.handleResultSet(context, SESSION, RESULT_ID, observer);

        verify(result).getMetaData();
        for (int column = 1; column <= 2; column++) {
            verify(metadata).getColumnType(column);
            verify(metadata).getColumnTypeName(column);
        }
        verify(result, times(3)).getObject(1);
        verify(result, times(3)).getString(2);
        verify(observer, times(2)).onNext(any());
        verify(observer).onCompleted();
    }

    @Test
    void shouldReadNamesWithoutResolvingTypesWhenResultIsEmpty() throws SQLException {
        ResultSetHelper.handleResultSet(context, SESSION, RESULT_ID, observer);

        verify(metadata).getColumnName(1);
        verify(metadata).getColumnName(2);
        for (int column = 1; column <= 2; column++) {
            verify(metadata, never()).getColumnType(column);
            verify(metadata, never()).getColumnTypeName(column);
        }
        verify(observer).onNext(any());
        verify(observer).onCompleted();
    }

    @Test
    void shouldPropagateTypeNameErrorBeforeEmittingARow() throws SQLException {
        var failure = new SQLException("cannot resolve vendor type name", "58000");
        when(result.next()).thenReturn(true);
        when(metadata.getColumnTypeName(2)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class,
                () -> ResultSetHelper.handleResultSet(context, SESSION, RESULT_ID, observer)));
        verify(result).getObject(1);
        verify(result, never()).getString(2);
        verify(observer, never()).onNext(any());
        verify(observer, never()).onCompleted();
    }
}
