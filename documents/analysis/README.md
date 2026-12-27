# OJP Analysis Documents Index

This directory contains technical analysis documents for various OJP features and decisions.

### Docker image variants

[DOCKER_IMAGE_VARIANTS_ANALYSIS.md](./DOCKER_IMAGE_VARIANTS_ANALYSIS.md)
describes the optimized Slim and extensible Full runtimes, release gates, measurements and Helm proposal.

## Latest Analysis (December 2026)

### Post-quantum TLS

[POST_QUANTUM_TLS_ANALYSIS.md](./POST_QUANTUM_TLS_ANALYSIS.md) evaluates
hybrid TLS for the OJP server and multi-language clients, including provider
constraints, compatibility and strict-mode rollout, and verification gates.

### Python Client Distribution

[PYTHON_CLIENT_DISTRIBUTION_ANALYSIS.md](./PYTHON_CLIENT_DISTRIBUTION_ANALYSIS.md)
covers how to build, check, and publish the Python DB-API client on PyPI.

### Multinode XA Limitations

**Question:** How can OJP handle `isSameRM` for XA sessions on different servers, and finish prepared branches after the owning server is lost?

**Quick Answer:** Keep the current behavior: validate S1, return `false` when S2 is absent from the local session map, validate a locally found S2, then delegate to native `isSameRM`. A missing S2 is not proof of remote ownership. RM identity, live branch ownership and prepared-branch recovery are separate problems.

**Documents:**
- [MULTINODE_XA_LIMITATIONS_ANALYSIS.md](./MULTINODE_XA_LIMITATIONS_ANALYSIS.md) - Current behavior, hash-comparison gaps and owner-loss recovery
- [MULTINODE_XA_RAFT_ANALYSIS.md](./MULTINODE_XA_RAFT_ANALYSIS.md) - Separate future analysis of RAFT-coordinated branch ownership

**Key Takeaway:** The two-server H2/PostgreSQL integration test verifies separate XA branches and two-phase completion, but not transaction-manager interoperability or owner-loss recovery. RAFT can coordinate metadata; it cannot move a live JDBC connection or by itself fence an old owner.

---

## Previous Latest Analysis (November 2026)

### Transaction Multiplexing and JDBC Request Boundaries

**Question:** Could OJP share physical connections between transactions like PgBouncer, and could JDBC `beginRequest()` / `endRequest()` improve safe reuse?

**Quick Answer:** Add an opt-in, non-XA transaction mode that separates logical sessions from physical leases, preserves dependent resources and logical settings, and releases admission capacity with the lease. JDBC request boundaries are optional driver-specific enhancements, not portable transaction detection or session reset.

**Documents:**
- [TRANSACTION_MULTIPLEXING_ANALYSIS_SUMMARY.md](./TRANSACTION_MULTIPLEXING_ANALYSIS_SUMMARY.md) - Decision summary, compatibility constraints, and implementation gates
- [TRANSACTION_MULTIPLEXING_ANALYSIS.md](./TRANSACTION_MULTIPLEXING_ANALYSIS.md) - Current source lifecycle, PgBouncer comparison, lease design, driver/pool evidence, risks, and real-server experiments

**Key Takeaway:** Safe multiplexing requires transaction/resource ownership and certified cleanup; calling begin/end alone does not implement it.

---

### SQL Injection Protection

**Question:** What would be required to add SQL injection defense in depth
to OJP Server without breaking JDBC behavior?

**Quick Answer:** Preserve application parameterization and add an optional
server-owned SQL policy boundary, starting with observation and approved
templates for selected workloads. Cover query-cache hits, reflected resource
calls, batches, callable statements, LOB preparation, and statement reuse.

**Document:** [SQL_INJECTION_PROTECTION_ANALYSIS.md](./SQL_INJECTION_PROTECTION_ANALYSIS.md)
- Source-backed execution inventory, policy/parser alternatives, identity and privacy requirements
- Phased work packages, compatibility/performance gates, and acceptance tests
- Analysis only; no runtime protection is introduced

---

### Connection.abort() Implementation Possibilities

**Question:** What does `Connection.abort(Executor)` do today, how could OJP
implement it, and what useful features could it enable?

**Quick Answer:** It currently throws `SQLFeatureNotSupportedException`.
Prefer a dedicated, scoped abort RPC with concurrent lifecycle fencing,
backend JDBC abort, and pool-aware physical retirement; asynchronous close
or gRPC cancellation alone is not enough. Treat XA recovery separately.

**Documents:**
- [CONNECTION_ABORT_ANALYSIS_SUMMARY.md](./CONNECTION_ABORT_ANALYSIS_SUMMARY.md) - Decision summary, option comparison, and creative use cases
- [CONNECTION_ABORT_IMPLEMENTATION_ANALYSIS.md](./CONNECTION_ABORT_IMPLEMENTATION_ANALYSIS.md) - Source evidence, JDBC semantics, eight approaches with pros/cons, races, XA, compatibility, and proposed acceptance tests

**Key Takeaway:** Abort must stop only the logical connection's owned resources,
without recycling damaged connections, closing shared channels, resurrecting
late sessions, or losing prepared XA recovery state. This is analysis only.

---

## Previous Latest Analysis (October 2026)

### 🆕 ODBC Driver Distribution

**Question:** How should the OJP ODBC driver be delivered so users do not need to clone and compile it, and what differs between Windows, Linux, and macOS?

**Quick Answer:** The driver is already a shared library. Make it self-contained (static dependencies, only `SQL*` symbols exported), publish per-OS/per-architecture archives on GitHub Releases, then add native installers (MSI, deb/rpm, Homebrew) that register the driver with each platform's ODBC Driver Manager.

**Document:**
- [ODBC_DRIVER_DISTRIBUTION_ANALYSIS.md](./ODBC_DRIVER_DISTRIBUTION_ANALYSIS.md)
  - Current build and release gaps
  - How ODBC drivers are delivered on Windows, Linux, and macOS
  - Phased recommendation, concerns, and open questions

**Key Takeaway:** The work is distribution, not a new artefact type: self-contained binaries first, installers and DSN/Unicode support later.

---

## Previous Latest Analysis (September 2026)

### 🆕 Database Total Connection Budget Control

**Question:** How can OJP Server enforce a hard total connection budget for one real database, even when multiple pools are created against that same database, without adding more hot-path queues or semaphores?

**Quick Answer:** Add a server-side database budget controller that groups multiple pools under one database budget key, allocates weighted pool caps from one total connection budget, and rebalances pool sizes in the background. Start with priority by database username; treat client-name priority as a later classification feature.

**Document:**
- [DATABASE_TOTAL_CONNECTION_BUDGET_ANALYSIS.md](./DATABASE_TOTAL_CONNECTION_BUDGET_ANALYSIS.md)
  - Current OJP behavior and the gap in per-database protection
  - Why pool-budget control is a better fit than another hot-path gate
  - Username vs client-name priority tradeoffs
  - Cluster-wide concerns, open questions, and recommended phasing

**Key Takeaway:** The safest low-overhead direction is to enforce a per-database total by controlling pool maxima and background rebalancing, not by adding another request-time blocking layer.

---

### Database as an OJP Node Messaging Channel

**Question:** Can OJP nodes exchange messages through a shared relational database?

**Quick Answer:** An opt-in database transport could store a message and a
separate delivery per recipient, allowing nodes to communicate without
connected application clients or direct node-to-node connections. It adds
database load and a shared dependency, and needs explicit delivery,
membership, expiry, security, and recovery rules. The baseline polls; some
databases offer push notifications or blocking queue receives. PostgreSQL
notifications could wake consumers while durable rows retain deliveries.

**Document:** [OJP_DATABASE_MESSAGING_ANALYSIS.md](./OJP_DATABASE_MESSAGING_ANALYSIS.md)

---

### 🆕 Generic OJP Messaging Protocol (server-to-server and server-to-client)

**Question:** How should OJP servers exchange messages with each other (e.g.
RAFT leader election, cache-invalidation broadcasts) and notify connected
JDBC clients (e.g. server restarting), reusing the existing
`ojp-jdbc-driver` for transport wherever possible, and — by default — without
any new connection between OJP servers?

**Quick Answer:** Add a generic `MessagingService` gRPC contract (`Publish`,
`Subscribe`, `Ack`; topic + opaque payload + delivery mode), consumed by
every participant through the existing JDBC driver's connection/session/
failover machinery. One topology setting governs every message type
(consensus included) — a default, always-on **client-relay** mode that adds
no new connections at all, or an opt-in **direct mesh** mode
(`ojp.server.mesh.enabled`) for deployments that genuinely need a link
independent of client presence (e.g. serverless), built by reusing the
driver's client-side gRPC plumbing rather than a bespoke protocol.

**Documents:**
- **Executive Summary**: [OJP_MESSAGING_PROTOCOL_SUMMARY.md](./OJP_MESSAGING_PROTOCOL_SUMMARY.md)
  - Recommended protocol shape and delivery modes
  - Options considered with verdicts
  - Biggest open concerns and questions
- **Full Analysis**: [OJP_MESSAGING_PROTOCOL_ANALYSIS.md](./OJP_MESSAGING_PROTOCOL_ANALYSIS.md)
  - Detailed envelope/proto sketch, delivery-mode comparison table
  - Server-to-server and server-to-client topology
  - Mapping to RAFT / cache invalidation / restart-notice use cases
  - Concerns, open questions, and suggested phasing
- **Related Analysis**: [OJP_CONSENSUS_ALGORITHM_ANALYSIS.md](./OJP_CONSENSUS_ALGORITHM_ANALYSIS.md)
  - RAFT vs. Byzantine-fault-tolerant alternatives (PBFT, HotStuff, Tendermint,
    BFT-SMaRt) for the leader-election use case
  - How consensus runs over each topology: direct mesh when mesh is ON,
    encrypted client-relay when mesh is OFF (the approach for that case,
    not a fallback)
  - Pros/cons, recommendation, and open questions — RAFT is a running example
    in the messaging protocol documents above, not a committed decision

**Key Takeaway:** OJP servers become driver-backed clients of each other
(and of connected application clients, via a client-initiated subscribe
stream) by default, with an opt-in direct mesh for deployments where client
connectivity can't be relied upon — both built on the driver's existing
resiliency features rather than a new bespoke transport. One switch decides
the topology for every message type, consensus included.

---

## Previous Latest Analysis (May 2026)

### 🆕 Prepared Statement Cache Server Settings Design

**Question:** How should OJP expose default-enabled prepared statement caching using standard OJP server properties and runtime datasource translation?

**Quick Answer:** Add canonical `ojp.connection.pool.statementCache.*` and `ojp.xa.connection.pool.statementCache.*` settings (default enabled), then translate to driver-specific datasource properties during pool creation.

**Documents:**
- **Executive Summary**: [PREPARED_STATEMENT_CACHE_SETTINGS_SUMMARY.md](./PREPARED_STATEMENT_CACHE_SETTINGS_SUMMARY.md)
  - Proposed canonical property keys
  - Default values and precedence
  - Runtime translation model by database
  
- **Full Analysis**: [PREPARED_STATEMENT_CACHE_SETTINGS_ANALYSIS.md](./PREPARED_STATEMENT_CACHE_SETTINGS_ANALYSIS.md)
  - Detailed property model (global server settings only)
  - Canonical-to-driver translation matrix
  - Scope/units clarification for each setting
  - Validation, observability, risk assessment
  - Future implementation outline (design-only report)

**Key Takeaway:** Keep user configuration database-agnostic in OJP notation and centralize DB-specific behavior in a server-side translation layer applied at datasource creation time.

---

## Previous Latest Analysis (January 2026)

### 🆕 Agroal Connection Pool Evaluation

**Question:** Should OJP replace Apache Commons Pool 2 with Agroal for XA connection pooling?

**Quick Answer:** NO - Enhance existing implementation instead.

**Documents:**
- **Executive Summary**: [AGROAL_EVALUATION_SUMMARY.md](./AGROAL_EVALUATION_SUMMARY.md) - 5 min read
  - Quick decision reference
  - Key findings and recommendation
  - Action items
  
- **Full Analysis**: [AGROAL_VS_COMMONS_POOL2_XA_ANALYSIS.md](./AGROAL_VS_COMMONS_POOL2_XA_ANALYSIS.md) - 30 min read
  - Comprehensive technical analysis (25+ feature comparisons)
  - Architecture compatibility analysis
  - Migration challenges and risks (7 challenges, 8 risk factors)
  - Alternative approaches (4 detailed options)
  - Implementation plan for enhancement approach

**Key Takeaway:** Agroal is excellent for standalone JDBC pools, but OJP's architecture (pooling XABackendSession wrappers, not raw XAConnections) makes it incompatible. The recommended approach is to enhance Commons Pool 2 with leak detection and monitoring features - same benefits, 80% less effort and risk.

---

## Other Analysis Documents

### JDBC Request Boundaries

- [REQUEST_BOUNDARY_METHODS_ANALYSIS.md](./REQUEST_BOUNDARY_METHODS_ANALYSIS.md) - Current `beginRequest()` / `endRequest()` no-op behavior, implementation strategies, creative use cases with pros and cons, and compatibility and evaluation requirements

### Request Lifecycle Extensibility

- [REQUEST_LIFECYCLE_INTERCEPTOR_ANALYSIS.md](./REQUEST_LIFECYCLE_INTERCEPTOR_ANALYSIS.md) - Analysis of a Servlet Filter-inspired, ServiceLoader-based API for request lifecycle extensions, including alternatives, design considerations, risks, and open questions

### XA Pool Architecture

- [xa-pool-spi/](./xa-pool-spi/) - XA Connection Pool SPI design
  - API Reference
  - Configuration Guide
  - Database XA Pool Libraries Comparison
  - Implementation Guide
  - Oracle UCP Integration Analysis
  - XA Pool Provider SPI Migration Analysis
  - XA Transaction Flow Diagrams

### Transaction Isolation

- [TRANSACTION_ISOLATION_ANALYSIS_SUMMARY.md](./TRANSACTION_ISOLATION_ANALYSIS_SUMMARY.md) - Summary of transaction isolation analysis
- [TRANSACTION_ISOLATION_HANDLING.md](./TRANSACTION_ISOLATION_HANDLING.md) - Detailed transaction isolation handling

### Pool Management

- [POOL_DISABLE_FINAL_SUMMARY.md](./POOL_DISABLE_FINAL_SUMMARY.md) - Analysis of pool disable functionality
- [ALWAYS_ON_ADMISSION_CONTROL_SEMAPHORE_ANALYSIS.md](./ALWAYS_ON_ADMISSION_CONTROL_SEMAPHORE_ANALYSIS.md) - Always-on semaphore admission control rationale and implementation notes
- [ADMISSION_CONTROL_BACKPRESSURE_SUMMARY.md](./ADMISSION_CONTROL_BACKPRESSURE_SUMMARY.md) - Short summary of the current request admission, timeout, and backpressure model
- [PREPARED_STATEMENT_CACHE_SETTINGS_SUMMARY.md](./PREPARED_STATEMENT_CACHE_SETTINGS_SUMMARY.md) - Prepared statement cache settings design (summary)
- [PREPARED_STATEMENT_CACHE_SETTINGS_ANALYSIS.md](./PREPARED_STATEMENT_CACHE_SETTINGS_ANALYSIS.md) - Prepared statement cache settings design (detailed)

### Driver Architecture

- [DRIVER_EXTERNALIZATION_IMPLEMENTATION_SUMMARY.md](./DRIVER_EXTERNALIZATION_IMPLEMENTATION_SUMMARY.md) - Driver externalization implementation
- [POSTGRESQL_ARRAY_IMPLEMENTATION_ANALYSIS.md](./POSTGRESQL_ARRAY_IMPLEMENTATION_ANALYSIS.md) - PostgreSQL-focused analysis for implementing `java.sql.Array` in OJP with extensibility notes for other databases

---

## How to Use These Documents

### For Stakeholders / Decision Makers
Start with executive summaries:
1. Read **AGROAL_EVALUATION_SUMMARY.md** for latest recommendation
2. Review other `*_SUMMARY.md` files for quick context

### For Developers
Dive into full analyses:
1. Read **AGROAL_VS_COMMONS_POOL2_XA_ANALYSIS.md** for technical details
2. Explore [xa-pool-spi/](./xa-pool-spi/) for architecture documentation

### For Reviewers
Both summaries and detailed analyses are available:
1. Summaries for quick approval decisions
2. Full analyses for technical review

---

## Document Status Legend

- 🆕 **Latest** - Recently completed analysis
- ✅ **Approved** - Decision made and implemented
- 📋 **Draft** - Under review
- 📚 **Reference** - Background/architecture documentation

---

## Contributing

When adding new analysis documents:
1. Create both a summary (< 10 pages) and full analysis (detailed)
2. Use consistent markdown formatting
3. Include tables for feature comparisons
4. Add risk assessments where applicable
5. Update this index

---

**Last Updated:** 2026-11-11
**Maintained By:** OJP Core Team
