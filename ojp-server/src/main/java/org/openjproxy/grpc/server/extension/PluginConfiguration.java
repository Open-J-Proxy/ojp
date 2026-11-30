package org.openjproxy.grpc.server.extension;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Configuration for one explicitly selected plugin.
 */
public record PluginConfiguration(String id, boolean enabled, int order,
                                  Set<String> datasources, Map<String, String> properties,
                                  boolean disableOnInitializationFailure,
                                  Map<String, Map<String, String>> datasourceOverrides,
                                  boolean continueOnRequestFailure) {
    public PluginConfiguration(String id, boolean enabled, int order,
                               Set<String> datasources, Map<String, String> properties) {
        this(id, enabled, order, datasources, properties, false, Map.of(), false);
    }

    public PluginConfiguration(String id, boolean enabled, int order,
                               Set<String> datasources, Map<String, String> properties,
                               boolean disableOnInitializationFailure) {
        this(id, enabled, order, datasources, properties, disableOnInitializationFailure, Map.of(), false);
    }

    public PluginConfiguration(String id, boolean enabled, int order,
                               Set<String> datasources, Map<String, String> properties,
                               boolean disableOnInitializationFailure,
                               Map<String, Map<String, String>> datasourceOverrides) {
        this(id, enabled, order, datasources, properties, disableOnInitializationFailure, datasourceOverrides, false);
    }

    public PluginConfiguration {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("Plugin identifier must not be blank");
        }
        datasources = Set.copyOf(datasources);
        properties = Map.copyOf(properties);
        datasourceOverrides = datasourceOverrides.entrySet().stream().collect(
                Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> Map.copyOf(entry.getValue())));
    }
}
