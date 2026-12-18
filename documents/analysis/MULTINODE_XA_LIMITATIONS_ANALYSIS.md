# Multinode XA Limitations: `isSameRM` Across Nodes and Owner Loss

**Status:** A server-side missing-session fallback is implemented. The remaining
limitations and options below still need investigation.

## 1. Summary

Two separate limitations exist when OJP runs with more than one server:

1. **Cross-node `isSameRM`.** If XA session S1 is on server A and S2 is on
   server B, `isSameRM(S1, S2)` is sent to A. A cannot find S2, so it
   returns `false`, even if both sessions are healthy and reach the same RM.
2. **Owner loss.** If server A dies while S1 has an active or prepared branch,
   nothing on B can finish that branch. A recovery scan can list the prepared
   Xid, but pooled commit/rollback rejects it because the branch is not in B's
   in-memory registry.

A session stays on its server, but even an application using one XA session
can be affected if its transaction manager compares it with a separate
recovery resource on another server.

**Recommendation in short:** test the target transaction managers and databases.
Returning `false` when the second session is not found locally is an interim
workaround, not a true resource-manager identity
answer: both nodes may reach the same database, and some managers may fail to
match a registered resource. How to compare RM identity across nodes stays an
open design question. Separately, allow
commit/rollback of a prepared Xid that is not in the registry through the
backend `XAResource`.

### Decision and boundaries

Keep the implemented `isSameRM` behavior:

- Missing, invalid or non-XA S1 is an error.
- If S2 is in this server's map, validate it and delegate to the native
  `XAResource.isSameRM`.
- If S2 is not in this server's map, return `false`.

The last case means only “not found here.” It does not prove S2 belongs to
another OJP server: it may be stale, closed or unknown. Do not silently replace
this decision with a hash comparison. A connection hash is a pool key, not
reliable RM identity and not proof that another server can join the branch.
`XARecoveryExecutor` is a separate possible solution for prepared-branch
owner loss; it does not fix `isSameRM` or `TMJOIN`.

Keep three concerns separate: RM identity describes the database's XA domain;
branch ownership describes which OJP server holds the live XA context; recovery
lets a server complete a prepared branch after its original owner is lost. A
future cluster ownership design is discussed in the separate
[RAFT analysis](./MULTINODE_XA_RAFT_ANALYSIS.md).

## 2. What happens today

```mermaid
sequenceDiagram
    participant TM as Transaction manager
    participant D as Driver (JDBC / ODBC)
    participant A as OJP server A
    participant B as OJP server B
    TM->>D: open XA connection S1
    D->>A: connect (S1 pinned to A)
    TM->>D: open XA connection S2
    D->>B: connect (S2 pinned to B)
    TM->>D: S1.isSameRM(S2)
    D->>A: xaIsSameRM(S1, S2) (routed by S1)
    A->>A: lookup S1 = ok, lookup S2 = not found
    A-->>D: isSame = false
    D-->>TM: false
```

Code checkpoints:

| Step | Where |
|------|-------|
| JDBC routes by session 1 | `MultinodeStatementService.xaIsSameRM` |
| ODBC routes by session 1 | `OjpXAIsSameRM` → `perform_xa_rpc(target, ...)` in `ojp_odbc_driver.cpp` |
| Server looks up both IDs locally | `XaIsSameRMAction.execute` |
| Missing second ID returns false; empty ID or invalid local XA session returns an error | `XaIsSameRMAction.execute` |
| `TMJOIN` / commit / rollback need the local registry entry | `XATransactionRegistry.xaStart`, `xaCommit`, `xaRollback` (`XAER_NOTA`) |
| Recovery scan uses the backend directly | `XaRecoverAction.execute` |

The fallback applies to all clients of this RPC. A missing second session can
also be closed, stale or unknown, not necessarily on another server. In those
cases `false` can mask a liveness or invalid-session error. A missing or invalid
first session still returns an error; if both are local and valid the backend
decides.

`MultinodeXASameRMIntegrationTest` exercises both directions and two separate
two-phase branches against each enabled H2 and PostgreSQL fixture row. Start
two OJP servers at `localhost:10591` and `localhost:10592` with distinct
Prometheus ports, provide the H2
TCP database at `localhost:9092`, and run the test with
`-DenableMultinodeXaTests=true -DenableH2Tests=true -DenablePostgresTests=true`.
Endpoints can be overridden with `ojp.test.xa.server1`, `ojp.test.xa.server2`
and `ojp.test.xa.h2Url`. PostgreSQL must allow prepared transactions. This
scenario directly drives XA resources; it does not establish TM compatibility.
It is the current multi-server integration coverage for this behavior; it does
not test crash recovery, XARecoveryExecutor, or a JTA transaction manager.

## 3. Key point: RM identity affects more than joining

Some transaction managers use `isSameRM` to decide whether they can reuse one
branch with `start(xid, TMJOIN)` instead of creating a new branch. Others also
use it to match a resource to a registered datasource or recovery resource.
The following is a common enlistment path, not a rule for every manager:

```mermaid
flowchart TD
    q{"S1.isSameRM(S2)?"}
    q -->|true| j["S2.start(xid, TMJOIN)<br/>routed to S2's server"]
    q -->|false| n["S2.start(xid2, TMNOFLAGS)<br/>new branch"]
    j --> chk{"Does S2's server<br/>know xid?"}
    chk -->|"same node"| ok["Join works"]
    chk -->|"other node"| bad["XAER_NOTA<br/>(registry is per server)"]
    n --> ok2["Separate branch<br/>(manager and DB dependent)"]
```

So, for OJP today:

- Answering `true` across nodes is **risky** even if both nodes reach the same
  database: if the TM then joins, B has no context for the Xid started on A.
- Answering `false` **avoids the failed join**, but it is not proven correct.
  The two resources may be the same database. The TM then uses separate
  branches or fails to match a registered resource, depending on the manager.
  Separate branches can mean more 2PC work, lock waits and different recovery
  grouping. Whether this works depends on the TM and the database.
- Neither answer is a real cross-node RM identity check. That still needs a
  design (see Questions).

The backend answer differs by driver and configuration; it is not always
`true` for two connections to the same database. OJP forwards the backend
answer only when both sessions are local. See the versioned source comparison below.

### 3.1 How often do transaction managers call it?

**Assessment: high confidence in the source paths below, low confidence in
deployment frequency.** These are code inspections, not measurements of
production workloads or market share. Calls are generally tied to XA resource
enlistment, delistment, completion or recovery, not to every SQL statement.
Actual rates depend on manager version and configuration, resource wrappers,
the number of resources per transaction, and connection lifecycle. An XA
transaction may trigger comparisons even when the application opens only one
connection: a manager can hold a separate resource for matching or recovery.
Non-XA JDBC work does not call this XA interface.

| Manager and inspected source | When comparison occurs | Consequence of `false` or an exception |
|---|---|---|
| [Narayana JTA](https://github.com/jbosstm/narayana/blob/0a512fb0369ec7c5775d4c9fecf29fc76aa91998/ArjunaJTA/jta/classes/com/arjuna/ats/internal/jta/transaction/arjunacore/TransactionImple.java) | For a new resource instance, enlistment scans existing and duplicate resources until a match; the first resource has nothing to compare. It also compares duplicate resources during end. The [override](https://github.com/jbosstm/narayana/blob/0a512fb0369ec7c5775d4c9fecf29fc76aa91998/ArjunaJTA/jta/classes/com/arjuna/ats/internal/jta/utils/XAUtils.java) can force `false` for configured classes without calling the driver. | In the new-RM lookup, no match leads to a new branch; a match leads to `TMJOIN`. An `XAException` from the comparison becomes `FatalError`, not a normal `false`. [Recovery matching](https://github.com/jbosstm/narayana/blob/0a512fb0369ec7c5775d4c9fecf29fc76aa91998/ArjunaJTA/jta/classes/com/arjuna/ats/internal/jta/recovery/arjunacore/RecoveryXids.java) catches comparison exceptions as no match and also uses names and, in some cases, Xids. |
| Atomikos TransactionsEssentials: [enlistment](https://github.com/atomikos/transactions-essentials/blob/84806035261eacd31968a3009ff08c5a60c79726/public/transactions-jta/src/main/java/com/atomikos/icatch/jta/TransactionImp.java), [resource matching](https://github.com/atomikos/transactions-essentials/blob/84806035261eacd31968a3009ff08c5a60c79726/public/transactions-jta/src/main/java/com/atomikos/datasource/xa/XATransactionalResource.java) | Enlistment looks up the resource transaction and, when needed, compares against registered recoverable resources. The registered resource also probes `isSameRM(self)` for liveness; [completion](https://github.com/atomikos/transactions-essentials/blob/84806035261eacd31968a3009ff08c5a60c79726/public/transactions-jta/src/main/java/com/atomikos/datasource/xa/XAResourceTransaction.java) may do the same before prepare, commit or rollback. | A `false` against the registered resource can mean no recoverable resource is found, so enlistment fails; an exception in that comparison becomes `SysException`. In contrast, the [resource-key lookup](https://github.com/atomikos/transactions-essentials/blob/84806035261eacd31968a3009ff08c5a60c79726/public/transactions-jta/src/main/java/com/atomikos/icatch/jta/XAResourceKey.java) catches the exception and treats that comparison as unequal. The liveness probe ignores the boolean but reacts to exceptions. |
| [Apache Geronimo transaction manager](https://github.com/apache/geronimo-txmanager/blob/56a0078f2bd6545bcba907a79227d8fb7132ede6/geronimo-transaction/src/main/java/org/apache/geronimo/transaction/manager/TransactionImpl.java) | A new, non-suspended resource is compared with existing branch committers during enlistment until one matches. | `true` joins; otherwise it creates a branch. An `XAException` in a comparison is logged and that candidate is skipped; a later match is still possible. |
| [Bitronix 2.1 development branch](https://github.com/scalar-labs/btm/blob/a2b0027210f7f54f0833d4eef2c014b868ec7e1c/btm/src/main/java/bitronix/tm/internal/XAResourceManager.java) | In this older implementation, comparison is conditional on re-enlisting an already known, ended resource, `useTmJoin`, and eligible ended resources. It is not necessarily called for every new instance. | A match joins; no match creates a branch. A comparison exception propagates from the enlist path. Do not assume other Bitronix versions behave identically. |

These are examples, not an exhaustive compatibility list. The available
evidence here does not establish exact call rates or exception handling for
WebLogic, WebSphere, or ODBC/MSDTC; JTA `XAResource` behavior cannot simply be
assumed for MSDTC. Test each supported version and configuration.

**Practical implications for OJP:**

- One SQL-heavy transaction with one resource can have few enlistment
  comparisons; many short XA transactions or multiple resource instances can
  generate comparisons often. A scan can make several calls for one enlistment.
  Each actual JDBC comparison currently makes an OJP RPC, including self
  comparisons. Cross-node failures require the compared sessions to have
  different owners; frequency cannot be inferred from node count alone.
- `false` is not a generally safe fallback: Narayana and Geronimo may create
  separate branches, losing a possible one-phase optimization and adding
  prepare/commit work, log and recovery entries. Branches touching the same
  rows may block or deadlock. Atomikos resource matching may fail altogether.
  Read-only votes, manager optimizations and database behavior affect the
  actual cost.
- `true` must not be used merely to avoid those failures: current OJP cannot
  reliably perform cross-node `TMJOIN`. An erroneous match may cause failed
  enlistment or misgroup unrelated resources.
- Recovery is a separate issue. Comparison affects some managers' grouping or
  resource lookup, but a successful match or liveness probe does not transfer
  OJP's branch registry or fix `XAER_NOTA` after owner loss.

Before choosing a workaround, run real-server tests with the supported manager
versions and databases: same-node and cross-node pairs, one application
resource versus a separately registered recovery resource, same and different
databases, repeated enlist/delist, and self-comparison. Record comparison
counts, owners, outcomes, `TMJOIN`/new branches, one- versus two-phase
completion, contention and recovery after owner loss. Measure latency and call
rates under representative transaction workloads; do not log credentials or
raw Xids. Do not introduce client-side connection pooling for these tests.

## 4. Options for cross-node `isSameRM`

| # | Option | Pros | Cons |
|---|--------|------|------|
| A | Keep as is, document it | No work | TMs that compare resources on different nodes get `XAER_RMERR`. Some TMs treat it as fatal for enlistment |
| B | Driver returns `false` when bound servers differ (no RPC). **Workaround, not an identity answer** | Small, client-only. No proto change. Avoids a failed cross-node join | May be wrong: both nodes can reach the same DB. Can prevent resource matching or cause extra 2PC work, lost 1PC optimisation, lock waits and different recovery grouping |
| B2 | Server returns `false` when the second session is not found locally (**implemented**) | Applies to RPC clients without client changes | Same identity and TM risks as B; also masks stale or unknown second sessions and still requires an RPC |
| C | Server returns an RM identity token at connect; driver compares tokens | No RPC per call. Works when servers are down | Identity ≠ joinable. Still must add "and same node". Token must match vendor semantics (e.g. PostgreSQL), easy to over-claim `true`. Proto change in every client |
| D | Server A forwards to server B | Looks "complete" | Vendor `isSameRM` needs both Java objects in one JVM; B cannot hand its `XAResource` to A. Needs server-to-server calls. Still cannot join across nodes. Not viable |
| E | XA node affinity: put related XA sessions on one node | `isSameRM` and `TMJOIN` work as on single node if all compared resources are colocated | Must include manager-held recovery resources, not just application sessions. Uneven load; one node failure hits all colocated XA work. Changes balancing rules |
| F | Shared / replicated branch registry so any node can join | Real cross-node join | Big design: consistency, locking, backend connection ownership (the branch lives on a physical connection held by A). Very high risk |
| G | Client returns `true` when the connection hashes match | Hash is already in JDBC session info; no comparison RPC for a match | A pool key is not RM identity or proof of cross-node joinability. Can disagree with the backend even on one node; see below |

### Connection-hash comparison (G)

**Conclusion: feasible to compare, unsafe to return `true` on equality alone.**
Confidence is **high** for the current code paths; the behavior of different
vendor drivers and transaction managers still needs real-server verification.

The server's [`ConnectionHashGenerator`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/utils/ConnectionHashGenerator.java)
computes SHA-256 over the UTF-8 bytes of the concatenation of the exact
`ConnectionDetails` URL, user, password, and `ojp.datasource.name`, then
encodes it with URL-safe Base64. The datasource name defaults to `default`
when absent or properties cannot be decoded. It is the OJP datasource name,
**not** a separately generated pool name; no other connection properties,
separate bound-server field or XA flag enter this hash. Different datasource names can
deliberately produce different pool keys for the same database. The separate
[`MultinodeConnectionManager`](../../ojp-jdbc-driver/src/main/java/org/openjproxy/grpc/client/MultinodeConnectionManager.java)
cache key is a plain, delimited string, not this server hash.

For XA sessions, the server sends `connHash` in
[`SessionInfo`](../../ojp-grpc-contract/proto/StatementService.proto), and
[`OjpXAResource`](../../ojp-jdbc-driver/src/main/java/org/openjproxy/jdbc/xa/OjpXAResource.java)
already holds both session records during `isSameRM`. Thus JDBC could compare
the **nonempty** hashes without a new RPC or protocol field. This only
describes feasibility; other client implementations, missing/empty hashes,
mixed server versions and hash-algorithm changes must be checked separately.
Two empty values must not count as a match.

Gaps and failure cases:

1. **Same key, separate node registries.** S1 on A and S2 on B can have the
   same hash, but each server has its own registry. In pooled mode,
   [`XaStartAction`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/action/xa/XaStartAction.java)
   looks up the local registry by hash; its
   [`xaStart`](../../ojp-xa-pool-commons/src/main/java/org/openjproxy/xa/pool/XATransactionRegistry.java)
   requires the Xid already present for `TMJOIN`. If the TM starts on A and
   joins on B, B lacks the branch and raises `XAER_NOTA`. A hash match cannot
   move the live backend session or make the join work. Pass-through mode
   delegates `start` to the vendor, so its behavior must be tested separately.
2. **Same key does not prove the same RM.** A hostname, load balancer or
   server-specific configuration could lead the same URL to different backend
   RMs; properties not in the hash may matter. Even on the same node, matching
   parameters do not reproduce the vendor's `isSameRM` semantics. For example,
   the existing [H2 XA test](../../ojp-jdbc-driver/src/test/java/org/openjproxy/jdbc/h2/H2XAIntegrationTest.java)
   expects `false` for two connections from the same datasource, whereas the
   [DB2 XA test](../../ojp-jdbc-driver/src/test/java/org/openjproxy/jdbc/db2/Db2XAIntegrationTest.java)
   expects `true` for two connections to the same DB2 resource. Returning
   `true` locally would change the H2 behavior, including on one node.
3. **Different keys do not prove different RMs.** Credentials, datasource names,
   URL aliases or connection options can differ while reaching the same RM.
   Password rotation changes the hash without necessarily changing the RM.
   Even if a vendor reports two different keys as the same RM, pooled `TMJOIN`
   currently looks in the joining session's registry, which can differ from
   the original branch's registry even on the same server. Do not treat
   inequality as `false`, either.
4. **No liveness or authorization proof.** A local match bypasses the existing
   server lookup and backend call, so it can conceal closed sessions, server
   loss, and errors used by managers as liveness signals. A hash is neither
   authentication nor evidence that a session or RM is available.
5. **Key ambiguity and secrecy.** Inputs are concatenated without delimiters
   or length prefixes, so different field tuples can produce identical hash
   inputs, independent of cryptographic collisions. The hash is deterministic,
   unsalted and password-derived; exposure can permit offline password guesses
   when other inputs are known. Do not log, expose or use it as an identity
   credential. A stronger encoding or digest would not solve RM identity or
   branch ownership.

Whether hashes match may be a useful **diagnostic hint**, without logging the
hashes themselves, not a decision rule. A safe
design needs an explicitly defined, verified RM identity, vendor semantics,
and a proven way to join the same branch across the relevant node **and pool
registry** boundaries. Node affinity could avoid some cross-node joins only if
it also covers manager-held resources and compatible pool keys. Test both
`true` and `false` backend answers, different keys for one RM, identical keys
on different nodes, closed sessions, real TM enlistment and owner-loss
recovery before choosing a design. Hash comparison alone fixes neither
cross-node join nor prepared-branch recovery.

### Effectiveness, performance and a flag for G

**What percentage is effective?** There is no measured production percentage
available in this analysis. The current tests establish individual outcomes,
not how often applications compare matching hashes or whether their
transactions complete correctly. Claiming a deployment-wide percentage from
the number of drivers or test cases would be misleading.

The following **conditional percentages** are nevertheless known from the
proposed rule, not measured workload results:

| Population | Result under a hypothetical matching-hash shortcut |
|---|---|
| Eligible OJP-to-OJP calls with equal, nonempty hashes | **100% of these calls** avoid the `xaIsSameRM` RPC, if the shortcut is enabled and applied to every match. This counts avoided calls, **not** correct answers or successful transactions. |
| Eligible calls with unequal or empty hashes | **0% of these calls** are accelerated by that rule; retaining today's RPC is necessary to preserve current behavior on nonmatches. |
| Two distinct H2 or PostgreSQL backend XA resources with equal hashes and otherwise valid sessions | **0% agreement** with the inspected drivers' `false` answer in this specific scenario: the shortcut would return `true` every time. This is not a percentage of all transactions or users. |

If, for illustration only, 80 of 100 comparable calls in a workload had equal
nonempty hashes, the unguarded rule would avoid 80% of those 100 RPCs. The
other 20 still use the RPC. **80% is an example, not an observed result**;
it says nothing about correctness or end-to-end speed. For cross-node
comparisons, a shortcut can return `true` while a later `TMJOIN` fails.
These are not verified successes.

The benefit is real in principle: the matching path replaces a synchronous
network round trip, server lookup and backend comparison with local string
comparison. No latency or throughput improvement has been measured here.
End-to-end benefit also depends on how often the TM calls `isSameRM`, network
latency, other transaction/SQL work and whether extra joins, retries or
failures erase the saving. A faster individual call does not imply a
proportional transaction-speed improvement.

**Flag assessment:** a client setting that can disable G is technically
possible, but a switch and documentation do not make a wrong `true` safe.
In particular, cross-node pooled joins can fail because the Xid is not in the
other node's registry; matching hashes also change the H2/PostgreSQL answer
even on one node. The same pool/owner alone does not reproduce vendor identity
or prove a session is live. The server fallback handles a nonlocal second
session with `false`; a hash flag would not fix owner-loss recovery.

For a future experiment, prefer **opt-in, default off** rather than a default-on
shortcut that users must discover and disable. Specify the flag's client
scope and mixed-client/version behavior, preserve existing behavior when off
or when hashes are missing or unequal, and document that enabling it changes
XA semantics, can mask liveness errors and may fail or misgroup transactions.
Do not silently enable it as a general optimization. Before considering a
production option, demonstrate correct `start`/join, end, prepare, commit,
rollback and recovery for each supported driver/TM/configuration, including
different nodes, sessions, registry keys and failure states. If those
guarantees cannot be established, retain the RPC rather than ship the flag.

**How to obtain a meaningful percentage:** measure representative workloads
by driver version, TM, topology and pool mode. In a benchmark or controlled
shadow mode that **still returns the existing result**, count:

1. Total `isSameRM` calls, eligible OJP pairs, equal nonempty hashes, unequal
   or missing hashes, and same-node/cross-node pairs. Report the total and
   eligible denominators separately, including zero-call workloads.
2. Same-node matching-hash calls where the normal RPC returns `true`, `false`
   or an error. Report disagreement as `false / matching calls with a boolean
   result`, with errors reported separately. Cross-node comparisons have no
   backend comparison result under today's routing and must be reported as
   **unknown**, not agreement. Use controlled single-node reference tests
   for vendor comparisons, without claiming they prove cross-node joinability.
3. Completed transactions and failures, including failed joins and recovery,
   for flag off/on in an isolated real-server test matrix. Report
   success/failure percentages with counts and conditions; do not infer XA
   correctness merely from an `isSameRM` result.
4. RPC counts, `isSameRM` and end-to-end transaction latency (p50/p95/p99),
   throughput and resource use for both configurations under the same load,
   warmup, database and topology. Report sample sizes, measurement interval,
   variability and percent changes against the flag-off baseline.

Break down results rather than averaging dissimilar drivers and workloads.
Avoid recording credentials, hashes or raw Xids; aggregate equality and
owner-relation counts only. No such measurements or guarantees are claimed by
this analysis.

### What open-source JDBC drivers compare

The following is a **source inspection**, not a runtime test. The first four
versions match the repository's [`download-drivers.sh`](../../ojp-server/download-drivers.sh);
deployments may install other versions. SQL Server is an inspected upstream
commit, not a claim about all releases. Confidence is **high** in the cited
method bodies; actual deployment behavior also depends on driver version,
wrappers, datasource configuration and connection routing.

| Driver | What `isSameRM` compares | Why the same database and username can still give `false` |
|---|---|---|
| [PostgreSQL 42.7.8](https://github.com/pgjdbc/pgjdbc/blob/9a5492d99ce43507e318ce4bb56030f74b773d48/pgjdbc/src/main/java/org/postgresql/xa/PGXAConnection.java) | Reference identity: the other XA resource must be the same object. No URL, username or password comparison. The source says this prevents another connection being used for prepare, commit or rollback. | Any **separate** XA connection/resource gives `false`, even with identical parameters. |
| [H2 2.3.232](https://github.com/h2database/h2database/blob/2e46a1c9680089098d756435ae94193ee72c1334/h2/src/main/org/h2/jdbcx/JdbcXAConnection.java) | Also reference identity; no URL, username or password comparison. | Any **separate** XA connection/resource gives `false`, even from the same datasource. |
| MySQL Connector/J 9.5.0, [normal XA resource](https://github.com/mysql/mysql-connector-j/blob/a7b3c94f50efbddb9f0dd69b3e0d1aaa25305cd6/src/main/user-impl/java/com/mysql/cj/jdbc/MysqlXAConnection.java) | Delegates to [`isSameResource`](https://github.com/mysql/mysql-connector-j/blob/a7b3c94f50efbddb9f0dd69b3e0d1aaa25305cd6/src/main/user-impl/java/com/mysql/cj/jdbc/ConnectionImpl.java): equal original host strings match; otherwise a non-null other host without comma or colon and equal original ports also match; otherwise matching non-null `resourceId` values match. It does **not** compare the complete URL, database, username or password. | A different resource type, or different host strings with no applicable port or `resourceId` match. The port rule matters: different simple hostnames with equal ports can still return `true`, and equal host strings match before ports are checked. Do not equate this heuristic with proof of the same backend. |
| MySQL Connector/J 9.5.0, [pinned XA resource](https://github.com/mysql/mysql-connector-j/blob/a7b3c94f50efbddb9f0dd69b3e0d1aaa25305cd6/src/main/user-impl/java/com/mysql/cj/jdbc/SuspendableXAConnection.java) | Reference identity. [`MysqlXADataSource`](https://github.com/mysql/mysql-connector-j/blob/a7b3c94f50efbddb9f0dd69b3e0d1aaa25305cd6/src/main/user-impl/java/com/mysql/cj/jdbc/MysqlXADataSource.java) selects it when `pinGlobalTxToPhysicalConnection` is enabled. | Separate resource objects return `false`, even with the same URL and credentials; pinned and normal resource types do not match. |
| MariaDB Connector/J 3.5.2, [normal](https://github.com/mariadb-corporation/mariadb-connector-j/blob/16ffe8e1df9b9f84a9075a479f2093880c0fe7ca/src/main/java/org/mariadb/jdbc/MariaDbPoolConnection.java) and [pinned](https://github.com/mariadb-corporation/mariadb-connector-j/blob/16ffe8e1df9b9f84a9075a479f2093880c0fe7ca/src/main/java/org/mariadb/jdbc/MariaDbPoolPinnedConnection.java) | Requires the same XA resource type, then compares [`Configuration.equals`](https://github.com/mariadb-corporation/mariadb-connector-j/blob/16ffe8e1df9b9f84a9075a479f2093880c0fe7ca/src/main/java/org/mariadb/jdbc/Configuration.java): generated `initialUrl` plus password. The generated URL includes hosts, database and represented non-default configuration; it is not simply raw input URL equality. | Different aliases, host lists, represented options or passwords can yield `false` despite reaching the same DB as the same user. Pinned and normal resource types also differ. |
| [Microsoft SQL Server JDBC, inspected upstream commit](https://github.com/microsoft/mssql-jdbc/blob/fd42e3191edc82d006d77c18f7d7af6dca07a6f2/src/main/java/com/microsoft/sqlserver/jdbc/SQLServerXAResource.java) | Compares a case-sensitive string constructed from active server name, database name and port; it does not compare the full URL, username or password. | Host aliases, spelling/case or different connection properties for server/database/port may produce different strings even when they reach the same DB and user. A different XA resource type returns `false`. |

These are driver-specific heuristics, not a universal definition of database
identity. In particular, **MariaDB provides a URL-based example**, but it
compares a constructed configuration representation and password, not OJP's
hash. MySQL's comparison is deliberately narrower and has its own host/port
rules; PostgreSQL and H2 cannot be reproduced from connection details alone.
For example, identical OJP hashes for two PostgreSQL resources would suggest
`true` under option G while the backend returns `false`; different OJP hashes
caused by password or datasource-name differences may still compare `true`
under MySQL's normal resource. Conversely, equal hashes cannot establish that
a TM can join across OJP registries, even for drivers that answer `true`.

The methods above mostly compare local state, not backend liveness; the
existing OJP RPC additionally validates its local session lookups. Do not
assume a vendor comparison itself verifies connectivity. Confirm target
versions, URL options and wrapped resources in real-server tests, including
same DB/user with separate connections, alias/option/credential changes and
both pinned and normal modes where supported. Oracle and DB2 driver internals
were not inspected here.

### Comparison with PgBouncer and ProxySQL behind a load balancer

**Short answer:** these are wire-protocol proxies, not JDBC XA resource
implementations. The JDBC driver in the application answers `isSameRM`;
the proxy does not receive that Java method call. A TCP load balancer normally
selects a proxy for a connection, not separately for each SQL statement.
Separate connections can land on different proxies; losing a proxy breaks its
connections rather than transferring their live backend sessions.

| Question | PgBouncer + PostgreSQL | ProxySQL + MySQL |
|---|---|---|
| Who answers `isSameRM`? | In [pgjdbc 42.7.8](https://github.com/pgjdbc/pgjdbc/blob/9a5492d99ce43507e318ce4bb56030f74b773d48/pgjdbc/src/main/java/org/postgresql/xa/PGXAConnection.java), only the same XA resource object returns `true`. A common proxy address does not change that. | [Connector/J 9.5.0](https://github.com/mysql/mysql-connector-j/blob/a7b3c94f50efbddb9f0dd69b3e0d1aaa25305cd6/src/main/user-impl/java/com/mysql/cj/jdbc/MysqlXAConnection.java) uses its connection identity heuristic in normal mode, or object identity in pinned mode, as described above. A shared load-balancer address can therefore yield `true` in normal mode; it is not proof of a shared backend RM. |
| What holds a live transaction? | [Session pooling](https://www.pgbouncer.org/features.html) assigns a backend for the client session; transaction pooling assigns one for the transaction. This preserves neither the backend connection nor an active transaction after the proxy connection is lost. | The [multiplexing documentation](https://proxysql.com/documentation/multiplexing/) says multiplexing is disabled while a transaction is active. It also warns that disabling multiplexing does not disable query routing. Correct backend/hostgroup routing still matters. |
| What about a prepared branch? | PostgreSQL's [`PREPARE TRANSACTION`](https://www.postgresql.org/docs/17/sql-prepare-transaction.html) detaches the prepared transaction from the session; a later session can complete it. [`COMMIT PREPARED`](https://www.postgresql.org/docs/17/sql-commit-prepared.html) requires the original user or a superuser and cannot run inside a transaction block. pgjdbc's recovery scans `pg_prepared_xacts`, and its two-phase commit requires an idle connection. | MySQL 8.4 documents [`XA RECOVER` and XA statements](https://dev.mysql.com/doc/refman/8.4/en/xa-statements.html) and [detached XA](https://dev.mysql.com/doc/refman/8.4/en/xa-states.html): with `xa_detach_on_prepare=ON` (the 8.4 default), another connection can complete a prepared branch. With it off, completion remains tied to the originating connection. Recovery requires `XA_RECOVER_ADMIN`. |

These are **database and driver guarantees**, not proof that arbitrary proxy
versions and configurations support the whole XA lifecycle. A recovery
connection routed through another proxy must reach the database instance
that holds the prepared branch, with suitable permissions and routing. A
load balancer or replicated proxy configuration does not by itself replicate
database prepared state, transfer a live session, or make a failed database
instance's prepared transactions available on a different instance.
PostgreSQL also requires prepared transactions to be enabled and warns that
unresolved branches retain locks and impede vacuum.

In particular, PgBouncer's [peering](https://github.com/pgbouncer/pgbouncer/blob/pgbouncer_1_25_1/doc/config.md)
is documented for forwarding **query cancellation requests** between processes
behind a TCP load balancer; it is not evidence of shared XA branch state.
PgBouncer's protocol-level prepared-statement support concerns SQL statement
plans, not PostgreSQL `PREPARE TRANSACTION`. Likewise, ProxySQL's prepared
statement pooling should not be confused with XA `PREPARE`.

PgBouncer's feature table does not explicitly establish XA support;
statement pooling disallows multi-statement transactions. For ProxySQL, the
inspected [v3.0 source snapshot](https://github.com/sysown/proxysql/blob/2db173fe8174c8336aed075ecf81c6870038c9c3/lib/mysql_connection.cpp)
checks the server's `SERVER_STATUS_IN_TRANS`, an unknown-status latch, and
configured autocommit behavior when deciding whether a transaction is active.
Its [session code](https://github.com/sysown/proxysql/blob/2db173fe8174c8336aed075ecf81c6870038c9c3/lib/MySQL_Session.cpp)
uses that check, among others, when returning a backend connection to the pool.
The MySQL status reported at each XA transition and the resulting proxy
behavior have not been verified here; ordinary transaction pinning alone is
not evidence that the full XA sequence is safe.

**Joining is separate from recovery.** pgjdbc 42.7.8 permits `TMJOIN` only
when the *same* resource is in the ended state for that Xid; it does not
implement `TMRESUME`. MySQL 8.4 documents `JOIN` and `RESUME` on `XA START`
as recognized but having no effect. These restrictions are not solved by
placing proxies behind the same address. OJP pooled mode adds its own obstacle:
even when the database could complete a prepared branch, OJP's other node can
find it in `recover()` but its local registry can reject completion. Nor can
matching hashes move the active backend session for a cross-node `TMJOIN`.

**Confidence:** high in the cited driver methods and database rules; medium
for their combined behavior through a particular proxy deployment. The
ProxySQL multiplexing page states a general active-transaction rule, not a
specific guarantee for every `XA START`/`END`/`PREPARE` transition. No
cross-proxy XA integration test was run here. Verify both pooling modes where
applicable, actual XA commands and routing, `isSameRM`, join, prepare,
recovery and completion after proxy loss against the selected versions and
transaction manager. Include different backends and load-balancer routes.

### Opinion

- **B2 is an interim workaround, not a fix.** Like B, it hides a limitation of
  OJP (no cross-node join) behind an answer that can be wrong about the
  database. It can even prevent Atomikos from matching a registered resource.
  If we consider it, test the actual manager, configuration and backend first;
  a flag does not make an incorrect identity answer safe.
- **E needs investigation** for both application and manager-held resources;
  affinity limited to application sessions may not avoid resource-matching
  failures.
- **C** is the most likely start of a real cross-node identity design, but it
  must not answer `true` unless OJP can also join on that node. It needs
  per-vendor rules. Not ready to recommend yet.
- **D and F**: do not pursue.

### Also fix (cheap)

- Split the server error into "session not found on this server", "not XA",
  and "no XA resource". Include both session IDs and the server endpoint.
- Log the bound server of both sessions in the drivers on `isSameRM` failure.
- Exercise the fallback with the actual transaction managers and databases,
  including recovery and stale-session scenarios.

## 5. Owner loss (server A dies)

```mermaid
sequenceDiagram
    participant TM as Transaction manager
    participant A as OJP server A
    participant B as OJP server B
    participant DB as Database
    TM->>A: prepare(xid) on S1
    A->>DB: XA PREPARE
    Note over A: A crashes. In-memory registry lost.
    TM->>B: new session, recover()
    B->>DB: backend recover()
    DB-->>TM: [xid]
    TM->>B: commit(xid)
    B->>B: registry.xaCommit(xid) → no context
    B-->>TM: XAER_NOTA
    Note over DB: Branch stays prepared, holding locks
```

The database still has the prepared branch. Only OJP's bookkeeping is missing.

| # | Option | Pros | Cons |
|---|--------|------|------|
| R1 | **On registry miss, commit/rollback via the session's backend `XAResource`** (the same resource `recover()` already uses) | Standard XA recovery. Small change in `XaCommitAction` / `XaRollbackAction`. DB is the source of truth | Must only apply to prepared Xids (`onePhase=false`), not active ones. Need to define behaviour if A is still alive and owns the branch (DB will usually reject: branch busy) |
| R2 | Durable registry log per server | Survives restart of the same server | Only helps if A comes back. Disk, fsync, cleanup. Duplicates DB state |
| R3 | Shared registry (DB table / cache) | Any node sees every branch | Same cost as option F. Extra infrastructure |
| R4 | Do nothing; operators resolve manually | No work | Prepared branches hold locks until a DBA acts |

### Opinion

- **R1 is the right direction** and is independent of `isSameRM`. For each
  backend, verify that a fresh, appropriately routed and authorized XA
  resource can complete a recovered branch; this is not guaranteed for every
  database, driver or configuration.
- Active (not prepared) branches on a dead node are usually rolled back by the
  database when the physical connection drops. That is correct XA behaviour; no
  migration is needed.

## 6. Suggested plan

```mermaid
flowchart LR
    p1["1. Test implemented fallback B2<br/>with target managers"] --> p2["2. Evaluate affinity E<br/>or identity design"]
    p2 --> p3["3. Server: recovery commit/rollback<br/>on registry miss (R1)"]
```

1. Test the implemented B2 fallback with target TMs and add diagnostics.
2. Evaluate E (XA node affinity), covering all compared resources, or a real
   cross-node RM identity design (C plus a join rule).
3. R1 with tests: prepare on A, kill A, recover + commit on B. Independent of
   step 2.

## 7. Concerns

- **Option B can be wrong.** Two nodes often reach the same database, so
  `false` may misreport the RM. Effects: lock waits between branches of the
  same global transaction, lost 1PC optimisation, and possibly duplicate
  recovery scans of one database.
- **R1 safety.** Committing an Xid the registry does not know must not race a
  live owner. Limit to `onePhase=false` and rely on the DB rejecting busy
  branches; verify per vendor.
- **Pass-through (non-pooled) mode** already calls the backend directly, so R1
  only changes the pooled path.
- **Session IDs vs bound server.** Option B needs each driver to know the bound
  server of *both* sessions. JDBC and ODBC already track it; check the other
  clients.
- **CI evidence.** The L9 failure is most likely cross-node placement, but
  logs did not print both owners, so its root cause remains unconfirmed.
- **DB2 L10 timeout** is a separate issue; do not attribute it to `isSameRM`.

## 8. Questions

1. What should `isSameRM` mean in OJP across nodes: "same database" or "can
   join here"? Until that is decided, is `false` across nodes acceptable as a
   documented workaround, or do we prefer XA node affinity (E)?
2. If we want a real cross-node identity answer, what defines the RM: JDBC URL,
   database-reported identity, or vendor `isSameRM` semantics?
3. Which transaction managers must we support (Narayana, Atomikos, Bitronix,
   MSDTC for ODBC)? Their reaction to `XAER_RMERR` on `isSameRM` differs.
4. For R1, should a registry miss on `commit` be allowed for every caller, or
   only for sessions opened for recovery?
5. Is a shared/durable registry (R2/R3/F) on the roadmap for other reasons? If
   not, we should state clearly that OJP relies on the database for XA
   durability.
