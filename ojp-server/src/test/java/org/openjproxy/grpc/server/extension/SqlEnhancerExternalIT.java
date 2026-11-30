package org.openjproxy.grpc.server.extension;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.openjproxy.grpc.ConnectionDetails;
import com.openjproxy.grpc.OpResult;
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
import org.slf4j.LoggerFactory;

import javax.tools.ToolProvider;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Run after packaging the plugin with -Dtest=SqlEnhancerExternalIT and -Dojp.test.enhancerJar=...
 * The optional ojp.test.jdbcUrl, jdbcUser, jdbcPassword, jdbcDriver and dialect properties select
 * another database and external driver. Use a disposable database: the test creates table T_A.
 */
class SqlEnhancerExternalIT {
    @TempDir
    Path directory;

    @Test
    void loadsPackagedEnhancerAndExecutesRewrittenSql() throws Exception {
        String pluginPath = System.getProperty("ojp.test.enhancerJar");
        if (pluginPath == null) {
            throw new IllegalStateException("Set ojp.test.enhancerJar to the packaged SQL enhancer JAR");
        }
        Files.copy(Path.of(pluginPath), directory.resolve("enhancer.jar"));
        String databaseUrl = System.getProperty("ojp.test.jdbcUrl", "jdbc:h2:mem:enhancerExternal;DB_CLOSE_DELAY=-1");
        String databaseUser = System.getProperty("ojp.test.jdbcUser", "");
        String databasePassword = System.getProperty("ojp.test.jdbcPassword", "");
        String dialect = System.getProperty("ojp.test.dialect", "H2");
        boolean logOptimizations = Boolean.parseBoolean(System.getProperty("ojp.test.logOptimizations", "true"));
        String jdbcDriver = System.getProperty("ojp.test.jdbcDriver");
        if (jdbcDriver != null) {
            Files.copy(Path.of(jdbcDriver), directory.resolve("jdbc-driver.jar"));
        }
        Path classes = Files.createDirectory(directory.resolve("classes"));
        Path source = Path.of(getClass().getResource("/extension/CaptureSqlPlugin.java").toURI());
        Path api = Path.of(OjpPlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-classpath", api.toString(), "-d", classes.toString(), source.toString()));
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(directory.resolve("capture.jar")))) {
            jar.putNextEntry(new JarEntry("external/CaptureSqlPlugin.class"));
            Files.copy(classes.resolve("external/CaptureSqlPlugin.class"), jar);
            jar.closeEntry();
            jar.putNextEntry(new JarEntry("META-INF/services/org.openjproxy.extension.OjpPlugin"));
            jar.write("external.CaptureSqlPlugin\n".getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }

        String[] keys = {"ojp.plugins", "ojp.plugin.sql-enhancer.config",
                "ojp.plugin.sql-capture.order", "ojp.plugin.sql-capture.config",
                "ojp.plugin.sql-enhancer.datasourceOverrides",
                "ojp.plugin.sql-enhancer.datasource.default.config"};
        String[] previous = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            previous[i] = System.getProperty(keys[i]);
        }
        ClassLoader originalLoader = Thread.currentThread().getContextClassLoader();
        URLClassLoader loader = null;
        StatementServiceImpl service = null;
        Server server = null;
        ManagedChannel channel = null;
        Logger optimizationLogger = (Logger) LoggerFactory.getLogger("org.openjproxy.plugin.sqlenhancer.SqlEnhancerEngine");
        ListAppender<ILoggingEvent> optimizationLogs = new ListAppender<>();
        optimizationLogs.start();
        optimizationLogger.addAppender(optimizationLogs);
        try {
            assertTrue(DriverLoader.loadDriversFromPath(directory.toString()));
            loader = (URLClassLoader) Thread.currentThread().getContextClassLoader();
            try (Connection db = DriverManager.getConnection(databaseUrl, databaseUser, databasePassword);
                 Statement statement = db.createStatement()) {
                statement.execute("create table T_A (ID integer)");
                statement.execute("insert into T_A values (7)");
                Path captured = directory.resolve("effective.sql");
                System.setProperty(keys[0], "sql-enhancer,sql-capture");
                System.setProperty(keys[1], "mode=VALIDATE;dialect=" + dialect
                        + ";logOptimizations=" + logOptimizations);
                System.setProperty(keys[2], "100");
                System.setProperty(keys[3], "output=" + captured);
                System.setProperty(keys[4], "default");
                System.setProperty(keys[5], "mode=OPTIMIZE");
                ServerConfiguration config = new ServerConfiguration();
                service = new StatementServiceImpl(new SessionManagerImpl(),
                        new CircuitBreakerRegistry(config.getCircuitBreakerTimeout(), config.getCircuitBreakerThreshold()),
                        config, null);
                service.initializePlugins();
                server = ServerBuilder.forPort(0).addService(service).build().start();
                channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
                StatementServiceGrpc.StatementServiceBlockingStub client = StatementServiceGrpc.newBlockingStub(channel);
                SessionInfo connection = client.connect(ConnectionDetails.newBuilder().setUrl(databaseUrl)
                        .setUser(databaseUser).setPassword(databasePassword).setClientUUID("enhancer-test").build());
                String original = "select id from t_a";
                Iterator<OpResult> results = client.executeQuery(StatementRequest.newBuilder()
                        .setSession(connection).setSql(original).build());
                OpResult result = results.next();
                assertEquals(7, result.getQueryResult().getRows(0).getColumns(0).getIntValue());
                assertNotEquals(original, Files.readString(captured));
                assertEquals(logOptimizations, optimizationLogs.list.stream()
                        .anyMatch(event -> event.getFormattedMessage().startsWith("SQL optimized with ")));
                client.terminateSession(result.getSession());
            }
        } finally {
            optimizationLogger.detachAppender(optimizationLogs);
            optimizationLogs.stop();
            if (channel != null) {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            if (server != null) {
                server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            if (service != null) {
                service.shutdown();
            }
            Thread.currentThread().setContextClassLoader(originalLoader);
            if (loader != null) {
                loader.close();
            }
            for (int i = 0; i < keys.length; i++) {
                if (previous[i] == null) {
                    System.clearProperty(keys[i]);
                } else {
                    System.setProperty(keys[i], previous[i]);
                }
            }
        }
    }
}
