package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.StatementRequest;
import io.grpc.Context;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.openjproxy.extension.SchemaDescriptor;
import org.openjproxy.extension.SchemaIdentity;
import org.openjproxy.grpc.server.AdmissionControlManager;
import org.openjproxy.grpc.server.action.ActionContext;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;

class MetadataReaderTest {
    private static StatementRequest request(String sessionId) {
        return StatementRequest.newBuilder()
                .setSession(SessionInfo.newBuilder().setConnHash("datasource").setSessionUUID(sessionId))
                .setSql("select 1")
                .build();
    }

    @Test
    void shouldReturnIsolatedSchemaSnapshotAndReleaseCoreResources() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID().toString().replace("-", ""));
        try (Connection keepAlive = source.getConnection(); Statement statement = keepAlive.createStatement()) {
            statement.execute("create schema S_ONE");
            statement.execute("create schema SxONE");
            statement.execute("create table S_ONE.T_A (ID integer, NAME varchar(50))");
            statement.execute("create table S_ONE.TxA (OTHER integer)");
            statement.execute("create table SxONE.T_A (OTHER integer)");
            DataSource pool = mock(DataSource.class);
            Connection metadataConnection = source.getConnection();
            when(pool.getConnection()).thenReturn(metadataConnection);
            AdmissionControlManager manager = mock(AdmissionControlManager.class);
            AdmissionControlManager.SessionPermit permit = mock(AdmissionControlManager.SessionPermit.class);
            when(manager.acquireSessionPermit("datasource")).thenReturn(permit);
            ActionContext context = mock(ActionContext.class);
            when(context.getDatasourceMap()).thenReturn(Map.of("datasource", pool));
            when(context.getAdmissionControlManagers()).thenReturn(Map.of("datasource", manager));

            SchemaDescriptor snapshot = new MetadataReader(context, request(""), Context.current())
                    .load(null, "S_ONE").orElseThrow();

            assertEquals("S_ONE", snapshot.schema());
            assertEquals(2, snapshot.tables().size());
            assertEquals(2, snapshot.tables().stream().filter(table -> table.name().equals("T_A"))
                    .findFirst().orElseThrow().columns().size());
            assertEquals(true, metadataConnection.isClosed());
            verify(permit).release();
            assertThrows(UnsupportedOperationException.class, () -> snapshot.tables().clear());
        }
    }

    @Test
    void shouldAvoidMetadataAcquisitionForExistingSessionOrXa() throws Exception {
        ActionContext context = mock(ActionContext.class);
        assertFalse(new MetadataReader(context, request("existing"), Context.current()).load(null, null).isPresent());
        assertFalse(new MetadataReader(context, request("existing"), Context.current()).defaultIdentity().isPresent());
        StatementRequest xa = request("").toBuilder()
                .setSession(SessionInfo.newBuilder().setConnHash("datasource").setIsXA(true)).build();
        assertFalse(new MetadataReader(context, xa, Context.current()).load(null, null).isPresent());
        assertFalse(new MetadataReader(context, xa, Context.current()).defaultIdentity().isPresent());
        verifyNoInteractions(context);
    }

    @Test
    void shouldReadDefaultIdentityWithoutLoadingMetadataAndReleaseResources() throws Exception {
        DataSource pool = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(pool.getConnection()).thenReturn(connection);
        when(connection.getCatalog()).thenReturn("catalog");
        AdmissionControlManager manager = mock(AdmissionControlManager.class);
        AdmissionControlManager.SessionPermit permit = mock(AdmissionControlManager.SessionPermit.class);
        when(manager.acquireSessionPermit("datasource")).thenReturn(permit);
        ActionContext context = mock(ActionContext.class);
        when(context.getDatasourceMap()).thenReturn(Map.of("datasource", pool));
        when(context.getAdmissionControlManagers()).thenReturn(Map.of("datasource", manager));

        SchemaIdentity identity = new MetadataReader(context, request(""), Context.current())
                .defaultIdentity().orElseThrow();

        assertEquals("catalog", identity.catalog());
        assertEquals(null, identity.schema());
        verify(connection).close();
        verify(permit).release();
        verify(connection, org.mockito.Mockito.never()).getMetaData();
    }

    @Test
    void shouldLoadCatalogOnlyMetadataWithoutIncludingOtherCatalogs() throws Exception {
        DataSource pool = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet tables = mock(ResultSet.class);
        ResultSet columns = mock(ResultSet.class);
        when(pool.getConnection()).thenReturn(connection);
        when(connection.getCatalog()).thenReturn("catalog");
        when(connection.getSchema()).thenReturn(null);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getTables(eq("catalog"), isNull(), isNull(), any(String[].class))).thenReturn(tables);
        when(tables.next()).thenReturn(true, true, false);
        when(tables.getString("TABLE_CAT")).thenReturn("catalog", "other");
        when(tables.getString("TABLE_NAME")).thenReturn("T_A", "T_B");
        when(metadata.getColumns("catalog", null, "T_A", null)).thenReturn(columns);
        when(columns.next()).thenReturn(true, false);
        when(columns.getString("TABLE_CAT")).thenReturn("catalog");
        when(columns.getString("TABLE_NAME")).thenReturn("T_A");
        when(columns.getString("COLUMN_NAME")).thenReturn("ID");
        when(columns.getInt("DATA_TYPE")).thenReturn(Types.INTEGER);
        AdmissionControlManager manager = mock(AdmissionControlManager.class);
        AdmissionControlManager.SessionPermit permit = mock(AdmissionControlManager.SessionPermit.class);
        when(manager.acquireSessionPermit("datasource")).thenReturn(permit);
        ActionContext context = mock(ActionContext.class);
        when(context.getDatasourceMap()).thenReturn(Map.of("datasource", pool));
        when(context.getAdmissionControlManagers()).thenReturn(Map.of("datasource", manager));

        SchemaDescriptor snapshot = new MetadataReader(context, request(""), Context.current())
                .load(null, null).orElseThrow();

        assertEquals("catalog", snapshot.catalog());
        assertEquals(null, snapshot.schema());
        assertEquals(1, snapshot.tables().size());
        assertEquals("ID", snapshot.tables().get(0).columns().get(0).name());
        verify(tables).close();
        verify(columns).close();
        verify(connection).close();
        verify(permit).release();
    }

    @Test
    void shouldExcludeOtherCatalogsWhenCurrentCatalogIsNull() throws Exception {
        DataSource pool = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet tables = mock(ResultSet.class);
        when(pool.getConnection()).thenReturn(connection);
        when(connection.getSchema()).thenReturn("PUBLIC");
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.supportsCatalogsInTableDefinitions()).thenReturn(true);
        when(metadata.getTables(isNull(), eq("PUBLIC"), isNull(), any(String[].class))).thenReturn(tables);
        when(tables.next()).thenReturn(true, false);
        when(tables.getString("TABLE_CAT")).thenReturn("OTHER");
        when(tables.getString("TABLE_SCHEM")).thenReturn("PUBLIC");
        AdmissionControlManager manager = mock(AdmissionControlManager.class);
        AdmissionControlManager.SessionPermit permit = mock(AdmissionControlManager.SessionPermit.class);
        when(manager.acquireSessionPermit("datasource")).thenReturn(permit);
        ActionContext context = mock(ActionContext.class);
        when(context.getDatasourceMap()).thenReturn(Map.of("datasource", pool));
        when(context.getAdmissionControlManagers()).thenReturn(Map.of("datasource", manager));

        SchemaDescriptor snapshot = new MetadataReader(context, request(""), Context.current())
                .load(null, null).orElseThrow();

        assertEquals(0, snapshot.tables().size());
        verify(tables).close();
        verify(connection).close();
        verify(permit).release();
    }

    @Test
    void shouldAcceptPlaceholderCatalogWhenDriverDoesNotSupportCatalogs() throws Exception {
        DataSource pool = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet tables = mock(ResultSet.class);
        ResultSet columns = mock(ResultSet.class);
        when(pool.getConnection()).thenReturn(connection);
        when(connection.getSchema()).thenReturn("PUBLIC");
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getTables(isNull(), eq("PUBLIC"), isNull(), any(String[].class))).thenReturn(tables);
        when(tables.next()).thenReturn(true, true, false);
        when(tables.getString("TABLE_CAT")).thenReturn("placeholder", "placeholder");
        when(tables.getString("TABLE_SCHEM")).thenReturn("PUBLIC", "OTHER");
        when(tables.getString("TABLE_NAME")).thenReturn("T_A", "T_B");
        when(metadata.getColumns("placeholder", "PUBLIC", "T_A", null)).thenReturn(columns);
        when(columns.next()).thenReturn(false);
        AdmissionControlManager manager = mock(AdmissionControlManager.class);
        AdmissionControlManager.SessionPermit permit = mock(AdmissionControlManager.SessionPermit.class);
        when(manager.acquireSessionPermit("datasource")).thenReturn(permit);
        ActionContext context = mock(ActionContext.class);
        when(context.getDatasourceMap()).thenReturn(Map.of("datasource", pool));
        when(context.getAdmissionControlManagers()).thenReturn(Map.of("datasource", manager));

        SchemaDescriptor snapshot = new MetadataReader(context, request(""), Context.current())
                .load(null, null).orElseThrow();

        assertEquals(1, snapshot.tables().size());
        assertEquals("T_A", snapshot.tables().get(0).name());
        verify(columns).close();
        verify(tables).close();
        verify(connection).close();
        verify(permit).release();
    }

    @Test
    void shouldReleasePermitWhenConnectionFails() throws Exception {
        DataSource pool = mock(DataSource.class);
        when(pool.getConnection()).thenThrow(new SQLException("connection unavailable"));
        AdmissionControlManager manager = mock(AdmissionControlManager.class);
        AdmissionControlManager.SessionPermit permit = mock(AdmissionControlManager.SessionPermit.class);
        when(manager.acquireSessionPermit("datasource")).thenReturn(permit);
        ActionContext context = mock(ActionContext.class);
        when(context.getDatasourceMap()).thenReturn(Map.of("datasource", pool));
        when(context.getAdmissionControlManagers()).thenReturn(Map.of("datasource", manager));

        assertThrows(SQLException.class, () -> new MetadataReader(context, request(""), Context.current()).load(null, null));
        verify(permit).release();
    }

    @Test
    void shouldReleasePermitWithoutOpeningConnectionWhenCancelledDuringAdmission() throws Exception {
        DataSource pool = mock(DataSource.class);
        AdmissionControlManager manager = mock(AdmissionControlManager.class);
        AdmissionControlManager.SessionPermit permit = mock(AdmissionControlManager.SessionPermit.class);
        ActionContext context = mock(ActionContext.class);
        when(context.getDatasourceMap()).thenReturn(Map.of("datasource", pool));
        when(context.getAdmissionControlManagers()).thenReturn(Map.of("datasource", manager));
        try (Context.CancellableContext cancellation = Context.current().withCancellation()) {
            when(manager.acquireSessionPermit("datasource")).thenAnswer(invocation -> {
                cancellation.cancel(null);
                return permit;
            });
            SQLException failure = assertThrows(SQLException.class,
                    () -> new MetadataReader(context, request(""), cancellation).load(null, null));
            assertEquals("57014", failure.getSQLState());
            verify(permit).release();
            verifyNoInteractions(pool);
        }
    }
}
