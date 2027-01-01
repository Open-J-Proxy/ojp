package org.openjproxy.plugin.sqlenhancer;

import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.RequestRejectedException;
import org.openjproxy.extension.SchemaDescriptor;
import org.openjproxy.extension.SchemaIdentity;
import org.openjproxy.extension.SqlRequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Experimental SQL enhancement using only the public OJP extension contracts.
 */
public final class SqlEnhancerPlugin implements OjpPlugin, RequestInterceptor {
    private static final Logger logger = LoggerFactory.getLogger(SqlEnhancerPlugin.class);
    private final Map<String, EngineState> engines = new LinkedHashMap<>(16, 0.75f, true);
    private final LongAdder invocations = new LongAdder();
    private final LongAdder transformations = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private Settings defaults;
    private Map<String, Settings> datasourceSettings = Map.of();
    private int maxDatasourceEngines;
    private boolean closed;

    /**
     * Returns the ID used to enable and configure this plugin.
     *
     * @return the plugin ID
     */
    @Override
    public String id() {
        return "sql-enhancer";
    }

    /**
     * Reads the plugin's build version for the server's logs and plugin layout fingerprint.
     * Maven replaces {@code ${project.version}} in the packaged resource during the build,
     * so the reported version stays in sync with the plugin artifact.
     *
     * @return the packaged plugin version
     * @throws IllegalStateException if the version resource is missing or invalid
     */
    @Override
    public String version() {
        try (InputStream input = SqlEnhancerPlugin.class.getResourceAsStream("version.properties")) {
            if (input == null) {
                throw new IllegalStateException("SQL enhancer version metadata is missing");
            }
            Properties properties = new Properties();
            properties.load(input);
            String version = properties.getProperty("version");
            if (version == null || version.isBlank()) {
                throw new IllegalStateException("SQL enhancer version metadata is invalid");
            }
            return version;
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to read SQL enhancer version metadata", exception);
        }
    }

    /**
     * Returns the extension API major version this plugin implements, so the server can
     * reject incompatible plugins during startup.
     *
     * @return the supported API major version
     */
    @Override
    public int apiMajorVersion() {
        return API_MAJOR_VERSION;
    }

    /**
     * Initializes the plugin with global settings and no datasource overrides.
     *
     * @param configuration global plugin settings
     */
    @Override
    public void initialize(Map<String, String> configuration) {
        initialize(configuration, Map.of());
    }

    /**
     * Validates global settings and the complete settings supplied for each named datasource.
     * The server calls this before accepting requests and has already merged each override
     * with the global settings. Engines are created later, when a datasource first needs one,
     * to avoid allocating resources for unused datasources.
     *
     * @param configuration global plugin settings
     * @param datasourceConfigurations effective settings for each named datasource
     * @throws IllegalArgumentException if a setting is invalid
     */
    @Override
    public void initialize(Map<String, String> configuration,
                           Map<String, Map<String, String>> datasourceConfigurations) {
        defaults = new Settings(configuration);
        maxDatasourceEngines = Integer.parseInt(configuration.getOrDefault("maxDatasourceEngines", "256"));
        if (maxDatasourceEngines <= 0) {
            throw new IllegalArgumentException("SQL enhancer maximum datasource engines must be positive");
        }
        Map<String, Settings> configured = new HashMap<>();
        datasourceConfigurations.forEach((name, values) -> configured.put(name, new Settings(values)));
        datasourceSettings = Map.copyOf(configured);
        logger.warn("SQL enhancer is experimental and may not support all database dialects or types");
    }

    private static boolean booleanProperty(Map<String, String> configuration, String key, boolean defaultValue) {
        String value = configuration.getOrDefault(key, Boolean.toString(defaultValue));
        if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
            throw new IllegalArgumentException("Invalid SQL enhancer setting: " + key);
        }
        return Boolean.parseBoolean(value);
    }

    /**
     * Processes SQL query requests and passes other requests through unchanged.
     * The {@code !} in the request-type check means queries are processed, not skipped;
     * update requests are passed through because the enhancer handles queries only.
     * Depending on the settings, a query can be validated or rewritten. Rewriting is
     * limited to eligible requests without an existing session, and uses schema metadata
     * plus an execution-schema check to avoid applying a rewrite to a different schema.
     * The datasource engine is released before the request continues.
     *
     * @param request request metadata and, for SQL requests, the SQL to process
     * @param chain continuation that executes the next interceptor or the request
     * @throws Exception if processing rejects or fails the request, or the continuation fails
     */
    @Override
    public void intercept(RequestContext request, InterceptorChain chain) throws Exception {
        if (!(request instanceof SqlRequestContext) || !"QUERY".equals(request.requestType())) {
            chain.proceed();
            return;
        }
        SqlRequestContext sql = (SqlRequestContext) request;
        invocations.increment();
        try {
            EngineState state = acquireEngine(sql);
            try {
                synchronized (state.lock) {
                    if (state.closed) {
                        throw new SQLException("SQL enhancer is shutting down", "57014");
                    }
                    if (state.settings.failOnValidationError) {
                        SqlValidationResult result = state.engine.validate(sql.effectiveSql());
                        if (!result.isValid()) {
                            throw new RequestRejectedException("SQL validation failed: " + result.getErrorMessage());
                        }
                    }
                    if (state.settings.mode.isConversionEnabled() && sql.canReplaceSql() && sql.sessionId().isBlank()) {
                        if (loadSchemaIfNeeded(state, sql)) {
                            SqlEnhancementResult result = state.engine.enhance(sql.effectiveSql());
                            if (result.isModified()) {
                                SchemaMetadata metadata = state.cache.getSchema(false);
                                sql.requireMatchingExecutionSchema(metadata.getCatalogName(), metadata.getSchemaName());
                                sql.replaceSql(result.getEnhancedSql());
                                transformations.increment();
                            }
                        }
                    } else if (state.settings.mode == SqlEnhancerMode.VALIDATE && !state.settings.failOnValidationError) {
                        state.engine.enhance(sql.effectiveSql());
                    }
                }
            } finally {
                synchronized (engines) {
                    state.users--;
                }
            }
        } catch (Exception exception) {
            failures.increment();
            throw exception;
        }
        chain.proceed();
    }

    private EngineState acquireEngine(SqlRequestContext sql) throws SQLException {
        synchronized (engines) {
            if (closed) {
                throw new SQLException("SQL enhancer is shutting down", "57014");
            }
            EngineState state = engines.get(sql.datasourceId());
            if (state == null) {
                if (engines.size() >= maxDatasourceEngines) {
                    Iterator<EngineState> iterator = engines.values().iterator();
                    boolean evicted = false;
                    while (iterator.hasNext()) {
                        EngineState candidate = iterator.next();
                        if (candidate.users == 0) {
                            iterator.remove();
                            candidate.engine.shutdown();
                            evicted = true;
                            break;
                        }
                    }
                    if (!evicted) {
                        throw new SQLException("SQL enhancer datasource capacity is exhausted", "53000");
                    }
                }
                String name = sql.datasourceName();
                state = createEngine(name == null ? defaults : datasourceSettings.getOrDefault(name, defaults));
                engines.put(sql.datasourceId(), state);
            }
            state.users++;
            return state;
        }
    }

    private EngineState createEngine(Settings settings) {
        SchemaCache cache = new SchemaCache();
        SchemaLoader loader = new SchemaLoader();
        SqlEnhancerEngine engine = new SqlEnhancerEngine(true, settings.dialect,
                settings.mode == SqlEnhancerMode.TRANSLATE ? settings.targetDialect : "",
                settings.mode.isConversionEnabled(), settings.mode.isOptimizationEnabled(), OptimizationMode.SYNC,
                settings.rules, cache, null, null, null, null, 0);
        engine.configureCache(settings.cacheEnabled, settings.cacheSize);
        engine.configureOptimizationLogging(settings.logOptimizations);
        return new EngineState(cache, loader, engine, settings);
    }

    private boolean loadSchemaIfNeeded(EngineState state, SqlRequestContext context) throws SQLException {
        try {
            Optional<SchemaIdentity> identity = context.defaultSchemaIdentity();
            if (identity.isEmpty()) {
                throw new SQLException("Default schema identity is unavailable for SQL enhancement");
            }
            SchemaIdentity current = identity.get();
            SchemaMetadata cached = state.cache.getSchema(false);
            if (cached != null && Objects.equals(cached.getCatalogName(), current.catalog())
                    && Objects.equals(cached.getSchemaName(), current.schema())
                    && !state.cache.needsRefresh(state.settings.refreshMillis)) {
                return true;
            }
            Optional<SchemaDescriptor> metadata = context.schemaMetadata(null, null);
            if (metadata.isEmpty()) {
                throw new SQLException("Schema metadata is unavailable for SQL enhancement");
            }
            SchemaDescriptor snapshot = metadata.get();
            if (!Objects.equals(snapshot.catalog(), current.catalog())
                    || !Objects.equals(snapshot.schema(), current.schema())) {
                throw new SQLException("Default schema changed while loading SQL enhancement metadata");
            }
            state.cache.updateSchema(state.loader.loadSchema(snapshot));
            state.engine.clearCache();
            return true;
        } catch (SQLException exception) {
            if (!state.settings.schemaFallback || context.isCancelled() || Thread.currentThread().isInterrupted()
                    || "57014".equals(exception.getSQLState())) {
                throw exception;
            }
            logger.warn("Schema metadata loading failed; using original SQL", exception);
            return false;
        }
    }

    /**
     * Prevents new engine use, shuts down the remaining datasource engines, and logs
     * request totals. The server calls this after in-flight requests have drained.
     */
    @Override
    public void shutdown() {
        List<EngineState> remaining;
        synchronized (engines) {
            closed = true;
            remaining = List.copyOf(engines.values());
            engines.clear();
        }
        remaining.forEach(state -> {
            synchronized (state.lock) {
                state.closed = true;
                state.engine.shutdown();
            }
        });
        logger.info("SQL enhancer: {} invocations, {} transformations, {} failures",
                invocations.sum(), transformations.sum(), failures.sum());
    }

    private static final class EngineState {
        private final Object lock = new Object();
        private final SchemaCache cache;
        private final SchemaLoader loader;
        private final SqlEnhancerEngine engine;
        private final Settings settings;
        private int users;
        private boolean closed;

        private EngineState(SchemaCache cache, SchemaLoader loader, SqlEnhancerEngine engine, Settings settings) {
            this.cache = cache;
            this.loader = loader;
            this.engine = engine;
            this.settings = settings;
        }
    }

    private static final class Settings {
        private final SqlEnhancerMode mode;
        private final String dialect;
        private final String targetDialect;
        private final List<String> rules;
        private final boolean failOnValidationError;
        private final boolean schemaFallback;
        private final boolean cacheEnabled;
        private final boolean logOptimizations;
        private final int cacheSize;
        private final long refreshMillis;

        private Settings(Map<String, String> configuration) {
            mode = SqlEnhancerMode.valueOf(configuration.getOrDefault("mode", "VALIDATE")
                    .toUpperCase(Locale.ROOT));
            dialect = configuration.getOrDefault("dialect", "GENERIC");
            targetDialect = configuration.getOrDefault("targetDialect", "");
            OjpSqlDialect.valueOf(dialect.toUpperCase(Locale.ROOT).replace("-", "_"));
            if (!targetDialect.isBlank()) {
                OjpSqlDialect.valueOf(targetDialect.toUpperCase(Locale.ROOT).replace("-", "_"));
            }
            String configuredRules = configuration.getOrDefault("rules", "");
            rules = configuredRules.isBlank() ? null : Arrays.asList(configuredRules.split(","));
            failOnValidationError = booleanProperty(configuration, "failOnValidationError", false);
            schemaFallback = booleanProperty(configuration, "schemaFallback", true);
            cacheEnabled = booleanProperty(configuration, "cacheEnabled", true);
            logOptimizations = booleanProperty(configuration, "logOptimizations", true);
            cacheSize = Integer.parseInt(configuration.getOrDefault("cacheSize", "1000"));
            if (cacheSize <= 0) {
                throw new IllegalArgumentException("SQL enhancer cache size must be positive");
            }
            boolean refreshEnabled = booleanProperty(configuration, "schemaRefreshEnabled", true);
            long hours = Long.parseLong(configuration.getOrDefault("schemaRefreshIntervalHours", "24"));
            if (hours < 0 || hours > TimeUnit.MILLISECONDS.toHours(Long.MAX_VALUE)) {
                throw new IllegalArgumentException("Invalid schema refresh interval");
            }
            refreshMillis = refreshEnabled ? TimeUnit.HOURS.toMillis(hours) : 0;
        }
    }
}
