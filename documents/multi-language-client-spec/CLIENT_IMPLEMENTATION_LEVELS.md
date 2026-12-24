# OJP Client Implementation Levels

> **Status:** Draft
> **Purpose:** Define a common maturity scale (max 10 levels) for OJP clients and show integration coverage targets by database in the Java reference client.
> **Companions:** [`CLIENT_SPEC.md`](CLIENT_SPEC.md), [`CLIENT_SPEC_AI.md`](CLIENT_SPEC_AI.md)
> **Protocol source:** `ojp-grpc-contract/proto/StatementService.proto`, `echo.proto`

---

## 1) Level Model (L1–L10)

Each level includes all lower levels.

| Level | Name | Capability boundary |
|---|---|---|
| **L1** | Basic Connectivity + CRUD | `connect`, `executeQuery`, `executeUpdate`, `terminateSession`; simple scalar types; basic row/result verification. |
| **L2** | Typed Parameters + Statements | Broad `ParameterTypeProto` coverage; PreparedStatement and Statement variants; generated keys; basic metadata; DML result sets where the database supports `RETURNING`, `OUTPUT`, or data-change-table syntax. |
| **L3** | Result-Set Protocol | Server-streaming query handling, pagination (`fetchNextRows`), cursor/resource lifecycle through `callResource`. |
| **L4** | Local Transaction Semantics | `startTransaction`, `commitTransaction`, `rollbackTransaction`, savepoints (`RES_SAVEPOINT`), transaction isolation behavior. |
| **L5** | LOB + Stream Semantics | `createLob` / `readLob`; BLOB/CLOB and stream-based round trips; hydratable LOB references. |
| **L6** | Session Affinity + Routing Safety | Correct sticky routing via `sessionUUID`/`targetServer`; no silent reroute for sticky sessions; affinity failure paths covered. |
| **L7** | Multinode Operations | Load balancing (least-connections and round-robin), health checks, cluster health propagation, `connHash` cache + reconnect behavior. |
| **L8** | Resilience + Recovery Operations | Stateless failover retry, unhealthy/healthy transitions, recovered-node reuse and redistribution, pool-exhaustion safety. |
| **L9** | XA Transactions | XA RPC lifecycle (`xaStart`...`xaIsSameRM` as implemented), XA stickiness/error behavior, XA data source integration. |
| **L10** | Full Operational + mTLS Conformance | Combines L1–L9 behavior under multinode scenarios, including recovery paths, and validates mutual TLS authentication between client and server. Every L10 XA test must itself use an OJP multinode URL containing at least two OJP server endpoints; separate single-node XA and multinode non-XA tests do not satisfy this requirement. |

---

## 2) RPC/Operation Mapping by Level

| Level | Proto / operational focus |
|---|---|
| **L1** | `connect`, `executeQuery`, `executeUpdate`, `terminateSession` |
| **L2** | `ParameterTypeProto`, statement variants, metadata-oriented `callResource` usage, and result-producing DML through `executeUpdate` plus result-set fetch/close operations |
| **L3** | `executeQuery` stream, `fetchNextRows`, cursor-oriented `callResource` |
| **L4** | `startTransaction`, `commitTransaction`, `rollbackTransaction`, savepoint calls via `callResource` |
| **L5** | `createLob` (client-streaming), `readLob` (server-streaming), LOB parameter flow |
| **L6** | `SessionInfo.sessionUUID`, `SessionInfo.targetServer` enforcement |
| **L7** | Endpoint selection, `clusterHealth` propagation, health-probe behavior, `NOT_FOUND` reconnect path |
| **L8** | Failover/recovery flow, redistribution behavior, admission/pool exhaustion safeguards |
| **L9** | `xaStart`, `xaEnd`, `xaPrepare`, `xaCommit`, `xaRollback`, `xaRecover`, `xaForget`, `xaSetTransactionTimeout`, `xaGetTransactionTimeout`, `xaIsSameRM` |
| **L10** | Combined L1–L9 multinode validation plus mutual TLS (mTLS); XA tests must themselves use OJP multinode URLs containing at least two OJP server endpoints |

---

## 3) Coverage Targets by Database (Java Reference)

These targets reflect the integration suites and CI gates in `ojp-jdbc-driver`. The mTLS tests exercise JDBC and XA operations against two servers, while failure and recovery are also covered by separate multinode tests. Those tests alone do not establish that all combined L10 failure scenarios run over mTLS; certification requires passing the criteria in section 7.

| Database | Target level | Evidence highlights |
|---|---:|---|
| **H2** | **L9** | CRUD, type coverage, transaction/savepoint, session affinity, and XA lifecycle/recovery (`H2*` integration suites + multinode client tests). |
| **PostgreSQL** | **L10** | Full non-XA + XA, session-affinity, operational, and multinode coverage, plus `MtlsIntegrationTest` against two OJP servers requiring client certificates. The test verifies trusted-client success and rejection of missing or untrusted certificates. |
| **MySQL** | **L10** | CRUD/types/session-affinity, `MySQLMariaDBXAIntegrationTest`, multinode tests, and `MtlsIntegrationTest`. |
| **MariaDB** | **L10** | Shared MySQL/MariaDB CRUD and XA suites, multinode tests, and `MtlsIntegrationTest`. |
| **Oracle** | **L10** | CRUD/types/LOB/transaction suites, `OracleXAIntegrationTest`, multinode tests, and `MtlsIntegrationTest`. |
| **SQL Server** | **L10** | Metadata/result-set/LOB/session-affinity suites, `SQLServerXAIntegrationTest`, multinode tests, and `MtlsIntegrationTest`. |
| **DB2** | **L10** | DB2 CRUD/types/metadata/LOB/transaction/session-affinity and XA suites, plus DB2-specific two-server stateless failover/recovery, sticky-session failure without rerouting, and mTLS acceptance/rejection coverage. |
| **CockroachDB** | **L8** | CRUD/types/LOB/transaction and large result-set coverage; CockroachDB does not support XA. |

The JDBC mTLS CI jobs run `MtlsIntegrationTest` with two OJP servers for PostgreSQL, MySQL, MariaDB, Oracle, and SQL Server. The DB2 job runs its own DB2 XA, session-affinity, multinode failover/recovery, and mTLS suites against two DB2-connected OJP servers.

The H2 Java reference client's L9 XA lifecycle suite is explicitly run in the
main CI workflow with `H2XAIntegrationTest`.

### Non-Java client implementation targets

These entries describe the levels targeted by the language client modules; they do not increase the Java reference-client levels above.

| Client | Database | Target level | Evidence |
|---|---|---:|---|
| C++ ODBC (`ojp-client-cpp-odbc`) | H2 | **L9** | H2 L1-L9 integration suites passed, including XA lifecycle and resource-manager integration. |
| C++ ODBC (`ojp-client-cpp-odbc`) | PostgreSQL | **L10** | PostgreSQL combined multinode/XA suite runs against two mTLS servers and checks trusted, missing and untrusted client certificates. |
| C++ ODBC (`ojp-client-cpp-odbc`) | SQL Server | **L10** | SQL Server combined multinode/XA suite runs against two mTLS servers and checks trusted, missing and untrusted client certificates. |
| C++ ODBC (`ojp-client-cpp-odbc`) | MariaDB / MySQL | **L10** | Shared MariaDB combined multinode/XA suite runs every database CSV row against two mTLS servers, including certificate rejection checks. |
| C++ ODBC (`ojp-client-cpp-odbc`) | Oracle | **L10** | Oracle cumulative L1-L10 integration coverage, including XA and two-server mTLS. |
| C++ ODBC (`ojp-client-cpp-odbc`) | DB2 | **L10** | DB2 cumulative L1-L10 integration coverage, including XA and two-server mTLS. |
| C++ ODBC (`ojp-client-cpp-odbc`) | CockroachDB | **L8** | CockroachDB L1-L8 coverage; XA is not supported. |
| Node.js (`ojp-node-driver`) | H2 | **L9** | H2 L1-L9 integration suites include XA lifecycle and resource-manager integration. |
| Node.js (`ojp-node-driver`) | PostgreSQL | **L10** | Combined multinode/XA and recovery scenarios over mTLS, including trusted, missing and untrusted client certificates. |
| Node.js (`ojp-node-driver`) | SQL Server | **L10** | Combined multinode/XA and recovery scenarios over mTLS, including trusted, missing and untrusted client certificates. |
| Node.js (`ojp-node-driver`) | MariaDB / MySQL | **L10** | Combined multinode/XA and recovery scenarios over mTLS, including trusted, missing and untrusted client certificates. |
| Node.js (`ojp-node-driver`) | Oracle | **L10** | Oracle cumulative L1-L10 coverage, including XA and two-server mTLS. |
| Node.js (`ojp-node-driver`) | DB2 | **L10** | DB2 cumulative L1-L10 coverage, including XA and two-server mTLS. |
| Node.js (`ojp-node-driver`) | CockroachDB | **L8** | CockroachDB L1-L8 coverage; XA is not supported. |
| Go (`ojp-client-go-database-sql`) | H2 | **L3** | L1-L3 are covered by `client/h2_l1_integration_test.go`, `client/h2_l2_integration_test.go`, `client/h2_l3_integration_test.go`, and `client/h2_l3_fetch_integration_test.go`. |
| Dart (`ojp-client-dart-drift`) | H2 | **L1** | `test/h2_l1_integration_test.dart` exercises the real-server CRUD and lifecycle path. |
| .NET ADO.NET (`ojp-client-dotnet-ado-net`) | H2 | **L1** | `tests/Ojp.Client.IntegrationTests/H2L1IntegrationTests.cs` exercises the real-server CRUD/lifecycle path using `TestData/h2_l1_connection.csv`. |
| PHP PDO-compatible (`ojp-client-php-pdo`) | H2 | **L1** | `tests/h2_l1_integration.php` exercises the real-server CRUD and lifecycle path. |
| Python DB-API (`ojp-client-python-dbapi`) | H2 | **L9** | `tests/test_h2.py` and `tests/test_database.py` cover cumulative L1-L9 behavior, including XA. |
| Python DB-API (`ojp-client-python-dbapi`) | PostgreSQL | **L10** | Cumulative L1-L9 database coverage plus two-server mTLS L10. |
| Python DB-API (`ojp-client-python-dbapi`) | MySQL / MariaDB | **L10** | Cumulative L1-L9 database coverage plus two-server mTLS L10. |
| Python DB-API (`ojp-client-python-dbapi`) | Oracle | **L10** | Cumulative L1-L9 database coverage plus two-server mTLS L10. |
| Python DB-API (`ojp-client-python-dbapi`) | SQL Server | **L10** | Cumulative L1-L9 database coverage plus two-server mTLS L10. |
| Python DB-API (`ojp-client-python-dbapi`) | DB2 | **L10** | Cumulative L1-L9 database coverage plus two-server mTLS L10. |
| Python DB-API (`ojp-client-python-dbapi`) | CockroachDB | **L8** | Cumulative L1-L8 coverage; XA is not supported. |
| Ruby DBI (`ojp-client-ruby-dbi`) | H2 | **L1** | `test/integration/h2_l1_test.rb` exercises the real-server CRUD and lifecycle path. |

### Important interpretation note

- **Operational levels (L7/L8/L10)** are validated primarily in protocol-level multinode test suites under `org/openjproxy/grpc/client`.
- Those tests validate client behavior independent of SQL dialect, while database-specific suites validate SQL/type/driver behavior.
- For this reason, operational capability may be considered “platform-proven” even when a specific database does not have a dedicated multinode test class.

## 4) Non-Java Client Test-Proven Coverage

These levels are based on each language client's own integration tests and are independent of the Java reference-client matrix above.

| Client | Database | Highest achieved level | Evidence |
|---|---|---:|---|
| **C++ ODBC** | H2 | **L9** | L1-L9 real-server integration suites passed, including XA lifecycle and recovery in `ojp-client-cpp-odbc/tests/h2_l9_integration_test.cpp`. |
| **C++ ODBC** | SQL Server | **L10** | `cpp-odbc-sqlserver-test` runs L1-L10 with required mTLS on both servers, including `sqlserver_l10_integration_test.cpp`. |
| **C++ ODBC** | PostgreSQL | **L10** | `cpp-odbc-postgres-test` runs L1-L10 with required mTLS on both servers, including `postgresql_l10_integration_test.cpp`. |
| **C++ ODBC** | MariaDB / MySQL | **L10** | `cpp-odbc-mariadb-test` runs L1-L10 for both database CSV rows with required mTLS on both servers, including `mariadb_l10_integration_test.cpp`. |
| **C++ ODBC** | Oracle | **L10** | Oracle L1-L10 integration suites, including XA and mTLS coverage. |
| **C++ ODBC** | DB2 | **L10** | DB2 L1-L10 integration suites, including XA and mTLS coverage. |
| **C++ ODBC** | CockroachDB | **L8** | CockroachDB L1-L8 coverage; XA is not supported. |
| **Node.js** | H2 | **L9** | `ojp-node-driver/test/integration.h2.l1.test.ts` through `integration.h2.l9.test.ts` cover cumulative CRUD through XA. |
| **Node.js** | PostgreSQL | **L10** | PostgreSQL L1-L9 suites plus `integration.postgres.l10.test.ts` cover combined SQL/XA behavior and mTLS. |
| **Node.js** | SQL Server | **L10** | `ojp-node-driver/test/integration.sqlServerL10.test.ts` combines SQL and XA outcomes, stateless failover/recovery, sticky-session and XA affinity failures over two mTLS endpoints, and missing/untrusted certificate rejection. Existing SQL Server suites provide the full L1-L9 cumulative coverage. |
| **Node.js** | MariaDB | **L10** | `ojp-node-driver/test/mysqlMariaDbL10Suite.ts` and `integration.mariadb.l10.test.ts` cover cumulative SQL/XA behavior and mTLS. |
| **Node.js** | MySQL | **L10** | `ojp-node-driver/test/mysqlMariaDbL10Suite.ts` and `integration.mysql.l10.test.ts` cover cumulative SQL/XA behavior and mTLS. |
| **Node.js** | Oracle | **L10** | Oracle L1-L9 suites plus `integration.oracle.l10.test.ts` cover cumulative SQL/XA behavior and mTLS. |
| **Node.js** | DB2 | **L10** | DB2 L1-L9 suites plus `integration.db2.l10.test.ts` cover cumulative SQL/XA behavior and mTLS. |
| **Node.js** | CockroachDB | **L8** | CockroachDB L1-L8 suites cover CRUD through multinode recovery; XA is not supported. |
| **Go** | H2 | **L3** | L1-L3 real-server integration coverage: `ojp-client-go-database-sql/client/h2_l1_integration_test.go`, `h2_l2_integration_test.go`, `h2_l3_integration_test.go`, and `h2_l3_fetch_integration_test.go`. |
| **Dart** | H2 | **L1** | `ojp-client-dart-drift/test/h2_l1_integration_test.dart` |
| **.NET ADO.NET** | H2 | **Not yet confirmed** | The opt-in `ojp-client-dotnet-ado-net/tests/Ojp.Client.IntegrationTests/H2L1IntegrationTests.cs` suite exists, but CI does not yet confirm it. |
| **PHP PDO-compatible** | H2 | **L1** | `ojp-client-php-pdo/tests/h2_l1_integration.php` |
| **Python DB-API 2.0** | H2 | **L9** | `ojp-client-python-dbapi/tests/test_h2.py` and `tests/test_database.py` cover cumulative L1-L9 behavior. |
| **Python DB-API 2.0** | PostgreSQL | **L10** | Cumulative L1-L9 suites plus two-server mTLS; SQL, transaction, XA and recovery outcomes are covered. |
| **Python DB-API 2.0** | MySQL / MariaDB | **L10** | Cumulative L1-L9 suites plus two-server mTLS; SQL, transaction, XA and recovery outcomes are covered. |
| **Python DB-API 2.0** | Oracle | **L10** | Cumulative L1-L9 suites plus two-server mTLS; SQL, transaction, XA and recovery outcomes are covered. |
| **Python DB-API 2.0** | SQL Server | **L10** | Cumulative L1-L9 suites plus two-server mTLS; SQL, transaction, XA and recovery outcomes are covered. |
| **Python DB-API 2.0** | DB2 | **L10** | Cumulative L1-L9 suites plus two-server mTLS; SQL, transaction, XA and recovery outcomes are covered. |
| **Python DB-API 2.0** | CockroachDB | **L8** | Cumulative L1-L8 suites; XA is not supported. |
| **Ruby DBI** | H2 | **L1** | `ojp-client-ruby-dbi/test/integration/h2_l1_test.rb` |

PostgreSQL L5 is assessed against the PostgreSQL Java JDBC reference's
LOB/stream semantics, using `BYTEA`/`TEXT`, not OID large objects.
The client follows the existing Java JDBC path: binary input is hydrated
`PT_BINARY_STREAM` bytes and text input is `PT_STRING`; query results are also
hydrated. ODBC chunks are buffered locally, not streamed through
`createLob`/`readLob`. PostgreSQL JDBC does not support native
`createBlob`/`createClob`. As in the PostgreSQL JDBC reference, this hydrated
path satisfies the database-specific L5 level without LOB-handle RPCs.
This work does not modify the OJP server or claim the `LT_BINARY_STREAM`
reference path.
ODBC cancellation is supported for buffered data-at-execution only, not active RPCs.

The Ruby client targets L1 basic connectivity and CRUD. It does not yet provide an Active Record adapter or claim L2+ coverage; see [`ojp-client-ruby-dbi/README.md`](../../ojp-client-ruby-dbi/README.md) for the implemented API and current gaps.

---

## 5) How to Use This Scale for New Clients

1. Start by targeting **L1 → L4** for first production viability.
2. Add **L5/L6** before claiming broad compatibility.
3. Add **L7/L8** before claiming multinode production readiness.
4. Add **L9** for distributed transactions; add **L10** for mTLS plus full operational resilience.

When publishing a new language client, report:
- target level,
- tested level,
- database-by-database achieved level,
- explicit gaps by level (for example: “L9 missing for MySQL and DB2”).

## 6) Non-Java Client Implementations

The following table records the implemented target level and its real-server integration suite for each non-Java client module. A passing CI run is required before treating the level as test-proven.

| Client | Database | Implemented target level | Integration suite |
|---|---|---:|---|
| **C++ ODBC** | H2 | **L9** | `ojp-client-cpp-odbc/tests/h2_l9_integration_test.cpp` covers XA lifecycle and recovery; all H2 L1-L9 integration suites passed. |
| **C++ ODBC** | SQL Server | **L10** | `ojp-client-cpp-odbc/tests/sqlserver_l10_integration_test.cpp`: combined operational/XA behavior over mTLS, with successful authentication and missing/untrusted certificate rejection on every endpoint. |
| **C++ ODBC** | PostgreSQL | **L10** | `ojp-client-cpp-odbc/tests/postgresql_l10_integration_test.cpp`: combined operational/XA behavior over mTLS, with successful authentication and missing/untrusted certificate rejection on every endpoint. |
| **C++ ODBC** | MariaDB / MySQL | **L10** | `ojp-client-cpp-odbc/tests/mariadb_l10_integration_test.cpp`: combined operational/XA behavior over mTLS for both CSV rows, with certificate authentication/rejection on every endpoint. |
| **C++ ODBC** | Oracle | **L10** | Oracle cumulative L1-L10 integration suites. |
| **C++ ODBC** | DB2 | **L10** | DB2 cumulative L1-L10 integration suites. |
| **C++ ODBC** | CockroachDB | **L8** | CockroachDB cumulative L1-L8 suites; XA is not supported. |
| **Node.js** | H2 | **L9** | `ojp-node-driver/test/integration.h2.l9.test.ts` covers cumulative L1-L9 behavior, including XA. |
| **Node.js** | PostgreSQL | **L10** | `ojp-node-driver/test/integration.postgres.l1.test.ts` through `integration.postgres.l8.test.ts`; L5 exercises the JDBC-compatible hydrated `BYTEA`/`TEXT` path, L6 validates PostgreSQL session affinity, L7 validates multinode operations and safe pool recovery, and L8 validates failover/recovery, redistribution, and non-replay of unsafe/resource-exhausted operations. `ojp-node-driver/test/integration.xa.postgres.test.ts` covers XA; `integration.postgres.l10.test.ts` combines cumulative SQL/XA behavior with mTLS. |
| **Node.js** | SQL Server | **L10** | `ojp-node-driver/test/integration.sqlServerL10.test.ts` covers combined SQL/XA behavior, stateless failover/recovery, sticky and XA affinity failures, and required-client-certificate authentication/rejection across two OJP servers. The existing `integration.sqlServerXA.test.ts`, `integration.sqlServerL8.test.ts`, and SQL Server L1-L7 suites provide cumulative coverage. |
| **Node.js** | MariaDB | **L10** | `ojp-node-driver/test/integration.mariadb.l10.test.ts` and `mysqlMariaDbL10Suite.ts` cover cumulative L1-L10 behavior over mTLS. |
| **Node.js** | MySQL | **L10** | `ojp-node-driver/test/integration.mysql.l10.test.ts` and `mysqlMariaDbL10Suite.ts` cover cumulative L1-L10 behavior over mTLS. |
| **Node.js** | Oracle | **L10** | `ojp-node-driver/test/integration.oracle.l10.test.ts` covers cumulative L1-L10 behavior over mTLS. |
| **Node.js** | DB2 | **L10** | `ojp-node-driver/test/integration.db2.l10.test.ts` covers cumulative L1-L10 behavior over mTLS. |
| **Node.js** | CockroachDB | **L8** | CockroachDB L1-L8 suites cover cumulative behavior; XA is not supported. |
| **Go (`database/sql`)** | H2 | **L3** | `ojp-client-go-database-sql/client/h2_l1_integration_test.go`, `h2_l2_integration_test.go`, `h2_l3_integration_test.go`, and `h2_l3_fetch_integration_test.go`. |
| **Dart (Drift)** | H2 | **L1** | `ojp-client-dart-drift/test/h2_l1_integration_test.dart` |
| **.NET (ADO.NET)** | H2 | **L1** | `ojp-client-dotnet-ado-net/tests/Ojp.Client.IntegrationTests/H2L1IntegrationTests.cs` |
| **PHP (`PDO`-compatible)** | H2 | **L1** | `ojp-client-php-pdo/tests/h2_l1_integration.php` |
| **Python (DB-API 2.0)** | H2 | **L9** | `ojp-client-python-dbapi/tests/test_h2.py` and `tests/test_database.py` cover cumulative L1-L9 behavior. |
| **Python (DB-API 2.0)** | PostgreSQL | **L10** | Cumulative L1-L9 database suite plus two-server mTLS L10. |
| **Python (DB-API 2.0)** | MySQL / MariaDB | **L10** | Cumulative L1-L9 database suite plus two-server mTLS L10. |
| **Python (DB-API 2.0)** | Oracle | **L10** | Cumulative L1-L9 database suite plus two-server mTLS L10. |
| **Python (DB-API 2.0)** | SQL Server | **L10** | Cumulative L1-L9 database suite plus two-server mTLS L10. |
| **Python (DB-API 2.0)** | DB2 | **L10** | Cumulative L1-L9 database suite plus two-server mTLS L10. |
| **Python (DB-API 2.0)** | CockroachDB | **L8** | Cumulative L1-L8 database suite; XA is not supported. |
| **Ruby DBI** | H2 | **L1** | `ojp-client-ruby-dbi/test/integration/h2_l1_test.rb` |

The PHP client currently exposes the L1 operations through a userland `PDO` subclass; it is not a native PDO driver. It targets a single OJP endpoint and does not implement L2+ behavior.

---

## 7) Certification Test Requirements by Level

Use this checklist to certify the **tested-achieved** level of a client. A level is cumulative: to claim L*n* for a database, the client must pass the required coverage for every level from L1 through L*n* against that database. A passing test for one database does not certify another database.

### Certification rules

- Run client-facing integration tests through the public API and a real OJP server. Test against every database for which the level is claimed; database-neutral protocol tests supplement, but do not replace, those runs.
- Use a fast database (H2 is the JDBC/ODBC reference baseline) for routine CI, and gate optional database and multi-server environments with explicit per-database/environment flags. A skipped or disabled suite is not a passing result.
- Verify the public connection factory does not pool virtual connections, and that closing a connection sends `terminateSession`, makes the closed object unusable, and releases server-side session resources for reuse.
- For L7–L10, run against at least two OJP servers sharing the test database. Exercise the new client itself; server-side tests or unit tests alone do not certify client behavior.
- Assert results and externally observable behavior: returned values, row counts, resource state, routing/failure outcomes, and SQLSTATE or equivalent error class where applicable. Tests must clean up resources and test data.
- Report the client/API, database, claimed level, test command or CI job, and a link to the passing test evidence. Mark untested levels as gaps; do not infer a level from implementation alone.
- The test names below describe required scenarios, not mandatory source-file names. One test may cover several scenarios if each assertion is explicit and independently diagnosable.

### Minimum cumulative integration-test checklist

| Level | Required tests and minimum coverage | Reference-suite examples |
|---|---|---|
| **L1 — Connectivity + CRUD** | Connect and close cleanly; verify close sends `terminateSession`, releases server-side resources, and makes the virtual connection unusable. Confirm the public connection factory does not pool/reuse virtual connections. Execute SELECT, INSERT, UPDATE, and DELETE; verify returned rows, affected-row counts, empty results, and basic SQL-error reporting. Exercise the client’s ordinary statement/parameter path, not only direct protocol calls. | JDBC `BasicCrudIntegrationTest`, `ConnectionCloseBehaviorTest`; ODBC `tests/l1_integration_test.cpp` |
| **L2 — Typed parameters + statements** | Round-trip each supported protocol parameter/value type, including boundary-relevant numeric, text, binary, date/time, and NULL values; verify 1-based parameter binding and returned types/values. Cover the client’s supported statement forms (plain, prepared, batch, generated keys, and metadata where exposed) and repeated execution/rebinding. Where a database supports DML that returns rows (`RETURNING`, `OUTPUT`, or `SELECT ... FROM FINAL TABLE (...)`), verify direct and prepared executions return rows through the client’s result-set API while executing through the update/write path. Declare and test intentional type or API omissions. | JDBC `*MultipleTypesIntegrationTest`, `*PreparedStatementExtensiveTests`, `*StatementExtensiveTests`; ODBC `tests/h2_l2_integration_test.cpp` and database-specific `*_l2_integration_test.cpp` |
| **L3 — Result-set protocol** | Fetch an empty result, a single row, and enough ordered rows to cross at least one server fetch/page boundary; verify no rows are missing, duplicated, or reordered. Check result metadata, end-of-results behavior, early result/cursor close, and resource cleanup. | JDBC `ReadMultipleBlocksOfDataIntegrationTest`, `ResultSetTest`; ODBC `tests/h2_l3_integration_test.cpp` (10,001-row pagination and partial close) |
| **L4 — Transactions + savepoints** | Verify autocommit behavior; commit persists changes; rollback removes/reverts changes; get/set isolation behaves as documented. Create savepoints, rollback to and release them, verify partial rollback, and reject use after transaction completion. | JDBC `H2TransactionCommitRollbackIntegrationTest`, `*SavepointTests`; ODBC `tests/h2_l4_integration_test.cpp` |
| **L5 — LOBs + streams** | Round-trip binary and character LOB data including multi-chunk/large values, Unicode text, empty values, and NULL. Cover each supported stream input/output API and LOB-reference reuse/lifecycle. Exercise the client’s declared transport path (LOB RPC handles or database-specific hydrated parameters/results); document any database-specific limitation rather than treating unsupported behavior as passed. | JDBC `BlobIntegrationTest`, `BinaryStreamIntegrationTest`, `*BlobIntegrationTest`; ODBC `tests/h2_l5_integration_test.cpp` |
| **L6 — Session affinity** | Create server-session state (for example, a temporary table or open cursor) and use it across multiple calls; prove the client routes every call to the bound server. With the bound server unavailable, prove sticky state is not silently sent to another server; verify the failure reaches the caller and close removes session state/binding. | JDBC `H2SessionAffinityIntegrationTest`, `MultinodeTargetServerBindingTest`; ODBC `tests/h2_l6_integration_test.cpp` |
| **L7 — Multinode operations** | With two or more servers, verify configured endpoint selection/balancing and that new sessions can use healthy nodes. Verify health probing detects down/up nodes, cluster-health information is propagated, and cached pool identity is reused; simulate a stale/missing pool (`NOT_FOUND`) and verify reconnect plus one safe retry only when no sticky session exists. | JDBC `LoadAwareServerSelectionTest`, `MultinodeConnectionManagerClusterHealthTest`, `ConnectRpcSkipOptimisationTest`; ODBC `tests/h2_l7_integration_test.cpp` and database-specific `*_l7_integration_test.cpp` |
| **L8 — Resilience + recovery** | Stop one node and verify eligible stateless operations retry on a healthy node within configured limits; restart it and verify health recovery, successful reuse, and redistribution. Confirm sticky-session loss is surfaced, SQL/database errors do not trigger failover, pool exhaustion is surfaced without retry, and failures do not corrupt subsequent healthy operations. | JDBC `MultinodeFailoverTest`, `MultinodeRecoveryTest`, `MultinodeConnectionManagerErrorHandlingTest`; ODBC `tests/h2_l8_integration_test.cpp` and database-specific `*_l8_integration_test.cpp` |
| **L9 — XA** | Exercise XA start/end, one- and two-phase commit, rollback, prepare/recovery scan, forget where supported, transaction timeout behavior, and resource-manager identity (`isSameRM` or equivalent). Verify XA session affinity, XA-specific errors, and that operations are not retried unsafely; include XA data-source/host API integration. | JDBC `H2XAIntegrationTest`, `*XAIntegrationTest`; ODBC `tests/h2_l9_integration_test.cpp` and database-specific `*_l9_integration_test.cpp` |
| **L10 — Combined multinode + mTLS conformance** | Run a combined multi-server scenario that exercises L1–L9 behavior: non-XA failover and recovered-node reuse; sticky-session and XA affinity/failure behavior; SQL-error versus transport-error classification; and correct XA commit/rollback/recovery without unsafe rerouting or retries. Each XA test must establish its XA connection with an OJP multinode URL containing at least two OJP server endpoints; do not infer multinode XA coverage from separate single-node XA and multinode non-XA tests. All tested endpoints must require trusted client certificates. Verify successful client-certificate authentication through the public client API, and that connections fail when the client certificate is absent or untrusted; verify data outcomes after each recovery/failure transition. | JDBC runs `org.openjproxy.jdbc.MtlsIntegrationTest` against two mTLS OJP servers for PostgreSQL, MySQL, MariaDB, Oracle, and SQL Server, alongside separate multinode, affinity, and XA suites; DB2 has its own mTLS suite. ODBC's PostgreSQL, SQL Server and shared MariaDB/MySQL L10 suites perform authentication/rejection checks on every endpoint and combined operational/XA scenarios over mTLS. Both clients use credentials generated by `scripts/generate-jdbc-mtls-test-certificates.sh`. |

Oracle PL/SQL `RETURNING ... INTO` binds output parameters and is not a result-set form; it is outside this L2 capability and requires callable-statement output-parameter support.

These are minimum certification scenarios, not a replacement for database-specific compatibility tests. Add cases for any advertised client API, protocol feature, or database-specific behavior not exercised by this checklist. L10 requires a passing real multi-server run with mTLS for each database reported at L10, and the XA tests themselves must connect through OJP multinode URLs.

### Interpreting reference-client evidence

The JDBC and C++ ODBC paths organize tests differently. JDBC has broad database-specific API suites and separate `org/openjproxy/grpc/client` operational tests; `MultinodeIntegrationTest` and `MultinodeXAIntegrationTest` provide examples of the non-XA and XA portions, but neither alone validates mTLS. ODBC's numbered suites cover database-specific L2–L10 behavior; its L10 suites require mTLS, while lower levels can also run against plaintext servers. Only a passing run of the candidate client’s own required scenarios counts toward its certification; plaintext runs, single-node XA tests, or another client's TLS tests cannot establish L10.
