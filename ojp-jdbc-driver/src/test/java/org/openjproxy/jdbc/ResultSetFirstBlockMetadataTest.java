package org.openjproxy.jdbc;

import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.OpQueryResultProto;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.ResultColumnMetadata;
import com.openjproxy.grpc.SessionInfo;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResultSetFirstBlockMetadataTest {
    @Test
    void shouldRequestMetadataWhenServerOmitsPrefetch() throws Exception {
        var session = SessionInfo.newBuilder().setConnHash("test").build();
        var service = new FakeStatementService();
        var connection = new Connection(session, service, DbName.H2);
        var statement = new Statement(connection, service);
        var query = OpQueryResultProto.newBuilder().setResultSetUUID("rs").addLabels("id").build();
        var result = new ResultSet(Collections.singletonList(
                OpResult.newBuilder().setSession(session).setQueryResult(query).build()).iterator(),
                service, statement);
        result.setConnection(connection);
        service.setCallResourceReturnValue(Types.INTEGER);

        assertEquals(Types.INTEGER, result.getMetaData().getColumnType(1));
        assertEquals(1, service.getCallResourceInvocations().size());
    }

    @Test
    void shouldUsePrefetchedValuesAndCountDuplicateNames() throws Exception {
        var session = SessionInfo.newBuilder().setConnHash("test").build();
        var service = new FakeStatementService();
        var connection = new Connection(session, service, DbName.H2);
        var statement = new Statement(connection, service);
        var column = ResultColumnMetadata.newBuilder().setName("id").setLabel("alias")
                .setJdbcType(Types.INTEGER).setPrecision(0).build();
        var query = OpQueryResultProto.newBuilder().setResultSetUUID("rs")
                .addLabels("id").addLabels("id")
                .addColumnMetadata(column).addColumnMetadata(column).build();
        var result = new ResultSet(Collections.singletonList(
                OpResult.newBuilder().setSession(session).setQueryResult(query).build()).iterator(),
                service, statement);
        result.setConnection(connection);

        var metadata = result.getMetaData();
        assertEquals(2, metadata.getColumnCount());
        assertEquals("alias", metadata.getColumnLabel(1));
        assertEquals(Types.INTEGER, metadata.getColumnType(2));
        assertEquals(0, metadata.getPrecision(1));
        assertTrue(service.getCallResourceInvocations().isEmpty());

        service.setCallResourceReturnValue(3);
        assertEquals(3, metadata.getScale(1));
        assertEquals(1, service.getCallResourceInvocations().size());
    }
}
