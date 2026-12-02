package org.openjproxy.grpc.server.extension;

import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.RequestRejectedException;
import org.openjproxy.extension.RequestCompletionListener;
import org.openjproxy.extension.SessionLifecycleEvent;
import org.openjproxy.extension.SessionLifecycleListener;
import org.openjproxy.extension.TransactionLifecycleEvent;
import org.openjproxy.extension.TransactionLifecycleListener;
import org.openjproxy.extension.ResultSetLifecycleEvent;
import org.openjproxy.extension.ResultSetLifecycleListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns explicitly enabled plugin instances and their precomputed interceptor chains.
 */
public final class PluginManager implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(PluginManager.class);

    private final List<OjpPlugin> initialized;
    private final InterceptorExecutor defaultExecutor;
    private final Map<String, InterceptorExecutor> datasourceExecutors;
    private final boolean hasInterceptors;
    private final List<RequestCompletionListener> defaultListeners;
    private final Map<String, List<RequestCompletionListener>> datasourceListeners;
    private final boolean hasListeners;
    private final List<SessionLifecycleListener> defaultSessionListeners;
    private final Map<String, List<SessionLifecycleListener>> datasourceSessionListeners;
    private final boolean hasSessionListeners;
    private final List<TransactionLifecycleListener> defaultTransactionListeners;
    private final Map<String, List<TransactionLifecycleListener>> datasourceTransactionListeners;
    private final boolean hasTransactionListeners;
    private final List<ResultSetLifecycleListener> defaultResultSetListeners;
    private final Map<String, List<ResultSetLifecycleListener>> datasourceResultSetListeners;
    private final boolean hasResultSetListeners;
    private final String layoutFingerprint;
    private final AtomicBoolean closed = new AtomicBoolean();

    private PluginManager(List<OjpPlugin> initialized, InterceptorExecutor defaultExecutor,
                          Map<String, InterceptorExecutor> datasourceExecutors,
                          List<RequestCompletionListener> defaultListeners,
                          Map<String, List<RequestCompletionListener>> datasourceListeners,
                          List<SessionLifecycleListener> defaultSessionListeners,
                          Map<String, List<SessionLifecycleListener>> datasourceSessionListeners,
                          List<TransactionLifecycleListener> defaultTransactionListeners,
                          Map<String, List<TransactionLifecycleListener>> datasourceTransactionListeners,
                          List<ResultSetLifecycleListener> defaultResultSetListeners,
                          Map<String, List<ResultSetLifecycleListener>> datasourceResultSetListeners,
                          String layoutFingerprint) {
        this.initialized = List.copyOf(initialized);
        this.defaultExecutor = defaultExecutor;
        this.datasourceExecutors = Map.copyOf(datasourceExecutors);
        this.hasInterceptors = !defaultExecutor.isEmpty()
                || datasourceExecutors.values().stream().anyMatch(executor -> !executor.isEmpty());
        this.defaultListeners = List.copyOf(defaultListeners);
        this.datasourceListeners = Map.copyOf(datasourceListeners);
        this.hasListeners = !defaultListeners.isEmpty()
                || datasourceListeners.values().stream().anyMatch(listeners -> !listeners.isEmpty());
        this.defaultSessionListeners = List.copyOf(defaultSessionListeners);
        this.datasourceSessionListeners = Map.copyOf(datasourceSessionListeners);
        this.hasSessionListeners = !defaultSessionListeners.isEmpty()
                || datasourceSessionListeners.values().stream().anyMatch(listeners -> !listeners.isEmpty());
        this.defaultTransactionListeners = List.copyOf(defaultTransactionListeners);
        this.datasourceTransactionListeners = Map.copyOf(datasourceTransactionListeners);
        this.hasTransactionListeners = !defaultTransactionListeners.isEmpty()
                || datasourceTransactionListeners.values().stream().anyMatch(listeners -> !listeners.isEmpty());
        this.defaultResultSetListeners = List.copyOf(defaultResultSetListeners);
        this.datasourceResultSetListeners = Map.copyOf(datasourceResultSetListeners);
        this.hasResultSetListeners = !defaultResultSetListeners.isEmpty()
                || datasourceResultSetListeners.values().stream().anyMatch(listeners -> !listeners.isEmpty());
        this.layoutFingerprint = layoutFingerprint;
    }

    public static PluginManager empty() {
        return new PluginManager(List.of(), new InterceptorExecutor(List.of()), Map.of(),
                List.of(), Map.of(), List.of(), Map.of(), List.of(), Map.of(), List.of(), Map.of(), "");
    }

    public static PluginManager discover(List<PluginConfiguration> configurations, ClassLoader classLoader)
            throws Exception {
        if (configurations.stream().noneMatch(PluginConfiguration::enabled)) {
            return start(List.of(), configurations);
        }
        io.opentelemetry.api.OpenTelemetry telemetry =
                org.openjproxy.xa.pool.commons.metrics.OpenTelemetryHolder.getInstance();
        PluginMetrics metrics = telemetry == null ? null : new PluginMetrics(telemetry);
        return start(ServiceLoader.load(OjpPlugin.class, classLoader), configurations, metrics);
    }

    public static PluginManager start(Iterable<OjpPlugin> discovered,
                                      List<PluginConfiguration> configurations) throws Exception {
        return start(discovered, configurations, null);
    }

    private static PluginManager start(Iterable<OjpPlugin> discovered,
                                       List<PluginConfiguration> configurations, PluginMetrics metrics) throws Exception {
        Map<String, OjpPlugin> available = new HashMap<>();
        for (OjpPlugin plugin : discovered) {
            String id = plugin.id();
            if (id == null || id.isBlank() || available.putIfAbsent(id, plugin) != null) {
                throw new IllegalArgumentException("Invalid or duplicate plugin identifier: " + id);
            }
            logger.info("Discovered plugin {} version {}", id, plugin.version());
        }

        Set<String> configured = new HashSet<>();
        List<PluginConfiguration> enabled = new ArrayList<>();
        for (PluginConfiguration configuration : configurations) {
            if (!configured.add(configuration.id())) {
                throw new IllegalArgumentException("Duplicate plugin configuration: " + configuration.id());
            }
            if (!configuration.enabled()) {
                logger.info("Plugin {} is disabled", configuration.id());
                continue;
            }
            OjpPlugin plugin = available.get(configuration.id());
            if (plugin == null) {
                throw new IllegalArgumentException("Enabled plugin not found: " + configuration.id());
            }
            if (plugin.apiMajorVersion() != OjpPlugin.API_MAJOR_VERSION) {
                throw new IllegalArgumentException("Incompatible API version for plugin: " + configuration.id());
            }
            enabled.add(configuration);
        }
        enabled.sort(Comparator.comparingInt(PluginConfiguration::order).thenComparing(PluginConfiguration::id));

        List<OjpPlugin> initialized = new ArrayList<>();
        List<PluginConfiguration> active = new ArrayList<>();
        Map<PluginConfiguration, RequestInterceptor> interceptors = new LinkedHashMap<>();
        Map<PluginConfiguration, RequestCompletionListener> listeners = new LinkedHashMap<>();
        Map<PluginConfiguration, SessionLifecycleListener> sessionListeners = new LinkedHashMap<>();
        Map<PluginConfiguration, TransactionLifecycleListener> transactionListeners = new LinkedHashMap<>();
        Map<PluginConfiguration, ResultSetLifecycleListener> resultSetListeners = new LinkedHashMap<>();
        try {
            for (PluginConfiguration configuration : enabled) {
                OjpPlugin plugin = available.get(configuration.id());
                initialized.add(plugin);
                try {
                    Map<String, Map<String, String>> resolved = new HashMap<>();
                    configuration.datasourceOverrides().forEach((datasource, overrides) -> {
                        Map<String, String> settings = new HashMap<>(configuration.properties());
                        settings.putAll(overrides);
                        resolved.put(datasource, Map.copyOf(settings));
                    });
                    plugin.initialize(configuration.properties(), Map.copyOf(resolved));
                } catch (Exception failure) {
                    if (!configuration.disableOnInitializationFailure()) {
                        throw failure;
                    }
                    try {
                        plugin.shutdown();
                    } catch (Exception | Error shutdownFailure) {
                        failure.addSuppressed(shutdownFailure);
                        throw failure;
                    } finally {
                        initialized.remove(initialized.size() - 1);
                    }
                    logger.error("Disabling plugin {} after initialization failure", configuration.id(), failure);
                    continue;
                }
                active.add(configuration);
                logger.info("Enabled plugin {} version {} order {}", plugin.id(), plugin.version(), configuration.order());
                if (plugin instanceof RequestInterceptor interceptor) {
                    RequestInterceptor instrumented = metrics == null ? interceptor : metrics.instrument(plugin.id(), interceptor);
                    interceptors.put(configuration, configuration.continueOnRequestFailure()
                            ? continueBeforeProceed(plugin.id(), instrumented) : instrumented);
                }
                if (plugin instanceof RequestCompletionListener listener) {
                    listeners.put(configuration, listener);
                }
                if (plugin instanceof SessionLifecycleListener listener) {
                    sessionListeners.put(configuration, listener);
                }
                if (plugin instanceof TransactionLifecycleListener listener) {
                    transactionListeners.put(configuration, listener);
                }
                if (plugin instanceof ResultSetLifecycleListener listener) {
                    resultSetListeners.put(configuration, listener);
                }
            }

            Set<String> datasourceIds = new HashSet<>();
            for (PluginConfiguration configuration : active) {
                datasourceIds.addAll(configuration.datasources());
            }
            Map<String, InterceptorExecutor> datasourceExecutors = new HashMap<>();
            Map<String, List<RequestCompletionListener>> datasourceListeners = new HashMap<>();
            Map<String, List<SessionLifecycleListener>> datasourceSessionListeners = new HashMap<>();
            Map<String, List<TransactionLifecycleListener>> datasourceTransactionListeners = new HashMap<>();
            Map<String, List<ResultSetLifecycleListener>> datasourceResultSetListeners = new HashMap<>();
            for (String datasource : datasourceIds) {
                datasourceExecutors.put(datasource, executorFor(interceptors, datasource));
                datasourceListeners.put(datasource, selectListeners(listeners, datasource));
                datasourceSessionListeners.put(datasource, selectListeners(sessionListeners, datasource));
                datasourceTransactionListeners.put(datasource, selectListeners(transactionListeners, datasource));
                datasourceResultSetListeners.put(datasource, selectListeners(resultSetListeners, datasource));
            }
            String fingerprint = layoutFingerprint(active, available);
            logger.info("Plugin layout SHA-256: {} (plugin-specific configuration excluded)", fingerprint);
            return new PluginManager(initialized, executorFor(interceptors, null), datasourceExecutors,
                    selectListeners(listeners, null), datasourceListeners,
                    selectListeners(sessionListeners, null), datasourceSessionListeners,
                    selectListeners(transactionListeners, null), datasourceTransactionListeners,
                    selectListeners(resultSetListeners, null), datasourceResultSetListeners, fingerprint);
        } catch (Exception | Error failure) {
            shutdown(initialized, failure);
            throw failure;
        }
    }

    private static RequestInterceptor continueBeforeProceed(String id, RequestInterceptor interceptor) {
        return (context, chain) -> {
            if (!(context instanceof SqlExecutionContext sql)) {
                interceptor.intercept(context, chain);
                return;
            }
            SqlExecutionContext.Checkpoint checkpoint = sql.checkpoint();
            boolean[] proceeded = new boolean[1];
            try {
                interceptor.intercept(context, () -> {
                    proceeded[0] = true;
                    chain.proceed();
                });
            } catch (RequestRejectedException rejection) {
                throw rejection;
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
                if (proceeded[0] || context.isCancelled() || Thread.currentThread().isInterrupted()
                        || failure instanceof CancellationException
                        || (failure instanceof SQLException exception && "57014".equals(exception.getSQLState()))
                        || !sql.restoreIfSafe(checkpoint)) {
                    throw failure;
                }
                logger.warn("Plugin {} failed before proceeding; continuing with its changes discarded", id, failure);
                chain.proceed();
            }
        };
    }

    private static InterceptorExecutor executorFor(Map<PluginConfiguration, RequestInterceptor> interceptors,
                                                    String datasource) {
        List<RequestInterceptor> selected = new ArrayList<>();
        interceptors.forEach((configuration, interceptor) -> {
            if (configuration.datasources().isEmpty()
                    || (datasource != null && configuration.datasources().contains(datasource))) {
                selected.add(interceptor);
            }
        });
        return new InterceptorExecutor(selected);
    }

    public InterceptorExecutor executorFor(String datasource) {
        return datasourceExecutors.getOrDefault(datasource, defaultExecutor);
    }

    public boolean hasInterceptors() {
        return hasInterceptors;
    }

    public boolean hasExtensions() {
        return hasInterceptors || hasListeners;
    }

    public boolean hasSessionListeners() {
        return hasSessionListeners;
    }

    public boolean hasTransactionListeners() {
        return hasTransactionListeners;
    }

    public boolean hasResultSetListeners() {
        return hasResultSetListeners;
    }

    public void notifyResultSetLifecycle(String datasource, String datasourceId, String sessionId,
                                         String resultSetId, ResultSetLifecycleEvent.Kind kind) {
        List<ResultSetLifecycleListener> listeners =
                datasourceResultSetListeners.getOrDefault(datasource, defaultResultSetListeners);
        if (listeners.isEmpty()) {
            return;
        }
        ResultSetLifecycleEvent event = new ResultSetLifecycleEvent(kind, datasourceId, datasource,
                sessionId, resultSetId);
        for (ResultSetLifecycleListener listener : listeners) {
            try {
                listener.onResultSetLifecycle(event);
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable exception) {
                logger.warn("Result-set lifecycle listener failed", exception);
            }
        }
    }

    public List<TransactionLifecycleListener> transactionListenersFor(String datasource) {
        return datasourceTransactionListeners.getOrDefault(datasource, defaultTransactionListeners);
    }

    public static void notifyTransactionLifecycle(List<TransactionLifecycleListener> listeners,
                                                  TransactionLifecycleEvent event) {
        for (TransactionLifecycleListener listener : listeners) {
            try {
                listener.onTransactionLifecycle(event);
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable exception) {
                logger.warn("Transaction lifecycle listener failed", exception);
            }
        }
    }

    public void notifySessionLifecycle(String datasource, String datasourceId, String sessionId,
                                       boolean xa, boolean created) {
        List<SessionLifecycleListener> listeners =
                datasourceSessionListeners.getOrDefault(datasource, defaultSessionListeners);
        if (listeners.isEmpty()) {
            return;
        }
        SessionLifecycleEvent event = new SessionLifecycleEvent(
                created ? SessionLifecycleEvent.Kind.CREATED : SessionLifecycleEvent.Kind.REMOVED,
                datasourceId, datasource, sessionId, xa);
        for (SessionLifecycleListener listener : listeners) {
            try {
                listener.onSessionLifecycle(event);
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable exception) {
                logger.warn("Session lifecycle listener failed", exception);
            }
        }
    }

    public String layoutFingerprint() {
        return layoutFingerprint;
    }

    private static String layoutFingerprint(List<PluginConfiguration> enabled, Map<String, OjpPlugin> available) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (PluginConfiguration configuration : enabled) {
                hashValue(digest, configuration.id());
                hashValue(digest, available.get(configuration.id()).version());
                hashValue(digest, Integer.toString(configuration.order()));
                hashValue(digest, Boolean.toString(configuration.disableOnInitializationFailure()));
                hashValue(digest, Boolean.toString(configuration.continueOnRequestFailure()));
                List<String> datasources = configuration.datasources().stream().sorted().toList();
                hashValue(digest, Integer.toString(datasources.size()));
                datasources.forEach(value -> hashValue(digest, value));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static void hashValue(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    public List<RequestCompletionListener> listenersFor(String datasource) {
        return datasourceListeners.getOrDefault(datasource, defaultListeners);
    }

    private static <T> List<T> selectListeners(Map<PluginConfiguration, T> listeners, String datasource) {
        List<T> selected = new ArrayList<>();
        listeners.forEach((configuration, listener) -> {
            if (configuration.datasources().isEmpty()
                    || (datasource != null && configuration.datasources().contains(datasource))) {
                selected.add(listener);
            }
        });
        return List.copyOf(selected);
    }

    @Override
    public void close() throws Exception {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Throwable failure = shutdown(initialized, null);
        if (failure instanceof Exception exception) {
            throw exception;
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }

    private static Throwable shutdown(List<OjpPlugin> initialized, Throwable primary) {
        Throwable first = null;
        for (int index = initialized.size() - 1; index >= 0; index--) {
            OjpPlugin plugin = initialized.get(index);
            try {
                plugin.shutdown();
            } catch (Exception | Error failure) {
                logger.error("Plugin {} failed to shut down", plugin.id(), failure);
                if (primary != null) {
                    primary.addSuppressed(failure);
                } else if (first == null) {
                    first = failure;
                } else {
                    first.addSuppressed(failure);
                }
            }
        }
        return first;
    }
}
