# Multinode XA Limitations: `isSameRM` Across Nodes and Owner Loss

**Status:** Analysis only. No runtime change is proposed in this PR.

## 1. Summary

Two separate limitations exist when OJP runs with more than one server:

1. **Cross-node `isSameRM`.** If XA session S1 is on server A and S2 is on
   server B, `isSameRM(S1, S2)` is sent to A. A cannot find S2, so the call
   fails. Both sessions are healthy.
2. **Owner loss.** If server A dies while S1 has an active or prepared branch,
   nothing on B can finish that branch. A recovery scan can list the prepared
   Xid, but pooled commit/rollback rejects it because the branch is not in B's
   in-memory registry.

Single-session XA work is not affected. A session stays on its server.

**Recommendation in one line:** return `false` when the two sessions are on
different nodes (no RPC), and allow commit/rollback of an unknown Xid through
the backend `XAResource` for recovery. Larger designs (shared registry,
cross-node join) are not needed now.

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
    A-->>D: SQLException "Session2 is not an XA session"
    D-->>TM: XAException(XAER_RMERR)
```

Code checkpoints:

| Step | Where |
|------|-------|
| JDBC routes by session 1 | `MultinodeStatementService.xaIsSameRM` |
| ODBC routes by session 1 | `OjpXAIsSameRM` → `perform_xa_rpc(target, ...)` in `ojp_odbc_driver.cpp` |
| Server looks up both IDs locally | `XaIsSameRMAction.execute` |
| Same message for "not found", "not XA", "no XA resource" | `XaIsSameRMAction.execute` |
| `TMJOIN` / commit / rollback need the local registry entry | `XATransactionRegistry.xaStart`, `xaCommit`, `xaRollback` (`XAER_NOTA`) |
| Recovery scan uses the backend directly | `XaRecoverAction.execute` |

Commit `4880e1c` places both test sessions on A. It avoids the case; it does not
fix it.

## 3. Key point: "same RM" means "may join"

A transaction manager uses `isSameRM` to decide whether it can reuse one branch
with `start(xid, TMJOIN)` instead of creating a new branch.

```mermaid
flowchart TD
    q{"S1.isSameRM(S2)?"}
    q -->|true| j["S2.start(xid, TMJOIN)<br/>routed to S2's server"]
    q -->|false| n["S2.start(xid2, TMNOFLAGS)<br/>new branch"]
    j --> chk{"Does S2's server<br/>know xid?"}
    chk -->|"same node"| ok["Join works"]
    chk -->|"other node"| bad["XAER_NOTA<br/>(registry is per server)"]
    n --> ok2["Works on any node"]
```

So, for OJP, answering `true` across nodes is **unsafe** even if both nodes
reach the same database: B has no context for the Xid started on A. Answering
`false` is **safe**: the TM just uses separate branches and 2PC.

Note: the backend answer also differs by vendor today (H2 and PostgreSQL say
`false` for two connections; MariaDB, SQL Server, Oracle, DB2 say `true`).
OJP already forwards whatever the vendor says.

## 4. Options for cross-node `isSameRM`

| # | Option | Pros | Cons |
|---|--------|------|------|
| A | Keep as is, document it | No work | TMs that compare resources on different nodes get `XAER_RMERR`. Some TMs treat it as fatal for enlistment |
| B | **Driver returns `false` when bound servers differ** (no RPC) | Small, client-only. Matches what OJP can actually do (no cross-node join). No proto change | Separate branches on the same DB: extra 2PC cost, no 1PC optimisation, and two branches of one global tx may block each other on the same rows (loosely coupled) |
| C | Server returns an RM identity token at connect; driver compares tokens | No RPC per call. Works when servers are down | Identity ≠ joinable. Still must add "and same node". Token must match vendor semantics (e.g. PostgreSQL), easy to over-claim `true`. Proto change in every client |
| D | Server A forwards to server B | Looks "complete" | Vendor `isSameRM` needs both Java objects in one JVM; B cannot hand its `XAResource` to A. Needs server-to-server calls. Still cannot join across nodes. Not viable |
| E | XA node affinity: put all XA sessions of one client / datasource on one node | `isSameRM` and `TMJOIN` work as on single node | Uneven load. One node failure hits all XA work of that client. Changes current balancing rules |
| F | Shared / replicated branch registry so any node can join | Real cross-node join | Big design: consistency, locking, backend connection ownership (the branch lives on a physical connection held by A). Very high risk |

### Opinion

- **B is the right first step.** It is the conservative XA answer: "I cannot
  join, so treat it as different". It turns a hard error into correct, if
  slower, behaviour.
- **E is worth an opt-in flag later** if users report lock waits or performance
  loss from separate branches.
- **C** only adds value combined with B, and only if we need a "same database"
  answer for metrics or logs. Skip for now.
- **D and F**: do not pursue.

### Also fix (cheap)

- Split the server error into "session not found on this server", "not XA",
  and "no XA resource". Include both session IDs and the server endpoint.
- Log the bound server of both sessions in the drivers on `isSameRM` failure.
- Add a multinode test: S1 on A, S2 on B, expect `false` (not an error).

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

- **R1 is the right fix** and is independent of `isSameRM`. It is what a normal
  XA resource does: recover returns Xids, commit/rollback on any connection
  completes them.
- Active (not prepared) branches on a dead node will be rolled back by the
  database when the physical connection drops. That is correct XA behaviour; no
  migration is needed.

## 6. Suggested plan

```mermaid
flowchart LR
    p1["1. Diagnostics<br/>split errors, log owners"] --> p2["2. Driver: false when<br/>bound servers differ<br/>(JDBC, ODBC, others)"]
    p2 --> p3["3. Server: recovery commit/rollback<br/>on registry miss (R1)"]
    p3 --> p4["4. Optional: XA node<br/>affinity flag (E)"]
```

1. Diagnostics (small, no behaviour change).
2. Option B in every driver that supports XA (JDBC, ODBC, and others with
   `isSameRM`), with a multinode test.
3. R1 with tests: prepare on A, kill A, recover + commit on B.
4. Only if needed: opt-in XA affinity.

## 7. Concerns

- **Lock waits with separate branches (option B).** Two branches of the same
  global transaction hitting the same rows may block each other. Most TMs
  already handle `isSameRM=false`, but some applications may see new waits.
- **R1 safety.** Committing an Xid the registry does not know must not race a
  live owner. Limit to `onePhase=false` and rely on the DB rejecting busy
  branches; verify per vendor.
- **Pass-through (non-pooled) mode** already calls the backend directly, so R1
  only changes the pooled path.
- **Session IDs vs bound server.** Option B needs each driver to know the bound
  server of *both* sessions. JDBC and ODBC already track it; check the other
  clients.
- **CI evidence.** The L9 failure is most likely cross-node placement, but
  logs did not print both owners. Step 1 removes that doubt.
- **DB2 L10 timeout** is a separate issue; do not attribute it to `isSameRM`.

## 8. Questions

1. Do we want `isSameRM=false` across nodes as the documented contract, or do we
   prefer XA node affinity (E) as the default?
2. Which transaction managers must we support (Narayana, Atomikos, Bitronix,
   MSDTC for ODBC)? Their reaction to `XAER_RMERR` on `isSameRM` differs.
3. For R1, should a registry miss on `commit` be allowed for every caller, or
   only for sessions opened for recovery?
4. Is a shared/durable registry (R2/R3/F) on the roadmap for other reasons? If
   not, we should state clearly that OJP relies on the database for XA
   durability.
