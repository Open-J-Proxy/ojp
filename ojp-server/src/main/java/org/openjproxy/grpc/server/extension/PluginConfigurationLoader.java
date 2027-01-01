package org.openjproxy.grpc.server.extension;

import org.openjproxy.grpc.server.ServerConfiguration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads plugin settings from JVM properties and environment variables.
 */
public final class PluginConfigurationLoader {
    private PluginConfigurationLoader() {
    }

    public static List<PluginConfiguration> load() {
        List<PluginConfiguration> configurations = new ArrayList<>();
        for (String id : split(property("ojp.plugins", ""))) {
            if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9_-]*")) {
                throw new IllegalArgumentException("Invalid plugin identifier: " + id);
            }
            String prefix = "ojp.plugin." + id + ".";
            String enabledValue = property(prefix + "enabled", "true");
            if (!enabledValue.equalsIgnoreCase("true") && !enabledValue.equalsIgnoreCase("false")) {
                throw new IllegalArgumentException("Invalid enabled value for plugin: " + id);
            }
            int order;
            try {
                order = Integer.parseInt(property(prefix + "order", "0"));
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("Invalid order for plugin: " + id, exception);
            }
            Set<String> datasources = new HashSet<>(split(property(prefix + "datasources", "")));
            Map<String, String> properties = parseProperties(id, property(prefix + "config", ""));
            Map<String, Map<String, String>> overrides = new HashMap<>();
            for (String datasource : split(property(prefix + "datasourceOverrides", ""))) {
                if (!datasource.matches("[a-zA-Z0-9][a-zA-Z0-9_-]*")) {
                    throw new IllegalArgumentException("Invalid datasource override name for plugin: " + id);
                }
                Map<String, String> values = parseProperties(id,
                        property(prefix + "datasource." + datasource + ".config", ""));
                if (overrides.putIfAbsent(datasource, values) != null) {
                    throw new IllegalArgumentException("Duplicate datasource override for plugin: " + id);
                }
            }
            String startupFailure = property(prefix + "startupFailure", "fail");
            if (!startupFailure.equalsIgnoreCase("fail") && !startupFailure.equalsIgnoreCase("disable")) {
                throw new IllegalArgumentException("Invalid startup failure policy for plugin: " + id);
            }
            String requestFailure = property(prefix + "requestFailure", "fail");
            if (!requestFailure.equalsIgnoreCase("fail") && !requestFailure.equalsIgnoreCase("continue")) {
                throw new IllegalArgumentException("Invalid request failure policy for plugin: " + id);
            }
            configurations.add(new PluginConfiguration(id, Boolean.parseBoolean(enabledValue), order,
                    datasources, properties, startupFailure.equalsIgnoreCase("disable"), overrides,
                    requestFailure.equalsIgnoreCase("continue")));
        }
        return List.copyOf(configurations);
    }

    public static List<PluginConfiguration> load(ServerConfiguration configuration) {
        return LegacyPluginConfiguration.apply(configuration, load());
    }

    public static boolean requireSqlInterception() {
        String value = property("ojp.plugins.requireSqlInterception", "false");
        if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
            throw new IllegalArgumentException("Invalid value for ojp.plugins.requireSqlInterception");
        }
        return Boolean.parseBoolean(value);
    }

    private static Map<String, String> parseProperties(String id, String value) {
        Map<String, String> properties = new HashMap<>();
        if (value.isBlank()) {
            return properties;
        }
        for (String entry : value.split(";", -1)) {
            int separator = entry.indexOf('=');
            if (separator <= 0 || entry.substring(0, separator).isBlank()) {
                throw new IllegalArgumentException("Invalid configuration entry for plugin: " + id);
            }
            String key = entry.substring(0, separator).trim();
            if (properties.putIfAbsent(key, entry.substring(separator + 1).trim()) != null) {
                throw new IllegalArgumentException("Duplicate configuration key for plugin: " + id);
            }
        }
        return properties;
    }

    private static List<String> split(String value) {
        if (value.isBlank()) {
            return List.of();
        }
        List<String> values = Arrays.stream(value.split(",", -1)).map(String::trim).toList();
        if (values.stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("Empty item in plugin configuration");
        }
        return values;
    }

    private static String property(String key, String defaultValue) {
        String value = System.getProperty(key);
        if (value != null) {
            return value;
        }
        String envKey = key.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT);
        value = System.getenv(envKey);
        return value != null ? value : defaultValue;
    }
}
