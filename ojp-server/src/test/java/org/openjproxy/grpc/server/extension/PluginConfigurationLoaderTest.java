package org.openjproxy.grpc.server.extension;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.openjproxy.grpc.server.ServerConfiguration;
import org.openjproxy.grpc.server.CircuitBreakerRegistry;
import org.openjproxy.grpc.server.SessionManagerImpl;
import org.openjproxy.grpc.server.StatementServiceImpl;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginConfigurationLoaderTest {
    @AfterEach
    void clearProperties() {
        System.clearProperty("ojp.plugins");
        System.clearProperty("ojp.plugin.example.enabled");
        System.clearProperty("ojp.plugin.example.order");
        System.clearProperty("ojp.plugin.example.datasources");
        System.clearProperty("ojp.plugin.example.config");
        System.clearProperty("ojp.plugin.example.startupFailure");
        System.clearProperty("ojp.plugin.example.requestFailure");
        System.clearProperty("ojp.plugin.example.datasourceOverrides");
        System.clearProperty("ojp.plugin.example.datasource.production.config");
        System.clearProperty("ojp.sql.enhancer.enabled");
        System.clearProperty("ojp.sql.enhancer.failOnValidationError");
        System.clearProperty("ojp.sql.enhancer.logOptimizations");
        System.clearProperty("ojp.plugins.requireSqlInterception");
    }

    @Test
    void shouldLoadExplicitPluginConfiguration() {
        System.setProperty("ojp.plugins", "example");
        System.setProperty("ojp.plugin.example.enabled", "true");
        System.setProperty("ojp.plugin.example.order", "123");
        System.setProperty("ojp.plugin.example.datasources", "first, second");
        System.setProperty("ojp.plugin.example.config", "mode=validate;option=a=b");

        assertEquals(List.of(new PluginConfiguration("example", true, 123, Set.of("first", "second"),
                Map.of("mode", "validate", "option", "a=b"))), PluginConfigurationLoader.load());
    }

    @Test
    void shouldRejectInvalidConfiguration() {
        System.setProperty("ojp.plugins", "example");
        System.setProperty("ojp.plugin.example.enabled", "perhaps");
        assertThrows(IllegalArgumentException.class, PluginConfigurationLoader::load);
        System.setProperty("ojp.plugin.example.enabled", "true");
        System.setProperty("ojp.plugin.example.config", "duplicate=1;duplicate=2");
        assertThrows(IllegalArgumentException.class, PluginConfigurationLoader::load);
        System.setProperty("ojp.plugin.example.config", "");
        System.setProperty("ojp.plugin.example.startupFailure", "ignore");
        assertThrows(IllegalArgumentException.class, PluginConfigurationLoader::load);
        System.setProperty("ojp.plugin.example.startupFailure", "fail");
        System.setProperty("ojp.plugin.example.requestFailure", "ignore");
        assertThrows(IllegalArgumentException.class, PluginConfigurationLoader::load);
    }

    @Test
    void requiredInterceptionFailsClosedOnInvalidOrMissingConfiguration() {
        System.setProperty("ojp.plugins.requireSqlInterception", "invalid");
        assertThrows(IllegalArgumentException.class, PluginConfigurationLoader::requireSqlInterception);
        System.setProperty("ojp.plugins.requireSqlInterception", "true");
        ServerConfiguration configuration = new ServerConfiguration();
        StatementServiceImpl service = new StatementServiceImpl(new SessionManagerImpl(),
                new CircuitBreakerRegistry(configuration.getCircuitBreakerTimeout(),
                        configuration.getCircuitBreakerThreshold()), configuration, null);
        try {
            assertThrows(IllegalArgumentException.class, service::initializePlugins);
            System.setProperty("ojp.plugins", "example");
            System.setProperty("ojp.plugin.example.startupFailure", "disable");
            assertThrows(IllegalArgumentException.class, service::initializePlugins);
            System.setProperty("ojp.plugin.example.startupFailure", "fail");
            System.setProperty("ojp.plugin.example.requestFailure", "continue");
            assertTrue(assertThrows(IllegalArgumentException.class, service::initializePlugins)
                    .getMessage().contains("cannot continue"));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void shouldLoadExplicitStartupDisablePolicy() {
        System.setProperty("ojp.plugins", "example");
        System.setProperty("ojp.plugin.example.startupFailure", "disable");
        assertEquals(true, PluginConfigurationLoader.load().get(0).disableOnInitializationFailure());
    }

    @Test
    void shouldLoadExplicitRequestFailurePolicy() {
        System.setProperty("ojp.plugins", "example");
        System.setProperty("ojp.plugin.example.requestFailure", "continue");
        assertEquals(true, PluginConfigurationLoader.load().get(0).continueOnRequestFailure());
    }

    @Test
    void shouldLoadAndValidateDatasourceOverrides() {
        System.setProperty("ojp.plugins", "example");
        System.setProperty("ojp.plugin.example.config", "mode=validate;shared=base");
        System.setProperty("ojp.plugin.example.datasourceOverrides", "production");
        System.setProperty("ojp.plugin.example.datasource.production.config", "mode=optimize");
        PluginConfiguration configuration = PluginConfigurationLoader.load().get(0);
        assertEquals(Map.of("production", Map.of("mode", "optimize")), configuration.datasourceOverrides());
        System.setProperty("ojp.plugin.example.datasourceOverrides", "production,production");
        assertThrows(IllegalArgumentException.class, PluginConfigurationLoader::load);
    }

    @Test
    void legacyEnablementPreservesPassThroughUnlessValidationFailureIsExplicit() {
        System.setProperty("ojp.sql.enhancer.enabled", "true");
        PluginConfiguration defaultConfig = PluginConfigurationLoader.load(new ServerConfiguration()).get(0);
        assertEquals("sql-enhancer", defaultConfig.id());
        assertEquals("false", defaultConfig.properties().get("failOnValidationError"));
        System.setProperty("ojp.sql.enhancer.failOnValidationError", "true");
        PluginConfiguration configured = PluginConfigurationLoader.load(new ServerConfiguration()).get(0);
        assertEquals("true", configured.properties().get("failOnValidationError"));
    }

    @Test
    void legacyOptimizationLoggingCanBeOverriddenByPluginConfiguration() {
        System.setProperty("ojp.sql.enhancer.enabled", "true");
        System.setProperty("ojp.sql.enhancer.logOptimizations", "false");
        assertEquals("false", PluginConfigurationLoader.load(new ServerConfiguration())
                .get(0).properties().get("logOptimizations"));
        System.setProperty("ojp.plugins", "sql-enhancer");
        System.setProperty("ojp.plugin.sql-enhancer.config", "logOptimizations=true");
        try {
            assertEquals("true", PluginConfigurationLoader.load(new ServerConfiguration())
                    .get(0).properties().get("logOptimizations"));
        } finally {
            System.clearProperty("ojp.plugin.sql-enhancer.config");
        }
    }
}
