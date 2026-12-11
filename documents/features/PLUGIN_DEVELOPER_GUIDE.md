# OJP plugin developer guide

The extension API is independent of the server, gRPC, connection pools and Calcite. Plugins are
trusted code running in the server process, not sandboxed code. Only install artifacts you trust.
The API is currently an initial, limited interface; it is **not** a comprehensive SQL security
boundary. By default, reflective JDBC resource calls can bypass its SQL hooks.

## Dependency and registration

Build against the version matching the server. The API targets Java 11; use a runtime compatible
with the server and your dependencies.

```xml
<dependency>
  <groupId>org.openjproxy</groupId>
  <artifactId>ojp-extension-api</artifactId>
  <version>1.2.0-SNAPSHOT</version>
  <scope>provided</scope>
</dependency>
```

List each public implementation with a public no-argument constructor in
`META-INF/services/org.openjproxy.extension.OjpPlugin`, for example:

```text
example.ExamplePlugin
```

Discovery does not enable a plugin. IDs must be unique; enabled IDs must be installed and report
the API major version `OjpPlugin.API_MAJOR_VERSION`, or startup fails. Configuration order is
ascending numeric order, then identifier for ties. Instances initialize in that order before
requests are accepted and shut down in reverse order after draining. Initialization failures
abort startup by default, with already-started instances shut down. An explicitly optional plugin
can set `ojp.plugin.<id>.startupFailure=disable` to shut it down and continue without it; if
cleanup fails, startup still aborts. Never use this policy for a mandatory plugin. Shutdown
failures are logged and do not prevent other instances from shutting down. There is one instance per configured plugin;
it must be thread-safe and close only resources it owns.

## Example: timing, validation and transformation

The following complete plugin selects one example behavior with its `action` configuration key.
It is a demonstration, not SQL injection protection.

```java
package example;

import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.atomic.LongAdder;
import org.openjproxy.extension.*;

public final class ExamplePlugin implements OjpPlugin, RequestInterceptor {
    private String action;
    private Map<String, String> datasourceActions = Map.of();
    private final LongAdder elapsedNanos = new LongAdder();

    public String id() { return "example"; }
    public String version() { return "1"; }
    public int apiMajorVersion() { return API_MAJOR_VERSION; }
    public void initialize(Map<String, String> config) {
        action = config.getOrDefault("action", "timing");
    }
    public void initialize(Map<String, String> config, Map<String, Map<String, String>> overrides) {
        initialize(config);
        Map<String, String> actions = new HashMap<>();
        overrides.forEach((name, values) -> actions.put(name, values.getOrDefault("action", "timing")));
        datasourceActions = Map.copyOf(actions);
    }
    public void shutdown() {
        System.out.println("Interceptor time in nanoseconds: " + elapsedNanos.sum());
    }
    public void intercept(RequestContext request, InterceptorChain chain) throws Exception {
        long start = System.nanoTime();
        String selectedAction = datasourceActions.getOrDefault(request.datasourceName(), action);
        try {
            if (request instanceof SqlRequestContext) {
                SqlRequestContext sql = (SqlRequestContext) request;
                if ("validate".equals(selectedAction) && sql.effectiveSql().isBlank()) {
                    throw new RequestRejectedException("SQL must not be blank");
                }
                if ("rewrite".equals(selectedAction) && sql.canReplaceSql()
                        && "select 1".equalsIgnoreCase(sql.effectiveSql().trim())) {
                    sql.replaceSql("select 2");
                }
            }
            chain.proceed();
        } finally {
            elapsedNanos.add(System.nanoTime() - start);
        }
    }
}
```

An interceptor has two supported choices: call `chain.proceed()` once to let OJP handle the request,
or throw `RequestRejectedException` to reject it. For example:

```java
if (request.isCancelled()) {
    throw new RequestRejectedException("Request cancelled");
}
chain.proceed();
```

The interceptor can inspect metadata or make a permitted SQL replacement before proceeding. After
proceeding, it may do post-request work, but cannot change SQL. It must not retain the context or
continuation, call the continuation from another thread, or call it more than once.

A plugin can send a synthetic response only if it has another way to write that response. The
current interceptor API does not provide a response writer; returning without proceeding or
rejecting is an error. Rewrites are rejected for requests with bindings, batch additions, a tracked
statement ID, generated keys, or a `?` character in the SQL.
For intercepted updates reusing a registered prepared-statement ID, OJP checks that the supplied
SQL exactly matches the SQL recorded when that statement was created; unknown or mismatched
identities are rejected before interception. Rewrites are also disabled when creating a
generated-key-tracked statement so later reuse retains the same SQL identity. This check does not
cover reflective execution.

An interceptor using a metadata snapshot can call
`requireMatchingExecutionSchema(snapshot.catalog(), snapshot.schema())` before proceeding. Core
then rejects execution on a replica or with a different default catalog/schema.
`defaultSchemaIdentity()` can check whether cached metadata still matches the default observed on
a separate core-owned connection. It is not a guarantee about the eventual execution connection.
Multiple constraints must agree. This checks defaults, not search paths, privileges or metadata
freshness, and is not a security sandbox. Catalog or schema may be null for drivers that use
only one of them; both cannot be null. If the connection has no catalog and the driver reports
that catalogs are not supported in table definitions, metadata may contain a placeholder catalog;
tables are selected by schema and columns are matched to each table's reported identity.

Interceptor errors before execution reject the request by default. An optional, side-effect-free
interceptor can set `ojp.plugin.<id>.requestFailure=continue`: for an ordinary exception before
`proceed`, core discards that interceptor's SQL and execution-schema changes and continues with
the preceding interceptors' state. Explicit rejections, cancellation, interruption, errors,
failures after `proceed`, and failures after accessing `attributes()` still reject. Attribute
objects and external side effects cannot be rolled back, so never use this policy for a security
or mandatory plugin, or for a plugin with side effects. The policy is per plugin, not per
datasource. After a completed operation, interceptor failures are logged without changing its
outcome. Fatal JVM errors and thread termination are not isolated.

### Requiring SQL interception

Set `ojp.plugins.requireSqlInterception=true` (or `OJP_PLUGINS_REQUIRESQLINTERCEPTION=true`) to
reject SQL requests for datasources without an active interceptor and restrict reflective resource
calls globally. Startup fails if no interceptor is active or an enabled plugin uses
`startupFailure=disable` or `requestFailure=continue`. The default is `false`.

In this mode, reflective calls are rejected except unchained, argument-free `close` calls on
registered statements, result sets or LOBs, and `cancel` or `clearBatch` calls on registered
statements. Transaction rollback, XA operations, result fetching and session termination remain
available. Binary-stream creation is also rejected because it can prepare SQL before interception.
Metadata and other reflective calls, including callable-statement execution, are unavailable;
clients depending on them may not work. The server rejects rather than intercepts those operations.

This guard does not make plugins a database security sandbox. Interceptors must enforce their own
policy; parameter values and database-side effects are not comprehensively exposed, and database
authentication and permissions remain necessary.

Implement `RequestCompletionListener` in a plugin to observe terminal responses:

```java
public void onRequestCompleted(RequestCompletion event) {
    // Record bounded-cardinality metrics using event.requestType() and event.successful().
}
```

The callback is synchronous, must be thread-safe and should not block. Nonfatal listener failures are
logged and do not alter the terminal response. This event describes a SQL request's response,
not the lifetime of a result set, transaction or session. It does not expose JDBC resources.

Implement `SessionLifecycleListener` to receive `CREATED` and `REMOVED` events for applicable
logical sessions. They are delivered synchronously in creation/removal order, once per registered
session, including concurrent termination and idle cleanup. `CREATED` means registered, not that
the client connection request has completed or a physical connection has been acquired. `REMOVED`
means the session was removed
from OJP's manager; it does not assert that a pooled XA backend or all JDBC resources were physically
closed. Callbacks must be thread-safe and nonblocking. Nonfatal listener failures are logged and do
not change the session operation. No JDBC resource is exposed.

Implement `TransactionLifecycleListener` to observe terminal responses for local begin, commit and
rollback and XA start, end, prepare, commit, rollback and forget. A successful event means OJP
produced a successful response, not that the client received it. A failed response does not prove a
commit or rollback did not happen. XA prepare exposes its result when a response was produced;
branch identifiers are not exposed, so concurrent XA branches cannot be correlated with these
events. XA recovery is not covered. Events are synchronous, scoped to configured datasources,
and emitted after the terminal response; callbacks must be thread-safe and nonblocking. Events from
different requests may arrive out of order. Nonfatal listener failures are logged and cannot change
the response or prevent rollback. No transaction or JDBC resource is exposed.

Implement `ResultSetLifecycleListener` to observe result sets registered in a logical session.
`REGISTERED` means OJP assigned a result-set ID; `EXHAUSTED` means OJP first observed `next()`
returning false during streaming, fetching or a direct reflective call. It does not mean the client
has received all rows, and a scrollable cursor may subsequently move again.
`EXPLICIT_CLOSE_SUCCEEDED` means a direct result-set `close()` call returned successfully; implicit
closure by a statement, connection or driver is not observed. `REMOVED` means OJP removed the
owning session and its result-set registry, not that a pooled XA backend physically closed.
Each event is delivered at most once per registered ID, with registration before other events and
removal last; exhaustion or explicit closure may never occur. Cache-hit responses without a
registered JDBC result set do not produce these events. Callbacks run synchronously, must be
thread-safe and nonblocking, and cannot change outcomes. Nonfatal callback failures are logged.
The events expose identifiers, not JDBC objects or row data; do not use identifiers as metric labels.

## Configuration and installation

Copy your JAR and required dependencies into the directory configured by `ojp.libs.path`
(default `./ojp-libs`), then restart. The server loads this directory using a shared parent-first
classloader. Shade and relocate conflicting private dependencies where appropriate, but do not
bundle or relocate the extension API. There is no per-plugin classloader isolation or hot reload.

Use JVM properties or uppercase environment variables (replace dots and hyphens with underscores):

```properties
ojp.plugins=example
ojp.plugin.example.enabled=true
ojp.plugin.example.order=100
ojp.plugin.example.datasources=production
ojp.plugin.example.config=action=timing
ojp.plugin.example.datasourceOverrides=production
ojp.plugin.example.datasource.production.config=action=validate
```

Omit `datasources` to apply to all. The selector uses the datasource name supplied at connection
time, or `default` when no name is supplied. `datasourceId()` currently returns the opaque
connection hash to distinguish metadata caches; `datasourceName()` returns the selector name.
When SQL interceptors apply, a request identifying an existing session must use that session's
datasource ID; mismatches are rejected before execution. Listener-only configurations observe the
registered datasource without rejecting requests. Transaction notifications use the
registered session's datasource without blocking rollback or other transaction operations.
`datasourceOverrides` lists names with overrides (letters, digits, `_` and `-`); each override
is merged over the global config. Plugins supporting overrides implement the two-argument
`initialize` method and select a prevalidated configuration using `datasourceName()`. A plugin
that does not implement that method fails startup rather than silently ignoring overrides. The
SQL enhancer supports overrides. Per-request fail-open policies are not yet implemented. JVM
properties override environment variables. `config` is a semicolon-separated list of `key=value`
pairs. Configuration and plugin state must not contain credentials in log output.

For example, to enable validation on all datasources but select optimization for `production`:

```properties
ojp.plugins=sql-enhancer
ojp.plugin.sql-enhancer.config=mode=VALIDATE
ojp.plugin.sql-enhancer.datasourceOverrides=production
ojp.plugin.sql-enhancer.datasource.production.config=mode=OPTIMIZE;dialect=POSTGRESQL
```

For Docker, mount the JAR directory at `/opt/ojp/ojp-libs` and provide settings through
`JAVA_TOOL_OPTIONS` or environment variables. In Kubernetes, mount a volume at that path and set
the same environment variables in the container; mounting a directory replaces bundled files, so
include any JDBC drivers and plugins needed by the deployment. Compare plugin IDs, versions, order
and effective non-secret settings across every cluster node. Startup logs include a deterministic
layout fingerprint over enabled IDs, versions, order, datasource selectors and failure policies. Plugin-specific
settings are excluded because they may contain secrets; equal fingerprints therefore do not prove
identical configurations or artifact contents. No distributed coordination is provided.

## SQL enhancer plugin

`ojp-plugin-sql-enhancer` is a Calcite-based, experimental plugin and is disabled by default.
Build it with the reactor and install its shaded JAR in `ojp-libs`. Docker image build workflows
include it; the server can run without the JAR or Calcite when the plugin is disabled.

```text
-Dojp.sql.enhancer.enabled=true
-Dojp.sql.enhancer.mode=OPTIMIZE
-Dojp.sql.enhancer.dialect=POSTGRESQL
```

Alternatively use `ojp.plugins=sql-enhancer` and
`ojp.plugin.sql-enhancer.config=mode=OPTIMIZE;dialect=POSTGRESQL`. The legacy enablement
property activates the same plugin; explicitly enabling a missing plugin fails startup.
Legacy mode, dialect, targetDialect, rules, logOptimizations, cacheEnabled, cacheSize, schema refresh
and schema fallback settings are mapped. `logOptimizations` controls per-optimization log messages,
not other SQL-related diagnostics; debug logging can expose SQL. Legacy optimization timeout and
schema load timeout are not currently applied. Historical server behavior passed unsupported syntax
through; this remains the default. Explicit `ojp.sql.enhancer.failOnValidationError=true`
requests rejection instead. The plugin also accepts `failOnValidationError` in its config.
The global plugin setting `maxDatasourceEngines` bounds retained datasource engines (default
256). Idle engines are evicted least-recently-used; if every engine is processing a request,
a request for another datasource is rejected with SQLState `53000` rather than bypassing
validation. This setting is global and cannot be overridden per datasource.

Enhancement is attempted on query requests without existing bindings, prepared statement identity
or session, when a metadata snapshot can be acquired. Metadata uses a separate core-owned pooled
connection and admission permit; it is unavailable in existing sessions and XA. For each eligible
query, the enhancer acquires a connection and permit to check the current default catalog/schema.
Cached metadata is refreshed when this identity changes or the refresh interval expires. If a
separate metadata connection reports a different default, the snapshot is not used. For transformed SQL, the enhancer
requires the execution connection's default catalog and schema to match the snapshot and rejects
replica-routed execution with SQLState `0A000`. A mismatch is rejected rather than executing a
rewrite based on the wrong schema. Differing defaults among pooled connections can still cause
rejections. Matching defaults do not prove identical search
paths, roles, permissions or metadata; use only where these are consistent. Unsupported
transformations and, when fallback is enabled, unavailable metadata retain original SQL. Validate
generated SQL and types against the target database; this feature is not recommended for production.

## Coverage and testing

| Operation | Initial coverage |
| --- | --- |
| Execute query / update requests | Interception and terminal response notification |
| Parameters, prepared IDs, batch additions | Inspected, but rewrites rejected |
| Reflective JDBC resource execution / callable statements / batches | Not intercepted; optionally rejected when SQL interception is required |
| Logical session creation and removal, including XA sessions | Observational session lifecycle events |
| Local transaction and XA start/end/prepare/commit/rollback/forget | Observational terminal-response events; no interception |
| XA recovery, fetch, LOB and resource closure | Not intercepted; core owns cleanup |
| Registered result sets | Observational registration, first exhaustion, explicit close and session removal events |

Use unit tests for ordering, rejection and continuation errors, and run integration tests using an
external JAR and the databases you support. The repository's `ExternalPluginIntegrationTest` builds
an independent plugin against the API and exercises it through a running server. Check startup logs
for discovery, enablement, order and compatibility errors; confirm the JAR includes the ServiceLoader
file and that the configured ID matches `id()`. Neither SQL, credentials nor session IDs should be
used as metric labels. The [benchmark protocol](../analysis/EXTENSION_BENCHMARK.md) provides
baseline, no-op chain, enhancer and rejection profiles; no results or performance guarantees
have been established.

When OJP telemetry is enabled, interceptor invocations, plugin failures, rejections, SQL
transformations and duration are exposed as `ojp.plugin.*` OpenTelemetry metrics. The only
attribute is the configured plugin ID. Duration includes downstream processing; a transformation
is counted when a changed SQL value is passed to the continuation.
