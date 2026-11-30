package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.ConnectionDetails;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.ParameterProto;
import com.openjproxy.grpc.ParameterTypeProto;
import com.openjproxy.grpc.ParameterValue;
import com.openjproxy.grpc.PropertyEntry;
import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.StatementRequest;
import com.openjproxy.grpc.StatementServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.grpc.server.CircuitBreakerRegistry;
import org.openjproxy.grpc.server.ServerConfiguration;
import org.openjproxy.grpc.server.SessionManagerImpl;
import org.openjproxy.grpc.server.StatementServiceImpl;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.utils.DriverLoader;

import javax.sql.XADataSource;
import javax.tools.ToolProvider;
import java.lang.reflect.Field;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExternalPluginIntegrationTest {
    @TempDir
    Path directory;

    @Test
    void shouldLoadIndependentJarAndRewriteSqlOnRunningServer() throws Exception {
        Path classes = Files.createDirectory(directory.resolve("classes"));
        Path source = Path.of(getClass().getResource("/extension/ExternalRewritePlugin.java").toURI());
        Path api = Path.of(OjpPlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        int compileResult = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-classpath", api.toString(), "-d", classes.toString(), source.toString());
        assertEquals(0, compileResult, "Plugin must compile with only the extension API");

        Path jar = directory.resolve("external-plugin.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("external/ExternalRewritePlugin.class"));
            Files.copy(classes.resolve("external/ExternalRewritePlugin.class"), output);
            output.closeEntry();
            output.putNextEntry(new JarEntry("META-INF/services/org.openjproxy.extension.OjpPlugin"));
            output.write("external.ExternalRewritePlugin\n".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }

        ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        String previousPlugins = System.getProperty("ojp.plugins");
        String previousDatasources = System.getProperty("ojp.plugin.external-rewrite.datasources");
        String previousConfig = System.getProperty("ojp.plugin.external-rewrite.config");
        StatementServiceImpl service = null;
        Server server = null;
        ManagedChannel channel = null;
        URLClassLoader externalLoader = null;
        try {
            assertTrue(DriverLoader.loadDriversFromPath(directory.toString()));
            externalLoader = (URLClassLoader) Thread.currentThread().getContextClassLoader();
            System.setProperty("ojp.plugins", "external-rewrite");
            System.setProperty("ojp.plugin.external-rewrite.datasources", "production");
            Path events = directory.resolve("sessions.txt");
            System.setProperty("ojp.plugin.external-rewrite.config", "events=" + events);
            ServerConfiguration config = new ServerConfiguration();
            service = new StatementServiceImpl(new SessionManagerImpl(),
                    new CircuitBreakerRegistry(config.getCircuitBreakerTimeout(), config.getCircuitBreakerThreshold()),
                    config, null);
            service.initializePlugins();
            server = ServerBuilder.forPort(0).addService(service).build().start();
            channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
            StatementServiceGrpc.StatementServiceBlockingStub client = StatementServiceGrpc.newBlockingStub(channel);
            SessionInfo connection = client.connect(ConnectionDetails.newBuilder()
                    .setUrl("jdbc:h2:mem:externalPlugin")
                    .setClientUUID("test-client")
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.datasource.name").setStringValue("production"))
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.connection.pool.enabled").setBoolValue(false))
                    .build());
            Iterator<OpResult> results = client.executeQuery(StatementRequest.newBuilder()
                    .setSession(connection).setSql("select 1").build());
            OpResult result = results.next();
            assertEquals(2, result.getQueryResult().getRows(0).getColumns(0).getIntValue());
            SessionInfo session = result.getSession();
            session = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("create table T (ID integer primary key)").build()).getSession();
            session = client.startTransaction(session);
            ParameterProto parameter = ParameterProto.newBuilder().setIndex(1).setType(ParameterTypeProto.PT_INT)
                    .addValues(ParameterValue.newBuilder().setIntValue(7)).build();
            OpResult inserted = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("insert into T values (?)").addParameters(parameter).build());
            assertEquals(1, inserted.getIntValue());
            result = client.executeQuery(StatementRequest.newBuilder().setSession(inserted.getSession())
                    .setSql("select count(*) from T where ID = ?").addParameters(parameter).build()).next();
            assertEquals(1L, result.getQueryResult().getRows(0).getColumns(0).getLongValue());
            session = client.rollbackTransaction(result.getSession());
            result = client.executeQuery(StatementRequest.newBuilder().setSession(session)
                    .setSql("select count(*) from T").build()).next();
            assertEquals(0L, result.getQueryResult().getRows(0).getColumns(0).getLongValue());
            session = result.getSession();
            OpResult update = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("insert into T values (7)").build());
            assertEquals(1, update.getIntValue());
            update = client.executeUpdate(StatementRequest.newBuilder().setSession(update.getSession())
                    .setSql("update T set ID = 8 where ID = 7").build());
            assertEquals(1, update.getIntValue());
            update = client.executeUpdate(StatementRequest.newBuilder().setSession(update.getSession())
                    .setSql("delete from T where ID = 8").build());
            assertEquals(1, update.getIntValue());
            client.terminateSession(update.getSession());
            assertEquals(java.util.List.of("CREATED|production|" + session.getSessionUUID() + "|false",
                            "REMOVED|production|" + session.getSessionUUID() + "|false"),
                    Files.readAllLines(events));
            SessionInfo xa = client.connect(ConnectionDetails.newBuilder()
                    .setUrl("jdbc:h2:mem:externalPluginXA")
                    .setClientUUID("xa-test-client").setIsXA(true)
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.datasource.name").setStringValue("production"))
                    .build());
            assertTrue(xa.getIsXA());
            client.terminateSession(xa);
            assertEquals(java.util.List.of("CREATED|production|" + session.getSessionUUID() + "|false",
                            "REMOVED|production|" + session.getSessionUUID() + "|false",
                            "CREATED|production|" + xa.getSessionUUID() + "|true",
                            "REMOVED|production|" + xa.getSessionUUID() + "|true"),
                    Files.readAllLines(events));
        } finally {
            if (channel != null) {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            if (server != null) {
                server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            if (service != null) {
                service.shutdown();
            }
            Thread.currentThread().setContextClassLoader(previousLoader);
            try {
                if (externalLoader != null) {
                    externalLoader.close();
                }
            } finally {
                if (previousPlugins == null) {
                    System.clearProperty("ojp.plugins");
                } else {
                    System.setProperty("ojp.plugins", previousPlugins);
                }
                if (previousDatasources == null) {
                    System.clearProperty("ojp.plugin.external-rewrite.datasources");
                } else {
                    System.setProperty("ojp.plugin.external-rewrite.datasources", previousDatasources);
                }
                if (previousConfig == null) {
                    System.clearProperty("ojp.plugin.external-rewrite.config");
                } else {
                    System.setProperty("ojp.plugin.external-rewrite.config", previousConfig);
                }
                if (service != null) {
                    closeTestPools(service);
                }
            }
        }

    }

    private static void closeTestPools(StatementServiceImpl service) throws Exception {
        Field field = StatementServiceImpl.class.getDeclaredField("actionContext");
        field.setAccessible(true);
        ActionContext context = (ActionContext) field.get(service);
        Exception failure = null;
        for (var registry : context.getXaRegistries().values()) {
            try {
                context.getXaPoolProvider().closeXADataSource((XADataSource) registry.getPooledXADataSource());
            } catch (Exception exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        for (var source : context.getDatasourceMap().values()) {
            if (source instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception exception) {
                    if (failure == null) {
                        failure = exception;
                    } else {
                        failure.addSuppressed(exception);
                    }
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
