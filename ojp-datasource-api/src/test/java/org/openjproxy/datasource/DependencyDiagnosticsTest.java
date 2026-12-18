package org.openjproxy.datasource;

import org.junit.jupiter.api.Test;

import java.util.ServiceConfigurationError;

import static org.junit.jupiter.api.Assertions.assertTrue;

class DependencyDiagnosticsTest {
    @Test
    void shouldIdentifyPossibleRuntimeModuleWhenJdkClassIsMissing() {
        Throwable failure = new ServiceConfigurationError("provider",
                new NoClassDefFoundError("jdk/jshell/JShell"));
        String message = DependencyDiagnostics.describe(failure);
        assertTrue(message.contains("jdk/jshell/JShell"));
        assertTrue(message.contains("Java runtime module"));
        assertTrue(message.contains("Full image"));
    }

    @Test
    void shouldSuggestJarDependenciesWhenThirdPartyClassIsMissing() {
        String message = DependencyDiagnostics.describe(new ClassNotFoundException("org.example.Dependency"));
        assertTrue(message.contains("org.example.Dependency"));
        assertTrue(message.contains("JAR dependencies"));
    }
}
