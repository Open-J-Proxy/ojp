package org.openjproxy.plugin.sqlenhancer;

import org.junit.jupiter.api.Test;
import org.openjproxy.extension.ColumnDescriptor;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestRejectedException;
import org.openjproxy.extension.SchemaDescriptor;
import org.openjproxy.extension.SchemaIdentity;
import org.openjproxy.extension.SqlRequestContext;
import org.openjproxy.extension.TableDescriptor;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SqlEnhancerPluginTest {
    @Test
    void shouldBeDiscoverableViaServiceLoader() {
        assertTrue(ServiceLoader.load(OjpPlugin.class).stream()
                .anyMatch(provider -> provider.type() == SqlEnhancerPlugin.class));
    }

    @Test
    void shouldUsePublicMetadataAndExecuteTranslatedSql() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE", "dialect", "H2", "schemaRefreshIntervalHours", "0"));
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:plugin");
             Statement statement = connection.createStatement()) {
            statement.execute("create table T_A (ID integer)");
            statement.execute("insert into T_A values (7)");
            SqlRequestContext context = mock(SqlRequestContext.class);
            when(context.requestType()).thenReturn("QUERY");
            when(context.datasourceId()).thenReturn("datasource-a");
            when(context.sessionId()).thenReturn("");
            when(context.effectiveSql()).thenReturn("select id from t_a");
            when(context.canReplaceSql()).thenReturn(true);
            when(context.defaultSchemaIdentity()).thenReturn(Optional.of(new SchemaIdentity("PLUGIN", "PUBLIC")));
            SchemaDescriptor schema = new SchemaDescriptor("PLUGIN", "PUBLIC", List.of(
                    new TableDescriptor("PLUGIN", "PUBLIC", "T_A",
                            List.of(new ColumnDescriptor("ID", Types.INTEGER, "INTEGER", true, 10, 0)))));
            when(context.schemaMetadata(isNull(), isNull())).thenReturn(Optional.of(schema));
            AtomicReference<String> effective = new AtomicReference<>("select id from t_a");
            doAnswer(invocation -> {
                effective.set(invocation.getArgument(0));
                return null;
            }).when(context).replaceSql(anyString());

            plugin.intercept(context, () -> { });
            plugin.intercept(context, () -> { });

            verify(context, times(1)).schemaMetadata(isNull(), isNull());
            verify(context, times(2)).replaceSql(anyString());
            verify(context, times(2)).requireMatchingExecutionSchema("PLUGIN", "PUBLIC");
            try (ResultSet result = statement.executeQuery(effective.get())) {
                assertTrue(result.next());
                assertEquals(7, result.getInt(1));
            }
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldRejectInvalidSqlOnlyWhenConfiguredAndNeverExecuteTwice() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("failOnValidationError", "true"));
        SqlRequestContext context = mock(SqlRequestContext.class);
        when(context.requestType()).thenReturn("QUERY");
        when(context.datasourceId()).thenReturn("datasource");
        when(context.effectiveSql()).thenReturn("select * from where");
        AtomicBoolean executed = new AtomicBoolean();
        try {
            assertThrows(RequestRejectedException.class, () -> plugin.intercept(context, () -> executed.set(true)));
            assertEquals(false, executed.get());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldUseCatalogAsSchemaForCatalogOnlyDatabase() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE", "dialect", "MYSQL"));
        SqlRequestContext context = mock(SqlRequestContext.class);
        when(context.requestType()).thenReturn("QUERY");
        when(context.datasourceId()).thenReturn("mysql");
        when(context.sessionId()).thenReturn("");
        when(context.effectiveSql()).thenReturn("select id from t_a");
        when(context.canReplaceSql()).thenReturn(true);
        when(context.defaultSchemaIdentity()).thenReturn(Optional.of(new SchemaIdentity("catalog_name", null)));
        when(context.schemaMetadata(isNull(), isNull())).thenReturn(Optional.of(
                new SchemaDescriptor("catalog_name", null, List.of(
                        new TableDescriptor("catalog_name", null, "T_A",
                                List.of(new ColumnDescriptor("ID", Types.INTEGER, "INTEGER", true, 10, 0)))))));
        AtomicReference<String> effective = new AtomicReference<>();
        doAnswer(invocation -> {
            effective.set(invocation.getArgument(0));
            return null;
        }).when(context).replaceSql(anyString());
        try {
            plugin.intercept(context, () -> { });
            verify(context).requireMatchingExecutionSchema("catalog_name", null);
            assertTrue(effective.get().contains("catalog_name"));
            assertTrue(!effective.get().contains("default"));
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldApplyDatasourceSpecificValidationPolicy() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("failOnValidationError", "false"),
                Map.of("production", Map.of("failOnValidationError", "true")));
        SqlRequestContext production = mock(SqlRequestContext.class);
        when(production.requestType()).thenReturn("QUERY");
        when(production.datasourceId()).thenReturn("production-hash");
        when(production.datasourceName()).thenReturn("production");
        when(production.effectiveSql()).thenReturn("select * from where");
        SqlRequestContext other = mock(SqlRequestContext.class);
        when(other.requestType()).thenReturn("QUERY");
        when(other.datasourceId()).thenReturn("other-hash");
        when(other.datasourceName()).thenReturn("other");
        when(other.effectiveSql()).thenReturn("select * from where");
        AtomicBoolean executed = new AtomicBoolean();
        try {
            assertThrows(RequestRejectedException.class, () -> plugin.intercept(production, () -> executed.set(true)));
            assertEquals(false, executed.get());
            plugin.intercept(other, () -> executed.set(true));
            assertTrue(executed.get());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldRetainOriginalSqlWhenOptimizedSqlCannotBeTranslated() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "TRANSLATE", "targetDialect", "H2"));
        SqlRequestContext context = mock(SqlRequestContext.class);
        when(context.requestType()).thenReturn("QUERY");
        when(context.datasourceId()).thenReturn("datasource");
        when(context.sessionId()).thenReturn("");
        when(context.effectiveSql()).thenReturn("select id from t_a");
        when(context.canReplaceSql()).thenReturn(true);
        when(context.defaultSchemaIdentity()).thenReturn(Optional.of(new SchemaIdentity("TEST", "PUBLIC")));
        when(context.schemaMetadata(isNull(), isNull())).thenReturn(Optional.of(
                new SchemaDescriptor("TEST", "PUBLIC", List.of(new TableDescriptor("TEST", "PUBLIC", "T_A",
                        List.of(new ColumnDescriptor("ID", Types.INTEGER, "INTEGER", true, 10, 0)))))));
        AtomicBoolean executed = new AtomicBoolean();
        try {
            plugin.intercept(context, () -> executed.set(true));
            assertTrue(executed.get());
            verify(context, times(0)).replaceSql(anyString());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldNotRequestMetadataOrRewriteWhenBindingsArePresent() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE"));
        SqlRequestContext context = mock(SqlRequestContext.class);
        when(context.requestType()).thenReturn("QUERY");
        when(context.datasourceId()).thenReturn("datasource");
        when(context.sessionId()).thenReturn("");
        when(context.effectiveSql()).thenReturn("select ?");
        when(context.canReplaceSql()).thenReturn(false);
        AtomicBoolean executed = new AtomicBoolean();
        try {
            plugin.intercept(context, () -> executed.set(true));
            assertTrue(executed.get());
            verify(context, times(0)).schemaMetadata(isNull(), isNull());
            verify(context, times(0)).defaultSchemaIdentity();
            verify(context, times(0)).replaceSql(anyString());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldNotProceedAfterMetadataCancellationEvenWithFallbackEnabled() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE"));
        SqlRequestContext context = mock(SqlRequestContext.class);
        when(context.requestType()).thenReturn("QUERY");
        when(context.datasourceId()).thenReturn("datasource");
        when(context.sessionId()).thenReturn("");
        when(context.canReplaceSql()).thenReturn(true);
        when(context.defaultSchemaIdentity()).thenReturn(Optional.of(new SchemaIdentity("TEST", "PUBLIC")));
        when(context.isCancelled()).thenReturn(true);
        when(context.schemaMetadata(isNull(), isNull())).thenThrow(new SQLException("cancelled", "57014"));
        AtomicBoolean executed = new AtomicBoolean();
        try {
            assertThrows(SQLException.class, () -> plugin.intercept(context, () -> executed.set(true)));
            assertEquals(false, executed.get());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldNotFallBackAfterIdentityReadIsCancelled() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE"));
        SqlRequestContext context = metadataContext("datasource");
        when(context.defaultSchemaIdentity()).thenThrow(new SQLException("cancelled", "57014"));
        AtomicBoolean executed = new AtomicBoolean();
        try {
            assertThrows(SQLException.class, () -> plugin.intercept(context, () -> executed.set(true)));
            assertEquals(false, executed.get());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldEvictIdleDatasourceEnginesAndReloadMetadata() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE", "maxDatasourceEngines", "2"));
        SqlRequestContext first = metadataContext("first");
        SqlRequestContext second = metadataContext("second");
        SqlRequestContext third = metadataContext("third");
        try {
            plugin.intercept(first, () -> { });
            plugin.intercept(second, () -> { });
            plugin.intercept(first, () -> { });
            plugin.intercept(third, () -> { });
            plugin.intercept(first, () -> { });
            plugin.intercept(second, () -> { });
            verify(first, times(1)).schemaMetadata(isNull(), isNull());
            verify(second, times(2)).schemaMetadata(isNull(), isNull());
            verify(third, times(1)).schemaMetadata(isNull(), isNull());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldReloadCachedMetadataWhenDefaultSchemaChanges() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE", "dialect", "H2"));
        SqlRequestContext context = metadataContext("datasource");
        List<ColumnDescriptor> columns = List.of(new ColumnDescriptor("ID", Types.INTEGER, "INTEGER", true, 10, 0));
        SchemaDescriptor first = new SchemaDescriptor("TEST", "FIRST",
                List.of(new TableDescriptor("TEST", "FIRST", "T_A", columns)));
        SchemaDescriptor second = new SchemaDescriptor("TEST", "OTHER_SCHEMA",
                List.of(new TableDescriptor("TEST", "OTHER_SCHEMA", "T_A", columns)));
        when(context.effectiveSql()).thenReturn("select id from t_a");
        when(context.defaultSchemaIdentity()).thenReturn(Optional.of(new SchemaIdentity("TEST", "FIRST")),
                Optional.of(new SchemaIdentity("TEST", "OTHER_SCHEMA")), Optional.of(new SchemaIdentity("TEST", "FIRST")));
        when(context.schemaMetadata(isNull(), isNull())).thenReturn(Optional.of(first), Optional.of(second),
                Optional.of(first));
        AtomicReference<String> effective = new AtomicReference<>();
        doAnswer(invocation -> {
            effective.set(invocation.getArgument(0));
            return null;
        }).when(context).replaceSql(anyString());
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:cacheIsolation");
             Statement statement = connection.createStatement()) {
            statement.execute("create schema FIRST");
            statement.execute("create schema OTHER_SCHEMA");
            statement.execute("create table FIRST.T_A (ID integer)");
            statement.execute("create table OTHER_SCHEMA.T_A (ID integer)");
            statement.execute("insert into FIRST.T_A values (1)");
            statement.execute("insert into OTHER_SCHEMA.T_A values (2)");
            String[] schemas = {"FIRST", "OTHER_SCHEMA", "FIRST"};
            int[] expected = {1, 2, 1};
            for (int i = 0; i < schemas.length; i++) {
                plugin.intercept(context, () -> { });
                assertTrue(effective.get().contains(schemas[i]));
                try (ResultSet result = statement.executeQuery(effective.get())) {
                    assertTrue(result.next());
                    assertEquals(expected[i], result.getInt(1));
                }
            }
            verify(context, times(3)).schemaMetadata(isNull(), isNull());
            verify(context, times(2)).requireMatchingExecutionSchema("TEST", "FIRST");
            verify(context).requireMatchingExecutionSchema("TEST", "OTHER_SCHEMA");
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldNotUseSnapshotFromAnotherDefaultSchema() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE", "schemaFallback", "false"));
        SqlRequestContext context = metadataContext("datasource");
        when(context.defaultSchemaIdentity()).thenReturn(Optional.of(new SchemaIdentity("TEST", "FIRST")));
        when(context.schemaMetadata(isNull(), isNull())).thenReturn(Optional.of(
                new SchemaDescriptor("TEST", "SECOND", List.of())));
        AtomicBoolean executed = new AtomicBoolean();
        try {
            assertThrows(SQLException.class, () -> plugin.intercept(context, () -> executed.set(true)));
            assertEquals(false, executed.get());
            verify(context, times(0)).replaceSql(anyString());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldPassThroughWhenSchemaChangesDuringMetadataLoadingAndFallbackIsEnabled() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE"));
        SqlRequestContext context = metadataContext("datasource");
        when(context.defaultSchemaIdentity()).thenReturn(Optional.of(new SchemaIdentity("TEST", "FIRST")));
        when(context.schemaMetadata(isNull(), isNull())).thenReturn(Optional.of(
                new SchemaDescriptor("TEST", "SECOND", List.of())));
        AtomicBoolean executed = new AtomicBoolean();
        try {
            plugin.intercept(context, () -> executed.set(true));
            assertTrue(executed.get());
            verify(context, times(0)).replaceSql(anyString());
            verify(context, times(0)).requireMatchingExecutionSchema(any(), any());
        } finally {
            plugin.shutdown();
        }
    }

    @Test
    void shouldRejectInvalidDatasourceCapacityAtStartup() {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        assertThrows(IllegalArgumentException.class,
                () -> plugin.initialize(Map.of("maxDatasourceEngines", "0")));
        plugin.shutdown();
    }

    @Test
    void shouldNotEvictAnEngineInUse() throws Exception {
        SqlEnhancerPlugin plugin = new SqlEnhancerPlugin();
        plugin.initialize(Map.of("mode", "OPTIMIZE", "maxDatasourceEngines", "1"));
        SqlRequestContext first = metadataContext("first");
        SqlRequestContext second = metadataContext("second");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(first.schemaMetadata(isNull(), isNull())).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new SQLException("Test metadata request timed out");
            }
            return Optional.empty();
        });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var running = pool.submit(() -> {
                plugin.intercept(first, () -> { });
                return null;
            });
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                SQLException failure = assertThrows(SQLException.class, () -> plugin.intercept(second, () -> { }));
                assertEquals("53000", failure.getSQLState());
            } finally {
                release.countDown();
            }
            running.get(10, TimeUnit.SECONDS);
            plugin.intercept(second, () -> { });
            verify(second, times(1)).schemaMetadata(isNull(), isNull());
        } finally {
            plugin.shutdown();
        }
    }

    private SqlRequestContext metadataContext(String datasource) throws SQLException {
        SqlRequestContext context = mock(SqlRequestContext.class);
        when(context.requestType()).thenReturn("QUERY");
        when(context.datasourceId()).thenReturn(datasource);
        when(context.sessionId()).thenReturn("");
        when(context.canReplaceSql()).thenReturn(true);
        when(context.effectiveSql()).thenReturn("select 1");
        when(context.defaultSchemaIdentity()).thenReturn(Optional.of(new SchemaIdentity("TEST", "PUBLIC")));
        when(context.schemaMetadata(isNull(), isNull())).thenReturn(Optional.of(
                new SchemaDescriptor("TEST", "PUBLIC", List.of())));
        return context;
    }
}
