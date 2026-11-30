package org.openjproxy.extension;

import java.util.Map;

/**
 * A server-wide plugin instance. Implementations must be safe for concurrent calls.
 * Plugins own only resources they create, and release them in {@link #shutdown()}.
 */
public interface OjpPlugin {
    int API_MAJOR_VERSION = 1;

    String id();

    String version();

    int apiMajorVersion();

    /**
     * Initializes the plugin before the server accepts requests.
     * The supplied configuration is immutable and belongs to this plugin.
     */
    void initialize(Map<String, String> configuration) throws Exception;

    /**
     * Initializes with complete, immutable configurations for named datasources.
     * Implementations that support overrides must opt in and apply them using
     * {@link RequestContext#datasourceName()}.
     */
    default void initialize(Map<String, String> configuration,
                            Map<String, Map<String, String>> datasourceConfigurations) throws Exception {
        if (!datasourceConfigurations.isEmpty()) {
            throw new IllegalArgumentException("Plugin " + id() + " does not support datasource-specific configuration");
        }
        initialize(configuration);
    }

    /**
     * Releases resources owned by this plugin after in-flight requests have drained.
     */
    void shutdown() throws Exception;
}
