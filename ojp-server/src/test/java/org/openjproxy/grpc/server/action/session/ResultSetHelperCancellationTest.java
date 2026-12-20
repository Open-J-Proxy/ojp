package org.openjproxy.grpc.server.action.session;

import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.SessionInfo;
import io.grpc.Context;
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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResultSetHelperCancellationTest {
    private static final String RESULT_ID = "result";
    private static final SessionInfo SESSION = SessionInfo.newBuilder().setConnHash("postgres").build();

    private final ActionContext actionContext = mock(ActionContext.class);
    private final ResultSet resultSet = mock(ResultSet.class);
    private final StreamObserver<OpResult> observer = mock();

    @BeforeEach
    void configureResultSet() throws SQLException {
        var sessionManager = mock(SessionManager.class);
        var config = mock(ServerConfiguration.class);
        var metadata = mock(ResultSetMetaData.class);
        when(actionContext.getSessionManager()).thenReturn(sessionManager);
        when(actionContext.getServerConfiguration()).thenReturn(config);
        when(actionContext.getDbNameMap()).thenReturn(Map.of("postgres", DbName.POSTGRES));
        when(config.getResultsetRowsPerBlock()).thenReturn(2);
        when(sessionManager.getResultSet(SESSION, RESULT_ID)).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnName(1)).thenReturn("value");
        when(metadata.getColumnType(1)).thenReturn(Types.INTEGER);
        when(metadata.getColumnTypeName(1)).thenReturn("int4");
        when(resultSet.next()).thenReturn(true, true, true, true, false);
        when(resultSet.getObject(1)).thenReturn(42);
    }

    @Test
    void shouldStopBeforeAdvancingAgainWhenCancelledDuringRowConversion() throws Exception {
        try (var call = Context.current().withCancellation()) {
            when(resultSet.getObject(1)).thenAnswer(invocation -> {
                call.cancel(null);
                return 42;
            });

            call.call(() -> {
                ResultSetHelper.handleResultSet(actionContext, SESSION, RESULT_ID, observer);
                return null;
            });

            verify(resultSet).next();
            verify(observer, never()).onNext(any());
            verify(observer, never()).onCompleted();
            verify(resultSet, never()).close();
        }
    }

    @Test
    void shouldStopAfterInFlightBlockWhenCancelledDuringSend() throws Exception {
        try (var call = Context.current().withCancellation()) {
            doAnswer(invocation -> {
                call.cancel(null);
                return null;
            }).when(observer).onNext(any());

            call.call(() -> {
                ResultSetHelper.handleResultSet(actionContext, SESSION, RESULT_ID, observer);
                return null;
            });

            verify(resultSet, times(2)).next();
            verify(observer).onNext(any());
            verify(observer, never()).onCompleted();
        }
    }

    @Test
    void shouldKeepExistingCursorAdvancementForUnaryContinuation() throws Exception {
        try (var call = Context.current().withCancellation()) {
            call.cancel(null);
            call.call(() -> {
                ResultSetHelper.handleResultSet(actionContext, SESSION, RESULT_ID, observer, 2);
                return null;
            });

            verify(resultSet, times(2)).next();
            verify(observer).onNext(any());
            verify(observer).onCompleted();
        }
    }
}
