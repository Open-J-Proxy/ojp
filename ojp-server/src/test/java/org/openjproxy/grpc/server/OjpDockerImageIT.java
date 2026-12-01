package org.openjproxy.grpc.server;

import org.junit.jupiter.api.Test;
import org.openjproxy.testcontainers.OjpContainer;
import org.testcontainers.containers.Container;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the locally-built Docker image (jlink-based) starts without
 * missing class errors. Runs after the docker build in pre-integration-test phase.
 */
class OjpDockerImageIT {

    @Test
    void localImageStartsWithDefaultsAndAdditionalOptions() throws Exception {
        try (OjpContainer container = new OjpContainer(localImage())
                .withEnv("JAVA_TOOL_OPTIONS", "-Xmx256m")) {
            container.start();
            assertTrue(container.isRunning(), "OJP container should be running");
            assertJvmOptions(container, "-XX:+UseG1GC", "user.timezone = UTC", "MaxHeapSize=268435456");
        }
    }

    @Test
    void localImageStartsWithOverriddenDefaults() throws Exception {
        try (OjpContainer container = new OjpContainer(localImage())
                .withEnv("JDK_JAVA_OPTIONS", "-XX:+UseSerialGC -Duser.timezone=America/New_York")) {
            container.start();
            assertTrue(container.isRunning(), "OJP container should be running");
            assertJvmOptions(container, "-XX:+UseSerialGC", "user.timezone = America/New_York");
        }
    }

    private static DockerImageName localImage() {
        String version = System.getProperty("ojp.image.version");
        assertNotNull(version, "ojp.image.version must be set — run this test via 'mvn verify', not directly from the IDE");
        return DockerImageName.parse("rrobetti/ojp:" + version)
                .asCompatibleSubstituteFor("rrobetti/ojp:0.4.2-beta");
    }

    private static void assertJvmOptions(OjpContainer container, String... expected) throws Exception {
        Container.ExecResult result = container.execInContainer(
                "java", "-XX:+PrintCommandLineFlags", "-XshowSettings:properties", "-version");
        String output = result.getStdout() + result.getStderr();
        assertEquals(0, result.getExitCode(), output);
        for (String option : expected) {
            assertTrue(output.contains(option), "Expected " + option + " in JVM output:\n" + output);
        }
    }
}
