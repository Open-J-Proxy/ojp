# Request Lifecycle Interceptor API Analysis

PR [#744](https://github.com/Open-J-Proxy/ojp/pull/744) added this analysis, not an implementation. The earlier, closed and unmerged [PR #331](https://github.com/Open-J-Proxy/ojp/pull/331) contains an interceptor implementation against an older architecture. It is historical reference material, not a compatible implementation to copy.

## Implementation status

The initial implementation provides an independent extension API, explicit ServiceLoader activation,
ordered SQL request interception, terminal-response listeners, and an experimental SQL enhancer plugin.
The [plugin guide](../features/PLUGIN_DEVELOPER_GUIDE.md) describes the implemented configuration and
limitations. The analysis below preserves the historical investigation and proposed design; proposed
features are not automatically implemented. In particular, interception does **not** cover every
database operation and must not be used as a mandatory SQL security boundary.

The implemented order for query and update requests is: interceptor chain, then the existing action's
SQL classification, circuit breaker, admission, routing, cache, connection acquisition, statement
creation, binding and execution. SQL and existing bindings cannot be independently rewritten:
rewrites are rejected for bound requests, existing statement IDs, batch additions and SQL
containing a `?` character (including literals, conservatively). Interceptors
must call their synchronous, thread-confined continuation at most once or explicitly reject; implicit
short-circuits fail. Successful synthetic responses are not supported. Exceptions from post-execution
interceptor work are logged rather than turning a successful operation into a reported failure.
Intercepted updates that reuse prepared-statement identifiers must match the SQL recorded at
statement creation; unverifiable or mismatched identifiers are rejected before interception.
Rewrites are also disabled when creating generated-key-tracked statements.
Terminal response notifications are observational, exactly once per terminal SQL response, and do not
mean a server-side result set has been consumed or closed.
Logical session creation and manager removal are also observable, once per registered session and
in that order. Removal is not a guarantee of physical resource closure, especially for pooled XA.
Local transaction and XA start/end/prepare/commit/rollback/forget terminal responses are observable.
These events describe responses, not definitive database transaction state; a failed commit response
can follow a committed write. They do not expose XA branch identifiers, cover XA recovery or enforce
ordering across different requests. Listener failures do not change responses or block cleanup.
Registered result sets emit observational registration, first observed exhaustion, successful
explicit result-set close and session-registry removal events. Exhaustion is not response completion;
registry removal is not guaranteed physical closure, and implicit closure by JDBC statements or
connections is not observed. Cache hits without registered result sets do not produce these events.

Datasource overrides are merged with global plugin settings and supplied as immutable, complete
maps at initialization. Plugins opt in to applying these using the request's datasource name;
plugins that do not support overrides reject them at startup. The connection-hash datasource ID
remains separate so the enhancer does not share metadata caches across connection identities.
When SQL interceptors apply, requests for existing sessions with a mismatched datasource ID are
rejected before execution. Listener-only configurations and transaction events use the registered
session's datasource without rejecting requests.

Optional `ojp.plugins.requireSqlInterception=true` rejects SQL requests without an applicable
interceptor and blocks reflective resource calls other than narrowly defined cleanup. It fails
startup without an active interceptor and disallows startup-disable policies. Binary-stream
creation is rejected because it can prepare SQL before interception. This is a conservative
compatibility-breaking mode, not a general database security sandbox or interception of reflection.

Metadata snapshots use separate core-owned connections and admission permits before routing, and
are unavailable in existing sessions and XA. Plugins own only their own resources. No per-plugin
classloader isolation, hot reload, comprehensive physical resource lifecycle events or measured
performance guarantee is provided. Optional side-effect-free interceptors may continue on ordinary
pre-continuation exceptions only when request attributes have not been accessed; SQL and execution
schema changes are restored. Explicit rejection, cancellation and errors never trigger fallback;
neither do failures after continuation, which cannot cause re-execution. Optional plugins may
explicitly be disabled on initialization failure, provided cleanup succeeds. The logged plugin-layout
fingerprint excludes all plugin-specific settings because those may contain secrets, so it
cannot establish configuration or binary equality.
The enhancer requires transformed SQL to execute on the primary datasource with the same default
catalog and schema as its snapshot; mismatches and replica routing are rejected before execution.
For each eligible query, the enhancer checks the default catalog/schema through a separate pooled
connection and refreshes its per-datasource snapshot and SQL cache when that identity changes.
An identity mismatch between metadata and execution connections can still cause rejection. Matching
defaults do not establish equal search paths, roles, permissions or metadata. The enhancer remains
experimental, and its fallback cannot make arbitrary SQL rewrites safe.

## Purpose

Evaluate a plugin API, inspired by Servlet Filters, for modules to participate in server-side request processing. Historical findings and proposals are retained below.

## Current State

Before this implementation, OJP used `ServiceLoader` for extension points such as XA connection-pool providers but did not expose a request interceptor SPI. The gRPC `StatementServiceImpl` delegates operations to server actions, and request-related behavior is coordinated through those actions and shared server context.

This creates a useful foundation: the existing SPI and external-library loading approach can inform plugin discovery, while interception should be placed at the OJP request/action layer rather than treating database requests as generic gRPC transport events.

## Problem and Goals

Cross-cutting behavior—such as SQL transformation, admission control, circuit breaking, request metrics, and audit logging—can require coordination with request execution. Without a common extension contract, each feature needs its own integration point and third-party modules cannot participate consistently.

An interceptor API should:

- Offer stable, documented hooks around server request processing.
- Allow ordered, composable plugins, including short-circuiting where appropriate.
- Reuse OJP's existing SPI and external-library loading conventions.
- Preserve current behavior when no plugins are configured.
- Keep database, session, transaction, and resource ownership in OJP core.

It should not expose unrestricted access to pooled connections or replace the existing connection-pool SPIs.

## Options Considered

| Option | Benefits | Limitations |
| --- | --- | --- |
| Request lifecycle interceptor chain | Ordered hooks, can transform context or short-circuit, supports before/after work and cleanup | Requires precise rules for ordering, exceptions, context mutation, and resource ownership |
| More specialized SPIs or action hooks | Smaller contracts tailored to individual features; easier to constrain capabilities | Can reproduce today's separate integration patterns and grow into many overlapping APIs |
| gRPC server interceptors | Established hooks for transport-level concerns such as metadata and authentication | Do not naturally model SQL execution, admission slots, result processing, or database-resource cleanup |
| Event/listener API | Suitable for observation and asynchronous side effects | Poor fit for synchronous transformation, admission decisions, or short-circuiting |

**Assessment:** A request-level chain best fits synchronous extensions that need to observe or influence processing. gRPC interceptors remain appropriate for transport concerns, and events remain useful for notifications. Neither should be stretched to own database lifecycle behavior.

## Candidate Design

Use a small request-scoped context and an ordered chain. An interceptor could declare its identity, priority, supported request types/phases, and an invocation method that receives the context and continuation. The context should expose only the information and capabilities needed for the supported use cases.

Potential phases include:

1. **Before request** — validate or enrich request metadata.
2. **Before execution** — validate or transform SQL, perform a circuit-breaker check.
3. **Resource acquisition** — coordinate with admission control where ownership boundaries are explicit.
4. **After execution** — inspect or transform a result only where result streaming semantics permit.
5. **Resource release** — release resources acquired by an interceptor.
6. **After request / failure** — record outcomes and perform final cleanup.

These are candidate boundaries, not a required eight-phase contract. Start with the smallest set that has clear semantics. In particular, avoid exposing an “execution” hook that permits plugins to bypass core execution or hold server-owned connections.

The chain needs deterministic ordering and well-defined continuation behavior: whether an interceptor may invoke the continuation zero, one, or multiple times; how short-circuit results are represented; and how failures are mapped to gRPC responses. Cleanup must run on success, short-circuit, and failure, without allowing a plugin exception to skip core resource release.

## Discovery and Compatibility

`ServiceLoader` is consistent with existing OJP extension points. Plugin loading should follow the server's established external-library path and startup behavior. Discovery alone is not a sufficient lifecycle policy: operators need a clear way to enable, disable, and diagnose plugins.

The API is a server-side compatibility surface. It needs an explicit versioning policy, stable context semantics, deterministic handling of duplicate identifiers, and clear behavior when a provider fails to load. Plugins are trusted code running in the server process; classloading does not provide sandboxing or isolation.

## Risks and Open Questions

- **API scope:** Which request types and phases have sufficiently stable semantics to publish?
- **Ordering:** Is priority alone adequate, and how are ties resolved deterministically?
- **Context exposure:** Which SQL, session, datasource, and result details may plugins access? Sensitive credentials and mutable core state should not be exposed by default.
- **Mutation:** Which fields can be changed, and how are original and transformed SQL retained for diagnostics?
- **Execution semantics:** How are streaming results, batches, prepared statements, transactions, and cancellation represented?
- **Cleanup:** What guarantees apply when a plugin fails, returns early, or acquires its own resource?
- **Reliability:** Should plugin failures fail a request, be isolated, or be configurable by phase? Silent continuation could hide correctness or security failures.
- **Performance:** What is the measured overhead with no plugins and with representative chains? No latency claim should be made before benchmarking.
- **Security and operations:** How are plugin provenance, configuration, startup diagnostics, and deployment risks communicated to operators?
- **Testing:** How will ordering, short-circuiting, exceptions, cleanup, and real server behavior be tested?

## Recommendation

Proceed with a design prototype before committing to a broad lifecycle API. First define the request context, supported use cases, ordering and exception semantics, and cleanup guarantees. Then validate the design against one transformation use case and one observational use case, without migrating all existing behavior at once.

Keep the first API narrowly scoped to request processing, preserve existing behavior when disabled or unused, and measure its overhead. Add phases or capabilities only when a concrete use case demonstrates the need. Treat compatibility, plugin trust, and failure handling as core API requirements rather than later implementation details.

## Pre-migration implementation findings

The following describes the code examined before the migration, **not** the current implementation:

1. `StatementServiceImpl` constructs one `SqlEnhancerEngine` directly, passes it through `ActionContext`, and shuts it down itself. It passes only the enabled flag: the selected constructor uses the generic dialect and disables relational conversion and optimization, without a schema cache or loader. Other enhancer configuration properties therefore cannot simply be assumed to reach this instance. The enhancer is experimental and disabled by default.
2. `CommandExecutionHelper.executeWithResilience` hashes the original request SQL, performs the circuit-breaker pre-check and selects statement-scoped admission or monitoring for a session that already holds a permit. It also records metrics against the original SQL.
3. `ExecuteQueryAction` selects a read replica and acquires the session connection, then performs cache lookup using the original SQL and parameters. Only on a cache miss does it call the enhancer, then create and execute a statement. Cache storage is wrapped with the enhanced SQL. Consequently, routing, circuit-breaker and admission decisions precede enhancement, and cache lookup and storage can use different SQL.
4. `ExecuteUpdateAction` detects session affinity using the original SQL, handles existing prepared statements and batches, invalidates the cache using the original SQL, and marks write stickiness. It does not call the enhancer.
5. `CallResourceAction` resolves JDBC resources and invokes methods reflectively, including on statements, prepared statements, callable statements and connections. It can therefore perform database operations without passing through the query or update action. It also handles operations needed for cleanup.
6. `FetchNextRowsAction` is a separate request against a server-side result set. A query response completing is not the same as the result set being exhausted or closed.
7. When an engine is constructed with a schema cache and loader, `SqlEnhancerEngine.ensureSchemaLoaded` can acquire a separate datasource connection. The instance currently constructed by `StatementServiceImpl` has neither, so this call returns without loading a schema. `SchemaCache` holds one current schema rather than a key per datasource, catalog and schema. The engine's SQL cache is keyed by SQL alone. These boundaries must be reconsidered before sharing enhancement across datasources.
8. `DriverLoader` creates a parent-first `URLClassLoader` for JARs in the configured external library directory and installs it as the startup thread's context classloader. The existing connection-pool SPIs use `ServiceLoader`. Plugins in that common loader would share dependencies; it is not per-plugin isolation.
9. `GrpcServer` currently registers its shutdown hook after `server.start()` and invokes enhancer shutdown before draining the gRPC server. A plugin lifecycle must also cover startup failure and must not shut down an instance while requests are still using it.

The Calcite imports in production Java sources are confined to the server SQL package. `SqlSessionAffinityDetector` in that package is core routing/session behavior and must not move simply because the enhancer moves. The Calcite-based slow-query complexity analysis is a proposal, not an independent production use of Calcite, and its own analysis recommends against implementing it because of type compatibility limitations.

## Design for an extension implementation

The following decisions describe the intended design. They must not be interpreted as features already available in OJP.

### Boundaries and ownership

Create `ojp-extension-api` with no dependency on the server, protobuf, gRPC, a connection pool, or Calcite. A plugin has an identifier, version, supported API version, initialization and shutdown callbacks. Separate synchronous interceptors from observational lifecycle listeners. Introduce a specialized provider only when a real capability needs it; the SQL enhancer does not justify a general routing or cache provider by itself.

One configured plugin instance is shared by concurrent requests on a server. Plugins must be thread-safe and own only their own resources. Core retains connections, permits, sessions, transactions, XA state, statements, result sets, response observers and protocol completion. Plugin classloading is not a security sandbox: installed plugins are trusted code in the server process.

Contexts should have immutable request metadata, original and effective SQL, request-scoped attributes, deadline/cancellation information and narrowly controlled mutation. Do not copy LOBs or expose credentials, mutable JDBC objects, session implementations or core state. Parameter values should not be exposed until there is an explicit authorization and lifetime contract. A rejection is an explicit outcome, not a synthetic success. The framework must detect an interceptor returning without either rejection or continuation.

### Execution ordering

The desired logical order for an eligible SQL request is:

```mermaid
flowchart LR
    A[Validate request envelope] --> B[Intercept and validate SQL and bindings]
    B --> C[Classify effective SQL and select routing]
    C --> D[Circuit breaker and admission]
    D --> E[Cache lookup]
    E --> F[Acquire connection just in time]
    F --> G[Create statement and bind parameters]
    G --> H[Execute and stream response]
    H --> I[Core cleanup and outcome notifications]
```

The diagram omits cache-hit and error branches; both still need their own core cleanup and exactly one terminal response. SQL transformation must precede every SQL-dependent decision, including affinity, slow-query classification, cache keys, invalidation and metrics. Keep original SQL separately for diagnostics. Do not let a plugin replace SQL after these decisions unless core can establish that the relevant properties are preserved or safely rerun the decisions. The implementation must account for session-scoped versus statement-scoped permits, sticky reads, and active local or XA transactions.

Metadata-dependent transformation requires a separate controlled boundary. A generic metadata service should return immutable descriptors keyed by datasource, catalog and schema; plugins must not receive the datasource or connection. Core must account for any metadata connection in the same budget and admission rules, close it on every path, and not borrow an active transaction's connection. Cached metadata and bounded refresh can avoid repeated acquisition. If metadata is unavailable before routing, either retain original SQL under an explicitly safe policy or reject; do not silently rewrite after routing. A second connection while a request holds a permit can deadlock a constrained pool, so the acquisition and waiting policy needs explicit tests.

### Parameters and existing statements

SQL and bindings form one execution unit. Marker count alone does not establish that parameter order or meaning is preserved. Until a transformation can provide a verified mapping, reject or fall back on any rewrite of parameterized SQL whose bindings cannot be proven unchanged. Never expand values into SQL. Previously prepared statement identifiers refer to SQL already prepared on a connection; do not substitute new SQL for an existing identifier. Callable statements, generated keys, LOBs and batches require their own explicit treatment rather than assuming ordinary statement execution semantics.

### Continuation and failure semantics

Interceptors enter in configured order and unwind in reverse order. A continuation is synchronous, request-scoped, thread-confined and single-use; it cannot escape the callback, recurse, re-enter, or execute the terminal operation twice. Core must enforce these properties, not rely on plugin discipline. Cleanup for core-owned resources remains outside plugin control.

| Phase | Required behavior |
| --- | --- |
| Discovery or initialization | Validate enabled IDs, compatibility and duplicates before accepting requests. If initialization fails, close already initialized plugins in reverse order; either fail startup or explicitly disable the affected plugin according to configuration. Never silently omit an explicitly required plugin. |
| Before execution | Mandatory validation fails closed. Fail-open is permissible only when core can discard all tentative mutations and establish that no execution or side effect occurred; otherwise reject. |
| During execution | Preserve the original database exception, SQLState and vendor code. No plugin continuation may retry a write, transaction operation or partially streamed request. |
| After execution or response | An observational or post-continuation plugin failure is logged and counted; it must not replace a successful write with an error or generate a second terminal response. Database exceptions must not be swallowed by a plugin. |
| Cleanup or shutdown | Core cleanup always runs. Report plugin cleanup errors without masking the primary database error; attempt shutdown of remaining plugins even if one fails. Stop accepting requests and drain in-flight invocations before closing plugins in reverse initialization order. |

Request processing, database execution, response completion, result-set exhaustion/closure, cancellation and session termination are distinct lifecycle scopes. A synchronous continuation returning is not evidence that a result set has been consumed. Listener events must be defined and emitted once per scope; never expose or buffer a JDBC result set just to notify a plugin. No asynchronous listener should be introduced without bounded capacity and a documented overflow policy.

### Coverage and security

This matrix describes the **current enhancer call**, not future interceptor coverage. A proposed initial interceptor must publish its actual coverage separately.

| Operation | Current enhancer behavior | Important limitation |
| --- | --- | --- |
| Query action, regular or newly prepared | Called on cache miss after routing, connection acquisition and cache lookup | Bindings are not explicitly remapped; transformed SQL is too late for earlier decisions |
| Update action, generated keys and batch addition | Not called | Existing prepared statements can be reused by ID |
| Reflective statement, prepared or callable execution | Not called | `CallResourceAction` can invoke JDBC methods independently |
| Local transaction and XA actions | Not called | Transaction boundaries and recovery remain core-owned |
| Result-set fetching and resource closure | Not called | Later requests have a separate lifecycle from initial execution |
| LOB operations and session termination | Not called | Cleanup must remain available even if a plugin rejects or fails |

These gaps mean neither the existing enhancer nor an interceptor wired only into the query/update actions can enforce a mandatory SQL security policy. Before offering such a guarantee, enumerate and intercept or deny every relevant execution route, including reflective and previously prepared operations, without blocking rollback, close or termination.

### Discovery, configuration and compatibility

Use explicit activation after `ServiceLoader` discovery; discovery alone must not enable a plugin. Configuration must define stable IDs, enabled state, order, datasource applicability, plugin settings and safe failure policy. Sort by order and a documented deterministic tie-breaker, reject duplicate IDs and incompatible API major versions, and validate configuration before startup. Initialize in execution order and close in reverse order, including partial startup failure. Hot reload is out of scope.

The API should use explicit version compatibility, with incompatible major versions rejected at startup. Additive changes must preserve existing plugin binaries or require a new major version. Keep implementation details and transport-generated types out of the public API. The existing external library loader can be a starting point, but shared dependencies can conflict; if per-plugin loaders are added, they must delegate API classes to the parent and be closed after shutdown.

Preserve `ojp.sql.enhancer.enabled` as an opt-in compatibility setting and map existing settings to the plugin. Explicit enablement with a missing plugin must fail startup clearly. Shipping the plugin and its Calcite dependencies as an optional runtime component must not create a server compile dependency on the plugin. The plugin's metadata and SQL caches must distinguish datasource and relevant schema/dialect/configuration; otherwise the same SQL on two databases can reuse an incorrect result. Calcite remains experimental with the limitations described in the existing SQL enhancer documentation.

### Operations, observability and performance

Startup diagnostics should report discovered and enabled IDs, versions, compatibility and order, without printing secrets. A deterministic fingerprint over non-secret effective settings, IDs, versions and order helps operators compare nodes; identical fingerprints do not prove that secret settings or plugin artifacts are identical. Operators must deploy consistent plugin binaries and configuration across cluster nodes. No consensus mechanism is required.

Use bounded metric labels such as configured plugin ID and outcome; never label metrics with raw SQL, parameter values, session IDs or request IDs. Track initialization, invocation, duration, failures, rejections and transformations where appropriate. Avoid per-request logging by default.

Precompute applicable immutable chains where feasible, and bypass context and chain allocation when none applies. Measure the baseline, no-plugin path, one/five/ten no-op interceptors, enhancer enabled/disabled and failure paths under the same workload. Report throughput, p50/p95/p99 latency, CPU, memory, allocation and GC with workload, environment, warmup and repetitions. Acceptance thresholds must be set before comparing results; no negligible-overhead claim is established by this analysis.

### Migration and verification gates

Migrate enhancer-specific classes and tests to an independent module that depends only on the public API and Calcite. Retain the session affinity detector in core. Replace direct enhancer construction and action hooks with the generic mechanism; do not add enhancer-specific callbacks in the server. An independently packaged example plugin must be loaded from an external JAR in a real-server integration test.

Before calling the migration complete, test ordering, single-use and escaped continuations, concurrent requests, rejection, startup rollback, shutdown, failure phases and no-plugin operation. Database regression tests must exercise prepared and reused statements, batches, callable and reflective operations, generated keys, LOBs, local and XA transactions, result fetching/closure, pool exhaustion, read/write splitting, affinity, admission, circuit breaker and cache behavior. Verify schema cache isolation and refresh, plugin absence with and without explicit enablement, and execution without Calcite on the server classpath. Preserve the existing PostgreSQL enhancer integration tests. Benchmark results and a plugin developer guide are also required; this analysis is not a substitute for either.
