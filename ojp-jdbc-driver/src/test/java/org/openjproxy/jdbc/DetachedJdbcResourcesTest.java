package org.openjproxy.jdbc;

import com.openjproxy.grpc.CallResourceResponse;
import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.OpQueryResultProto;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.SessionInfo;
import org.junit.jupiter.api.Test;
import org.openjproxy.grpc.client.StatementService;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DetachedJdbcResourcesTest {

    private static final SessionInfo SESSION = SessionInfo.newBuilder().setSessionUUID("session").build();

    @Test
    void shouldCloseCallableLocallyWhenParentTerminationFails() throws Exception {
        var service = failingService();
        var connection = new Connection(SESSION, service, DbName.POSTGRES);
        var callable = new CallableStatement(connection, service, "callable");

        assertThrows(SQLException.class, connection::close);
        assertDoesNotThrow(callable::close);
        assertTrue(callable.isClosed());
        assertThrows(SQLException.class, callable::execute);
    }

    @Test
    void shouldCloseProxyCursorLocallyWhenParentTerminationFails() throws Exception {
        var service = failingService();
        var connection = new Connection(SESSION, service, DbName.POSTGRES);
        var statement = connection.createStatement();
        var cursor = new RemoteProxyResultSet("cursor", service, null, statement);

        assertThrows(SQLException.class, connection::close);
        assertDoesNotThrow(cursor::close);
        assertTrue(cursor.isClosed());
        assertThrows(SQLException.class, cursor::next);
    }

    @Test
    void shouldRejectBufferedCursorReadsWhenParentTerminationFails() throws Exception {
        var service = failingService();
        var connection = new Connection(SESSION, service, DbName.POSTGRES);
        var block = OpResult.newBuilder().setSession(SESSION)
                .setQueryResult(OpQueryResultProto.getDefaultInstance()).build();
        var cursor = new ResultSet(List.of(block).iterator(), service, connection.createStatement());

        assertThrows(SQLException.class, connection::close);
        assertTrue(cursor.isClosed());
        assertThrows(SQLException.class, cursor::next);
        assertThrows(SQLException.class, () -> cursor.getObject(1));
        assertDoesNotThrow(cursor::close);
    }

    @Test
    void shouldKeepRemoteStatementCloseForSeparateLogicalHandle() throws Exception {
        var calls = new AtomicInteger();
        var service = service((proxy, method, args) -> {
            if (!method.getName().equals("callResource")) {
                throw new AssertionError(method);
            }
            calls.incrementAndGet();
            return CallResourceResponse.newBuilder().setSession(SESSION).build();
        });
        var connection = new Connection(SESSION, service, DbName.POSTGRES) {
            @Override
            public boolean isClosed() {
                return true;
            }
        };
        var statement = (Statement) connection.createStatement();
        statement.setStatementUUID("statement");

        assertFalse(statement.isClosed());
        statement.close();
        org.junit.jupiter.api.Assertions.assertEquals(1, calls.get());
    }

    private static StatementService failingService() {
        var attempts = new AtomicInteger();
        return service((proxy, method, args) -> {
            if (!method.getName().equals("terminateSession") || attempts.incrementAndGet() != 1) {
                throw new AssertionError(method);
            }
            throw new SQLException("Termination unconfirmed", "08001");
        });
    }

    private static StatementService service(java.lang.reflect.InvocationHandler handler) {
        return (StatementService) Proxy.newProxyInstance(StatementService.class.getClassLoader(),
                new Class<?>[]{StatementService.class}, handler);
    }
}
