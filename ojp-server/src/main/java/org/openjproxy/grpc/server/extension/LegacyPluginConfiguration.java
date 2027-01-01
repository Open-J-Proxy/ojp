package org.openjproxy.grpc.server.extension;

import org.openjproxy.grpc.server.ServerConfiguration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Adapts the legacy opt-in property to the generic plugin configuration.
 */
final class LegacyPluginConfiguration {
    private static final String SQL_ENHANCER = "sql-enhancer";

    private LegacyPluginConfiguration() {
    }

    static List<PluginConfiguration> apply(ServerConfiguration server, List<PluginConfiguration> configured) {
        if (!server.isSqlEnhancerEnabled()) {
            return configured;
        }
        Map<String, String> properties = new HashMap<>();
        properties.put("mode", server.getSqlEnhancerMode());
        properties.put("dialect", server.getSqlEnhancerDialect());
        properties.put("targetDialect", server.getSqlEnhancerTargetDialect());
        properties.put("rules", server.getSqlEnhancerRules());
        properties.put("logOptimizations", Boolean.toString(server.isSqlEnhancerLogOptimizations()));
        boolean validationExplicitlyConfigured = System.getProperty("ojp.sql.enhancer.failOnValidationError") != null
                || System.getenv("OJP_SQL_ENHANCER_FAILONVALIDATIONERROR") != null;
        properties.put("failOnValidationError",
                Boolean.toString(validationExplicitlyConfigured && server.isSqlEnhancerFailOnValidationError()));
        properties.put("schemaFallback", Boolean.toString(server.isSchemaFallbackEnabled()));
        properties.put("schemaRefreshEnabled", Boolean.toString(server.isSchemaRefreshEnabled()));
        properties.put("schemaRefreshIntervalHours", Long.toString(server.getSchemaRefreshIntervalHours()));
        properties.put("cacheEnabled", Boolean.toString(server.isSqlEnhancerCacheEnabled()));
        properties.put("cacheSize", Integer.toString(server.getSqlEnhancerCacheSize()));
        List<PluginConfiguration> result = new ArrayList<>();
        boolean found = false;
        for (PluginConfiguration configuration : configured) {
            if (!SQL_ENHANCER.equals(configuration.id())) {
                result.add(configuration);
                continue;
            }
            if (!configuration.enabled()) {
                throw new IllegalArgumentException("SQL enhancer is enabled by legacy configuration but disabled as a plugin");
            }
            found = true;
            properties.putAll(configuration.properties());
            result.add(new PluginConfiguration(SQL_ENHANCER, true, configuration.order(),
                    configuration.datasources(), properties, configuration.disableOnInitializationFailure(),
                    configuration.datasourceOverrides(), configuration.continueOnRequestFailure()));
        }
        if (!found) {
            result.add(new PluginConfiguration(SQL_ENHANCER, true, 0, Set.of(), properties));
        }
        return List.copyOf(result);
    }
}
