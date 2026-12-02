package org.openjproxy.grpc.server.extension;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExecutionSchemaConstraintTest {
    @Test
    void checksCatalogAndSchemaAndRejectsReplicas() throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.getCatalog()).thenReturn("catalog");
        when(connection.getSchema()).thenReturn("schema", "other");
        ExecutionSchemaConstraint constraint = new ExecutionSchemaConstraint("catalog", "schema");
        constraint.verify(connection, false);
        SQLException mismatch = assertThrows(SQLException.class, () -> constraint.verify(connection, false));
        assertEquals("0A000", mismatch.getSQLState());

        Connection replica = mock(Connection.class);
        SQLException rejected = assertThrows(SQLException.class, () -> constraint.verify(replica, true));
        assertEquals("0A000", rejected.getSQLState());
        verifyNoInteractions(replica);
    }

    @Test
    void rejectsWhenDriverCannotReportSchema() throws Exception {
        Connection connection = mock(Connection.class);
        SQLException failure = new SQLException("not supported");
        when(connection.getSchema()).thenThrow(failure);
        SQLException rejected = assertThrows(SQLException.class,
                () -> new ExecutionSchemaConstraint(null, "schema").verify(connection, false));
        assertEquals("0A000", rejected.getSQLState());
        assertSame(failure, rejected.getCause());
    }

    @Test
    void rejectsLegacyDriverWithoutSchemaMethod() throws Exception {
        Connection connection = mock(Connection.class);
        AbstractMethodError failure = new AbstractMethodError("getSchema");
        when(connection.getSchema()).thenThrow(failure);
        SQLException rejected = assertThrows(SQLException.class,
                () -> new ExecutionSchemaConstraint(null, "schema").verify(connection, false));
        assertEquals("0A000", rejected.getSQLState());
        assertSame(failure, rejected.getCause());
    }
}
