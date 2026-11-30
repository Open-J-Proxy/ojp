package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.ConnectionDetails;
import com.openjproxy.grpc.OpResult;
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
import org.openjproxy.grpc.server.utils.DriverLoader;

import javax.tools.ToolProvider;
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
        StatementServiceImpl service = null;
        Server server = null;
        ManagedChannel channel = null;
        URLClassLoader externalLoader = null;
        try {
            assertTrue(DriverLoader.loadDriversFromPath(directory.toString()));
            externalLoader = (URLClassLoader) Thread.currentThread().getContextClassLoader();
            System.setProperty("ojp.plugins", "external-rewrite");
            System.setProperty("ojp.plugin.external-rewrite.datasources", "production");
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
            client.terminateSession(result.getSession());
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
            if (externalLoader != null) {
                externalLoader.close();
            }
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
        }
    }
}
