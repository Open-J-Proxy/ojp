# Database Metadata Cache and DDL Invalidation Analysis

**Status:** Design proposal only; no runtime behavior or configuration is added.

## 1. Recommendation

Keep a bounded, in-memory metadata cache in each OJP Server to accelerate
repeated JDBC `DatabaseMetaData` reads, especially schema browsing by IDEs,
ORM startup, and schema inspection tools. Cache immutable metadata values,
not live JDBC objects or cursor identifiers. Invalidate affected metadata
when DDL executes, then reload it lazily from the database.

Prefer packaging the cache policy and storage as an **optional OJP plugin**,
using the extension API being implemented in
[PR #851](https://github.com/Open-J-Proxy/ojp/pull/851), with a small,
explicit core integration surface. The current PR is a foundation, not a
complete metadata-cache SPI; section 7 identifies the missing contracts.

**Clustered enablement depends on implementing the
[OJP messaging protocol](./OJP_MESSAGING_PROTOCOL_ANALYSIS.md)** and the
cache-specific recovery behavior described below. Its
[executive summary](./OJP_MESSAGING_PROTOCOL_SUMMARY.md) explains the
default client-relay and opt-in direct-mesh topologies. Reuse that substrate;
do not introduce a separate broker, server socket, or cache-specific mesh.

Messaging alone is not a consistency protocol. The existing proposal uses
best-effort cache broadcasts; even its `GUARANTEED` mode is not
crash-durable. Recommend **event-driven invalidation with a hard maximum
entry age**, explicitly documented as bounded-staleness behavior. Strict
cluster-wide read-after-DDL consistency would require additional coordination
or an authoritative database schema version check before serving a hit.
Do not advertise that stronger guarantee as part of this design.

**Confidence:** High in the server-local cache plus invalidation direction,
based on the current metadata call path and existing cache infrastructure.
Medium in the cross-database execution details: DDL commit behavior, metadata
visibility, and driver-specific cursor semantics need real-server tests
before enablement.

## 2. Current behavior and reusable components

Source observations are based on revision `789fb6e9`.

| Component | Current behavior | Consequence |
|---|---|---|
| Driver [`DatabaseMetaData`](../../ojp-jdbc-driver/src/main/java/org/openjproxy/jdbc/DatabaseMetaData.java) | `retrieveMetadataAttribute` caches returned values in a per-object `ConcurrentHashMap`, using a string made from call type, attribute, and parameters. This includes UUIDs returned by result-set-producing methods. No expiry or DDL invalidation is present in that helper. | Repeating a method on the same metadata object can reuse a cursor ID rather than obtain a fresh result set. A server-only cache cannot correct a response already retained by the driver. |
| Driver [`Connection.getMetaData()`](../../ojp-jdbc-driver/src/main/java/org/openjproxy/jdbc/Connection.java) | Creates a new metadata wrapper on each call. | Existing memoization is not a shared cache across wrappers or connections. |
| Server [`CallResourceAction`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/action/resource/CallResourceAction.java) | Resolves a connection/session and reflects chained calls such as `getMetaData().getColumns(...)`. Returned result sets are registered as session resources. | Provides the interception point, but shared cached entries must not contain those session-owned resources. |
| [`SchemaCache`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/sql/SchemaCache.java) and [`SchemaLoader`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/sql/SchemaLoader.java) | Cache a schema model used by the SQL enhancer. The loader selects tables and a subset of column attributes, converting types for Calcite. | Useful refresh-coordination precedent, but not a lossless representation of JDBC metadata responses. Do not serve JDBC metadata from this model. |
| [`QueryCacheHelper`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/cache/QueryCacheHelper.java), [`ExecuteUpdateAction`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/action/transaction/ExecuteUpdateAction.java) | Optional query-result caching has a post-update invalidation hook. | Reuse infrastructure patterns, not query-result entries, SQL rules, or the assumption that this one hook covers every execution path. |
| [ADR 008](../ADRs/adr-008-use-caffeine-for-caching.md) | Selects Caffeine for bounded local query caching. | Prefer the existing dependency for metadata storage too, with separate policy, keys, statistics, and limits. |

This proposal concerns database structure and capabilities, **not application
query results**, prepared-statement caching, or a cache of arbitrary
`information_schema` SQL. `ResultSetMetaData` and `ParameterMetaData` tied
to individual statements are outside the first implementation.

## 3. What to cache

Start with an explicit method allowlist, not every reflective call.

| Category | Examples | Proposed treatment |
|---|---|---|
| Structural result sets | `getTables`, `getColumns`, `getPrimaryKeys`, `getImportedKeys`, `getExportedKeys`, `getSchemas`, `getCatalogs` | Initial candidates, isolated by database and authorization context, invalidated on DDL. |
| Driver/database capabilities | Product/driver version, identifier quoting rules, selected `supports*` methods | Separate allowlist and lifecycle. Key by actual backend and driver identity; refresh on replacement, upgrade, or expiry. Do not assume every scalar is immutable. |
| Session-sensitive values | Read-only state, current user, role-dependent visibility, temporary objects | Bypass unless all relevant context is explicitly modeled and certified. |
| Potentially dynamic/expensive metadata | `getIndexInfo`, privilege listings, routines and vendor extensions | Defer initially. Statistics can change without DDL; approximate/unique flags and vendor semantics need dedicated policies. |

Never cache SQL exceptions as successful or empty results. Empty successful
results may be cached, but must be invalidated like positive results:
`CREATE TABLE` must clear an earlier empty `getTables` response.

### Keys and isolation

A typed key must contain:

- A server-controlled **database scope ID**, consistent across OJP nodes
  and across datasource aliases that reach the same database. Distinguish
  different databases with the same datasource name. Do not use a raw JDBC
  URL, credentials, or a local pool hash as the distributed identity.
- Backend endpoint/topology identity, catalog/database, JDBC driver identity
  and version, and a configuration generation. Never share primary metadata
  with a lagging replica simply because the datasource alias matches.
- Authenticated database principal, effective role/tenant and any certified
  metadata-visibility settings. If these cannot be determined reliably,
  bypass shared caching; never load using a privileged service account for
  less-privileged callers.
- Exact method signature/overload and typed argument values, including arrays
  by content. Preserve `null` versus empty strings, JDBC patterns (`%`, `_`
  and escape behavior), ordering, case, and flags. Do not normalize these
  with a SQL-string or `List.toString()` key.

Validate the caller's session and authorization before a hit. For changes
such as `SET ROLE`, schema/search-path changes, or temporary object creation,
update context or disable cache participation for that session. For an
initial implementation, bypass shared caching for explicit transactions,
XA branches, temporary-object/session-affine contexts, and unknown visibility
settings. This prevents transaction-local or old-snapshot metadata entering
the shared cache.

`GRANT`, `REVOKE`, role changes, and similar visibility changes also require
invalidation, even though they are not table-shape DDL. If immediate permission
revocation must be reflected, TTL is insufficient: use authoritative
authorization/version checks or disable caching for that scope.

### Values, resource ownership, and limits

Store immutable, fully materialized rows plus the complete result-set column
description needed by existing JDBC getters, preserving types, nulls, labels,
column order, row order, and vendor-added columns. Each invocation must return
a **fresh session-owned cursor and UUID** over that snapshot. Closing or
consuming one cursor must not affect another. Preserve existing
`RemoteProxyResultSet` fetching, metadata, `wasNull`, and close behavior;
verify whether a snapshot-backed server resource can satisfy the existing
session-manager contract before choosing its concrete adapter.

Use Caffeine byte-weight limits, a per-entry row/byte cap, and hard expiry
measured from the start of loading, not last access. Track in-flight
materialization and active cursor memory separately: eviction does not free
snapshots still used by readers. Oversized responses should continue through
the existing uncached path without truncation. Never cache partial results;
errors must retain normal JDBC exception behavior and resource cleanup.

Coalesce concurrent loads only for identical safe keys. Use existing pool
limits and bounded loading concurrency/timeouts; do not create an unbounded
refresh executor or eagerly scan the entire database after each DDL.

## 4. DDL detection and transaction semantics

The database remains the source of truth. **Update the cache by invalidating,
not by predicting the new metadata from SQL text.** For example:

1. Node A caches `getColumns(..., "orders", ...)`.
2. `ALTER TABLE orders ADD COLUMN tracking_code ...` executes through node B.
3. B invalidates locally and publishes the committed change.
4. A applies the event. Its next metadata call loads the database response;
   it does not manufacture a column row from the `ALTER` statement.

### Execution coverage

Introduce one shared metadata-change tracker called around actual backend
execution, not only at a particular RPC entry point.

| Execution path | Required handling |
|---|---|
| Dedicated query/update RPCs | Classify actual executed SQL, including dialects that return rows for a command. An update count of zero does not mean no DDL occurred. |
| Reflected statement calls in `CallResourceAction` | Cover `execute`, `executeUpdate`, `executeLargeUpdate`, overloads and resource reuse. |
| Prepared statements | Retain SQL classification with the server-side statement resource; later executions may supply only a UUID. Preparing SQL is not executing DDL. |
| `addBatch`, `executeBatch`, `executeLargeBatch` | Record queued classifications, but invalidate at execution. On partial failure, use update counts where reliable and invalidate conservatively for possibly executed changes. |
| Callable statements, stored procedures, scripts, dynamic SQL | Declared effects where known; otherwise treat potentially metadata-changing execution as unknown and invalidate the database scope. Do not assume a `CALL` cannot execute DDL. |
| Commit, rollback, savepoints, `setAutoCommit(true)`, XA completion and session termination | Reconcile pending changes with the actual database transaction outcome. A connection close is not evidence that DDL committed. |

Detect `CREATE`, `ALTER`, `DROP`, `RENAME`, dialect-specific forms, and
visibility changes, handling comments, quoted identifiers, multiple statements,
and procedural blocks. Reuse existing parser/classifier infrastructure where
it is correct, but certify dialect coverage. The current
[`ReadWriteSqlClassifier`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/readwrite/ReadWriteSqlClassifier.java)
only distinguishes reads from writes; it is not a DDL detector.

When dependency extraction is uncertain, invalidate the entire database scope.
Start with that conservative policy for every metadata change. Table-level
invalidation is a later optimization: renames, views, foreign keys, wildcard
and empty listings, schemas, and cross-schema dependencies make narrow eviction
easy to get wrong. Ordinary known DML need not invalidate structural metadata.

### Transaction outcomes

- **Before potentially changing execution:** mark the session dirty, invalidate
  locally, and advance its scope generation to fence older in-flight loads.
  The originating session bypasses shared caching while its state is uncertain.
- **Successful autocommit/implicit-commit DDL:** invalidate again after the
  committed change is visible, advance the local generation, and publish
  before completing the successful response when transport is available.
  Do not wait for all peers or claim they have applied it.
- **Transactional DDL:** keep pending changes with the transaction. Its own
  metadata reads use its real connection, never populate the shared cache,
  and can see its uncommitted changes according to database behavior.
  On commit, invalidate again and publish. Other sessions may have reloaded
  the old committed schema during the transaction.
- **Rollback/savepoint rollback:** discard only changes known to have rolled
  back. Conservative extra eviction is acceptable. Never restore an old
  cached snapshot as proof of the current schema.
- **Failures, timeouts, lost responses and partial batches:** the database
  may have committed some DDL already. Invalidate conservatively and publish
  a scope-wide uncertainty event when committed effects cannot be excluded.
  Reconcile again at transaction completion. Do not retry DDL to fix messaging.
- **XA:** transaction-scoped reads bypass the cache. Publish committed effects
  on confirmed commit, including recovery completion; prepare alone is not
  commit. Heuristic/unknown outcomes require scope invalidation and an
  operational signal, not a guessed schema state.

Certify these rules for each supported database/driver combination.
PostgreSQL-style transactional DDL and MySQL/Oracle-style implicit commits
cannot be implemented with one assumption about `autoCommit`. Even on a
database with transactional DDL, some commands have different rules.

## 5. Node-to-node invalidation and freshness

### Messaging dependency and contract

Use a cluster-scoped topic such as `metadata.invalidate` in the proposed
`MessagingService`. The topic and payload below are proposals, not existing
APIs or configuration. Payload fields:

| Field | Purpose |
|---|---|
| Payload version and database scope ID | Validate compatibility and route to all matching local aliases. |
| Producer node ID, boot/incarnation ID, monotonic sequence | Identify ordering within one producer lifetime and detect observed gaps. |
| Envelope message ID | Bounded deduplication and retry correlation. |
| Scope (`DATABASE`, later `SCHEMA`/`OBJECT`) and optional identifiers | Initially always invalidate the database scope; unknown scope widens eviction. |
| Cause (`DDL_COMMITTED`, `VISIBILITY_CHANGED`, `OUTCOME_UNKNOWN`, `ADMIN_REFRESH`) | Observability without distributing SQL text or credentials. |

Authenticate producers, authorize database scope, and validate payload size
and version before applying an event. In client-relay mode, protect origin
and payload integrity as part of the messaging implementation; relaying
clients are not authorities allowed to forge schema events. Reject and
surface invalid events; an authenticated but unsupported payload version
must disable caching for its affected scope rather than silently ignore a
possible change.

Consumers advance a **local scope generation** and evict entries atomically
relative to cache-hit/load publication. Duplicate or reordered invalidations
are harmless, possibly causing extra misses. Do not compare timestamps or
use a maximum sequence across different producers: there is no global order.
Keep producer sequence tracking separately from the local cache generation.

Prevent the stale-load race: a loader captures generation G, queries the
database, and publishes only if the generation is still G. Hit validation
and load publication must share an atomic fence with invalidation; a
check followed by an unguarded insertion is insufficient. A response already
being consumed is not retroactively changed or closed by invalidation.
Subsequent invocations use the new generation.

### Delivery, gaps, and recovery

The [messaging analysis](./OJP_MESSAGING_PROTOCOL_ANALYSIS.md) recommends
`FIRE_AND_FORGET` for cache invalidation. Retain that as the initial baseline
**only with the bounded-staleness contract**. `GUARANTEED` delivery can reduce
loss but does not close the commit-to-publish crash window, survive publisher
crash, or create a missing client-relay path. A publish acknowledgement is
local acceptance, not proof that all nodes invalidated.

| Condition | Cache behavior |
|---|---|
| Normal delivery | Evict immediately on each node receiving the event; reload on demand. |
| Detected sequence gap, producer reincarnation, subscription interruption or peer-set change | Flush affected scopes and bypass cached hits until subscription health and a recovery baseline are established. |
| Reconnect/rejoin or new node | Begin empty; flush again before re-enabling hits. Establish the producer/peer baseline over the messaging substrate, not from stale local entries. |
| Partition, missing relay bridge, retry expiry or publication failure | Expose degraded coherence. Known-unhealthy nodes bypass shared caching; do not silently keep serving old entries. |
| Undetected dropped event or crash after DB commit but before publish | Hard maximum age forces reload. This is the remaining stale-read window, not immediate consistency. |

Recovery needs a conservative invalidate-all exchange or equivalent
incarnation/sequence handshake. A stream being open is not proof every
producer can reach every consumer. If the messaging implementation cannot
establish that baseline, keep metadata caching disabled in clustered mode.
No new direct mesh is enabled automatically by this feature.

Maximum age bounds **cache-induced age**, not database replica lag, old
transaction snapshots, or a cursor the application already opened. Load from
the authoritative endpoint for the scope; do not refill from a replica still
behind the DDL. Do not renew entry age on a hit, message receipt, or failed
refresh, and never serve expired data as a refresh-error fallback.

If publication fails after a successful database commit, preserve the
successful JDBC result, mark coherence degraded, and emit a structured
warning/metric with bounded retry. Turning a committed DDL into an apparent
SQL failure risks applications executing it again. Other nodes that cannot
detect that failure remain subject to the hard-age bound.

### Out-of-band changes and stronger guarantees

DDL executed directly against the database, through another proxy cluster,
or inside an unobserved background job produces no OJP event. Offer an
authenticated administrative invalidate operation for migration tooling
and retain hard expiry. Database-specific DDL audit/event integration could
publish invalidations later, but catalog polling is neither universal nor
free.

If the requirement is instead "every metadata read started after a successful
DDL must see that DDL on every node," this design is insufficient. Evaluate
a database-maintained schema epoch validated on reads, or a coordinated
mutation/read barrier with membership and partition rules. Neither an ordinary
pub/sub broadcast nor RAFT leader election alone supplies that guarantee.
When no reliable authority can be checked, bypass the cache.

## 6. Driver compatibility and related caches

Correct the driver-side `DatabaseMetaData` memoization as part of the future
implementation, not as an unrelated cleanup:

- Never memoize a returned result-set UUID. Repeating `getTables` must create
  an independent cursor, including after the earlier cursor was closed.
- Keep only an explicit allowlist of genuinely stable scalar capabilities
  locally; session-sensitive and structural calls must reach the server.
  Clear retained values on backend/session identity changes.
- Keep the initial server response contract unchanged if a compatible
  snapshot-backed resource is feasible. A client-side structural cache would
  require another invalidation consumer and disconnect protocol; defer it.

Old drivers can retain stale values or cursor UUIDs without consulting the
server. Therefore, a new server cannot promise metadata freshness to those
clients. Gate the advertised guarantee on upgraded clients; document rolling
upgrade limitations. A server-side cache-disable flag cannot clear a value
already held by an old driver. Non-Java clients should retain their existing
metadata protocol and receive fresh session-owned resources too.

Let the SQL enhancer's schema model consume the same scope invalidation signal
so it cannot independently keep optimizing against a known-obsolete schema.
Its refresh must also reject stale in-flight loads. This is integration with
the event, not a reason to require the experimental enhancer or use its
lossy metadata model. Query-result caching remains a separate feature.

## 7. Optional plugin architecture and the open extension PR

### Relevant work inspected

[PR #851: Add OJP extension API and migrate SQL enhancer plugin](https://github.com/Open-J-Proxy/ojp/pull/851)
is open at the time of this analysis. The review below is based on its
head `f1780bc36820f5cf2a39130334519ad1ec057f34`, not on an assumption
that the interfaces have merged or will remain unchanged. The earlier
[request lifecycle interceptor analysis](./REQUEST_LIFECYCLE_INTERCEPTOR_ANALYSIS.md)
provides architectural context; use the current implementation PR as the
integration reference.

The PR introduces the independent `ojp-extension-api`, an optional SQL
enhancer plugin and an external example plugin. Its
[plugin developer guide](https://github.com/Open-J-Proxy/ojp/blob/f1780bc36820f5cf2a39130334519ad1ec057f34/documents/features/PLUGIN_DEVELOPER_GUIDE.md)
documents `ServiceLoader` discovery, explicit enablement, ordered execution,
API-major validation, per-datasource configuration, and startup/shutdown.
Plugins are trusted, concurrent, in-process code, not sandboxed components.
This is the right packaging model; a second plugin loader is unnecessary.

### What the proposed interfaces do and do not provide

| Interface in PR #851 | Reuse for metadata caching | Limitation requiring design work |
|---|---|---|
| [`OjpPlugin`](https://github.com/Open-J-Proxy/ojp/blob/f1780bc36820f5cf2a39130334519ad1ec057f34/ojp-extension-api/src/main/java/org/openjproxy/extension/OjpPlugin.java) | Initialize bounded storage/configuration and release plugin-owned resources during shutdown after draining. | Initialization currently supplies configuration maps, not a messaging client or metadata service. Host capabilities need an explicit API, not access to server internals. |
| `RequestInterceptor`, `RequestContext`, `SqlRequestContext` | Observe SQL on covered query/update paths; reuse datasource selection and request cancellation/deadline concepts. | Reflective metadata and statement execution are not comprehensively intercepted. Context does not expose all effective authorization/session settings or transaction state needed by cache keys. |
| [`InterceptorChain.proceed()`](https://github.com/Open-J-Proxy/ojp/blob/f1780bc36820f5cf2a39130334519ad1ec057f34/ojp-extension-api/src/main/java/org/openjproxy/extension/InterceptorChain.java) | Preserve at-most-once execution and core ownership. | Returns `void`; there is no synthetic successful response contract. A cache plugin cannot skip `proceed()` to return cached metadata. Returning without proceeding or rejecting is an error. |
| [`SqlRequestContext.schemaMetadata(...)`](https://github.com/Open-J-Proxy/ojp/blob/f1780bc36820f5cf2a39130334519ad1ec057f34/ojp-extension-api/src/main/java/org/openjproxy/extension/SqlRequestContext.java) and `SchemaDescriptor` | Offer a core-owned schema-loading precedent for SQL transformations. | Provide a reduced tables/columns model, not arbitrary JDBC metadata rows. The PR's `MetadataReader` uses a separate admitted connection and returns unavailable for XA or an existing session. It cannot represent transaction-local metadata or lossless JDBC responses. |
| `defaultSchemaIdentity()` / `requireMatchingExecutionSchema(...)` | Show how core can guard a plugin's metadata-dependent decisions against default catalog/schema and primary-endpoint mismatch. | These checks do not prove equal privileges, search paths or current metadata. They are not a cache freshness/version check. |
| `RequestCompletionListener` and [`TransactionLifecycleEvent`](https://github.com/Open-J-Proxy/ojp/blob/f1780bc36820f5cf2a39130334519ad1ec057f34/ojp-extension-api/src/main/java/org/openjproxy/extension/TransactionLifecycleEvent.java) | Useful for diagnostics and coarse conservative invalidation. | Observe terminal responses, not definitive commit state. Transaction callbacks run after the response, may be reordered across requests, omit XA branch identifiers and do not cover recovery. They cannot alone implement pre-response invalidation or pending-DDL correlation. |
| `SessionLifecycleListener`, `ResultSetLifecycleListener` | Observe logical registration/removal for plugin bookkeeping. | Result-set events expose IDs, not rows or JDBC resources; implicit closure is not observed. Session removal is not proof of rollback or physical resource closure. |

`RequestContext.datasourceId()` is currently a local opaque connection hash,
not the cross-node database scope ID required by section 3.
`datasourceName()` is a configuration selector, not sufficient identity
either. Keep that mapping core/operator controlled.

The PR's opt-in `requireSqlInterception` guard rejects reflective operations,
including metadata reads, except selected cleanup operations. Enabling it
does **not** fill the coverage gaps for this cache: it prevents the metadata
feature from being used. Preserve ordinary JDBC behavior instead of requiring
that guard as a cache prerequisite.

### Recommended boundary: optional policy plugin, mandatory core correctness

Keep the plugin independent of gRPC, pool implementations and server action
classes. It should compile against the extension API, as the example in
PR #851 does, rather than importing `ActionContext`, `SessionManager` or
`CallResourceAction`.

| OJP core / extension host owns | Optional metadata-cache plugin owns |
|---|---|
| Session validation, effective database/authorization identity, transaction state, admission, backend access, cancellation and deadlines. | Method selection within the host's supported allowlist, cache limits/expiry, immutable entries, generation fencing and cache metrics. |
| A metadata-specific lookup/load boundary on the actual JDBC metadata path; lossless API value descriptions; fresh cursor registration and lifecycle. | Lookup, bounded load coalescing and storage through a host-provided loader; an explicit uncached/bypass decision for unsupported or oversized entries. |
| Complete execution coverage and ordered change notifications at the database outcome boundary, including reflected execution, batches and transaction/XA completion. | Conservative invalidation policy and pending-change bookkeeping only where stable transaction identities and outcome semantics exist. |
| Authenticated, scoped messaging publish/subscribe and coherence-health/recovery capabilities, delivered through a stable host facade. | Producing/consuming versioned metadata invalidations and disabling hits when coherence is degraded. |

These are **proposed additions**, not interfaces already supplied by PR #851.
Define the smallest metadata-specific provider/host capability contract after
the extension PR stabilizes. It needs to distinguish cache miss/bypass from a
load failure, permit core-mediated snapshot loading and hit responses, and
provide ordered invalidation barriers before response completion. Do not
weaken the existing SQL continuation contract, simulate metadata as SQL,
or expose raw JDBC connections/observers to make a cache hit possible.

A plugin may retain its own immutable snapshots and primitive scoped IDs,
but must not retain request contexts, attribute maps or continuations after
their documented lifetime. Messaging callbacks must not access expired
request state. Off-thread work uses only explicitly provided host capabilities.
Do not open separate database pools or peer channels from the plugin.

When installed and enabled, use the PR's existing plugin ID/configuration
mechanism, for example an eventual `metadata-cache` ID; the artifact and ID
are proposals, not available packages. Validate configuration and required
capabilities at startup. If operators explicitly choose optional startup
disablement, fall back to ordinary uncached metadata with a visible diagnostic,
never a half-active cache. A runtime cache/coherence failure disables hits
and uses the normal core metadata path; an actual database metadata failure
remains an error. The PR's pre-continuation `requestFailure=continue` policy
is for side-effect-free optional interceptors, not a recovery mechanism for
a cache that has already changed state.

With the plugin absent or disabled, core must preserve normal JDBC metadata
behavior and avoid cache allocation/subscriptions. Plugin shutdown must drain
work and unregister subscriptions without closing core-owned database or
transport resources. Follow the PR's restart-based installation model rather
than introducing hot reload.

**Decision:** an optional plugin is the preferred delivery option, conditional
on the above host capabilities. A pure listener/interceptor plugin against
PR #851 as currently written cannot safely deliver the full feature.
Do not move cursor ownership or database outcome correctness into the plugin
to avoid making small, necessary changes to core.

## 8. Alternatives and tradeoffs

| Option | Benefit | Limitation / decision |
|---|---|---|
| Driver-only cache | Avoids the application-to-OJP round trip. | Duplicated across clients; invalidation, identity and cursor ownership are harder. Do not use for structural metadata initially. |
| TTL-only server cache | Simple and independent of messaging. | Every DDL can remain stale until expiry. Useful baseline, but does not satisfy event-driven cluster invalidation. |
| Local cache plus OJP messaging | Avoids repeated DB catalog work without external infrastructure. | Recommended, conditional on explicit freshness limits and recovery support. Application-to-OJP RPC/fetch costs remain. |
| Optional cache plugin over PR #851 plus narrow host extensions | Reuses plugin lifecycle/configuration and keeps optional cache policy out of core. | Preferred packaging. Current hooks lack metadata-hit responses and complete outcome coverage; not a drop-in plugin today. |
| Eager full-schema refresh after DDL | Warm future reads. | DDL storms cause database load; schema models can lose JDBC details. Prefer lazy reload and optional bounded prewarming later. |
| Distributed shared cache | One stored copy and centralized eviction. | Adds infrastructure, network dependency and a new authorization boundary; commit/publish atomicity still unsolved. Not needed initially. |
| Authoritative version validation | Can support stronger freshness if integrated correctly. | Adds read-path work and database-specific migration/DDL integration; evaluate only if strict consistency is required. |

## 9. Proposed rollout and validation gates

1. **Baseline and driver correctness:** measure repeated metadata reads and
   fix unsafe local cursor/scalar memoization with focused regressions.
   Record current database metadata calls, RPC/fetch count, payload bytes,
   latency, allocation and database catalog load.
2. **Plugin and messaging prerequisites:** align with PR #851 once its API
   stabilizes; define the metadata provider, scoped host capabilities and
   ordered outcome hooks from section 7. Implement the linked messaging protocol, authenticated
   scope routing, subscription health, incarnation/gap handling and recovery
   baseline. Exercise both client-relay and opt-in mesh; no metadata feature
   should silently turn the latter on.
3. **Server-local plugin implementation:** reuse plugin discovery, lifecycle
   and datasource configuration. Add the method allowlist, typed keys,
   lossless snapshots, bounded memory/concurrency, hard age, transaction
   bypass and generation fencing. Keep disabled by default initially.
4. **DDL integration:** cover every execution/completion path above, implement
   conservative scope invalidation, and wire peer events and enhancer refresh.
   Clustered enablement is blocked until steps 2 and 4 are complete.
5. **Certification and opt-in rollout:** enable only certified database,
   driver and client combinations. Document the maximum-age setting,
   database-scope mapping, memory limits, bypass rules, administrative refresh,
   and coherence-health behavior as implementation-owned configuration.

Required real-server scenarios:

| Area | Acceptance evidence |
|---|---|
| Repeated reads | Identical calls from separate metadata wrappers and compatible sessions reuse one completed snapshot; concurrent same-key misses coalesce. Each call still has an independent cursor. |
| JDBC fidelity | Compare cached and uncached rows, order, column descriptions, nulls, typed getters, wildcard/escape behavior, empty results and vendor columns. Closing/fetching one cursor must not affect another. |
| DDL and visibility | Create/alter/drop/rename objects, change constraints/views, create after an empty result, and grant/revoke visibility. Repeat on the same metadata wrapper and from another node. |
| Execution coverage | Exercise plain/prepared/callable execution, UUID reuse, overloads, large updates, batches and partial failures. `addBatch` alone must not publish a committed change. |
| Transactions | Verify own uncommitted metadata, rollback, savepoints, implicit commits, autocommit transitions, XA commit/rollback/recovery and uncertain outcomes per database. |
| Concurrency | Pause an old load, execute and invalidate DDL, then resume it. It must not publish into the new generation. Test hit/invalidation races and DDL bursts. |
| Distribution | Inject duplicate, reordered, dropped and incompatible events; restart publisher after commit before publish; partition/rejoin peers; remove all client-relay bridges. Verify bypass, hard expiry and recovery flushing. |
| Isolation | Separate users/roles/tenants, same-named datasources for different DBs, aliases for the same DB, temporary tables, endpoint replacement and replica lag. No cross-context cache hits. |
| Resource/error handling | Oversized results, cancellation, loader errors, exhausted memory limits and DB outages preserve errors and cleanup, never truncate or return stale/empty success fallbacks. |
| Compatibility | Upgraded and old JDBC clients plus representative non-Java clients; distinguish protocol compatibility from the freshness guarantee. |
| Plugin integration | Independently compile/package against the extension API; test absent/disabled/enabled states, datasource overrides, incompatible API versions, startup/shutdown cleanup and coherence failure. Prove metadata hits use the supported provider boundary, not a skipped SQL continuation. |
| Out-of-band DDL | Show no automatic immediate guarantee; verify administrative invalidation and expiry without resetting age on access. |

Use a reproducible metadata-heavy workload, not ordinary query throughput.
Compare cache-off, cold-cache and warm-cache runs with identical connection
settings, result consumption, schema size and network conditions. Proposed
initial performance gates, subject to baseline confirmation: at least 90%
fewer backend metadata loads for repeated allowlisted calls, at least 30%
lower warm p95 metadata latency, and no more than 10% cold-path latency
overhead. These are targets, not measured claims.

Measure event-to-eviction latency separately from hit rate, and prove that
undetected-loss tests never serve an entry beyond the configured hard age.
Track hit/miss/bypass reasons, bytes including active cursors, load failures,
evictions, invalidation counts/lag, detected gaps and coherence-degraded
duration. Keep labels low-cardinality; never attach SQL, credentials or raw
metadata rows to telemetry.

## 10. Decisions required before implementation

- What maximum metadata age is acceptable, and does any deployment require
  strict cross-node read-after-DDL instead of bounded staleness?
- How will operators assign stable database scope IDs across aliases and
  nodes, and certify effective role/tenant visibility?
- Which databases, metadata methods and minimum client versions are included
  in the first opt-in release?
- Which minimal host/API additions will be agreed with PR #851 for metadata
  responses, complete outcome tracking and scoped messaging integration?
- What recovery baseline will the messaging implementation expose, particularly
  when the default client-relay topology has no bridging clients?
- Which migration/admin integration will invalidate out-of-band DDL, and what
  per-node memory/load budgets are acceptable?

Until those choices and the plugin/messaging prerequisites are resolved, this remains
an analysis, not a claim that OJP already provides a coherent metadata cache.
