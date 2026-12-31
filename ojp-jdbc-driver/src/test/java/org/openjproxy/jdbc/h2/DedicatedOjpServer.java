package org.openjproxy.jdbc.h2;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** An OJP server running in its own JVM, started from the jar built from this checkout. */
final class DedicatedOjpServer implements AutoCloseable {

    private static final long START_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(90);
    private static final List<String> SERVER_MODULES = List.of("ojp-grpc-contract", "ojp-grpc-commons",
            "ojp-datasource-api", "ojp-datasource-hikari", "ojp-datasource-dbcp", "ojp-xa-pool-commons",
            "ojp-server");

    private final Process process;
    private final Thread shutdownHook;
    private final int port;

    private DedicatedOjpServer(Process process, int port) {
        this.process = process;
        this.port = port;
        this.shutdownHook = new Thread(process::destroyForcibly);
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    static DedicatedOjpServer start(Path jar, Path driversDir, List<String> jvmArgs, Path logFile)
            throws IOException, InterruptedException {
        if (!Files.isDirectory(driversDir)) {
            throw new IllegalStateException("No JDBC drivers in " + driversDir.toAbsolutePath()
                    + ". Run: bash ojp-server/download-drivers.sh ojp-server/ojp-libs");
        }
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(jvmArgs);
        command.add("-Dojp.server.port=" + port);
        command.add("-Dojp.libs.path=" + driversDir.toAbsolutePath());
        command.add("-jar");
        command.add(jar.toAbsolutePath().toString());

        Files.createDirectories(logFile.toAbsolutePath().getParent());
        // An empty working directory keeps any local ojp.properties out of the server.
        File workingDir = Files.createTempDirectory("ojp-perf-server").toFile();
        workingDir.deleteOnExit();
        Process process = new ProcessBuilder(command)
                .directory(workingDir)
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile())
                .start();
        DedicatedOjpServer server = new DedicatedOjpServer(process, port);
        try {
            server.awaitReady(logFile);
        } catch (RuntimeException | InterruptedException e) {
            server.close();
            throw e;
        }
        return server;
    }

    private void awaitReady(Path logFile) throws InterruptedException {
        long deadline = System.nanoTime() + START_TIMEOUT_NANOS;
        while (System.nanoTime() < deadline && process.isAlive()) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("localhost", port), 500);
                return;
            } catch (IOException notListeningYet) {
                Thread.sleep(200);
            }
        }
        throw new IllegalStateException("OJP server did not become ready, see " + logFile.toAbsolutePath()
                + "\n" + logTail(logFile));
    }

    int port() {
        return port;
    }

    Duration cpuTime() {
        return process.info().totalCpuDuration()
                .orElseThrow(() -> new IllegalStateException("Server CPU time is not available on this OS"));
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
        Runtime.getRuntime().removeShutdownHook(shutdownHook);
    }

    /**
     * Finds the runnable server jar and refuses to use it if any server source is newer,
     * so the numbers always describe the current checkout.
     */
    static Path locateJar(Path repoRoot) throws IOException {
        Path target = repoRoot.resolve("ojp-server").resolve("target");
        List<Path> jars = List.of();
        if (Files.isDirectory(target)) {
            try (Stream<Path> files = Files.list(target)) {
                jars = files.filter(p -> {
                    String name = p.getFileName().toString();
                    return name.matches("ojp-server-.*\\.jar")
                            && !name.endsWith("-sources.jar") && !name.endsWith("-javadoc.jar");
                }).collect(Collectors.toList());
            }
        }
        String buildHint = "Run: mvn clean install -DskipTests -Dgpg.skip=true";
        if (jars.size() != 1) {
            throw new IllegalStateException("Expected one server jar in " + target + ", found " + jars
                    + ". " + buildHint);
        }
        FileTime built = Files.getLastModifiedTime(jars.get(0));
        for (String module : SERVER_MODULES) {
            Path moduleDir = repoRoot.resolve(module);
            for (Path source : List.of(moduleDir.resolve("src/main"), moduleDir.resolve("proto"),
                    moduleDir.resolve("pom.xml"))) {
                if (!Files.exists(source)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(source)) {
                    List<Path> newer = files.filter(Files::isRegularFile)
                            .filter(p -> isNewer(p, built))
                            .limit(1)
                            .collect(Collectors.toList());
                    if (!newer.isEmpty()) {
                        throw new IllegalStateException("Server jar is older than " + newer.get(0)
                                + ". " + buildHint);
                    }
                }
            }
        }
        return jars.get(0);
    }

    private static boolean isNewer(Path file, FileTime reference) {
        try {
            return Files.getLastModifiedTime(file).compareTo(reference) > 0;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + file, e);
        }
    }

    static String logTail(Path logFile) {
        try {
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 30), lines.size()));
        } catch (IOException e) {
            return "(cannot read server log: " + e.getMessage() + ")";
        }
    }
}
