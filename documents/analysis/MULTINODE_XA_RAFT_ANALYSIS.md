# RAFT and Multinode XA Ownership

## Purpose

This note considers RAFT as a future coordination option for XA branch
ownership. It does not change the current `isSameRM` behavior or claim that
RAFT is required for prepared-branch recovery.

The database remains the XA resource manager and authority for durable prepared
transactions. OJP servers own live connections and execution context. A cluster
may coordinate lightweight branch metadata, but cannot replicate or move a
JDBC connection.

Keep three concepts distinct:

| Concept | Meaning |
|---|---|
| RM identity | Which database XA domain a resource represents |
| Branch ownership | Which OJP server holds the live context for an active branch |
| Recovery | How a server completes a prepared branch after its original owner is lost |

## What RAFT could coordinate

A replicated registry could track a key such as `(resourceManagerId, Xid)` and
metadata such as owner server, branch state and ownership epoch. This could
help locate an owner for `TMJOIN`/`TMRESUME` and detect when recovery may be
needed. Use an RM identity that represents backend XA semantics; a connection
hash or OJP pool name is not sufficient evidence of RM identity.

RAFT would replicate metadata only. If S1 on A started a branch, a request to
join from S2 on B must still reach the live backend context on A, or otherwise
use a backend-supported join mechanism. Sharing an Xid record does not make
the branch joinable through B's separate physical connection. Drivers may
also restrict joining branches across physical connections.

Ownership changes need epochs and effective fencing. A partitioned former
owner must not continue issuing work after the cluster assigns ownership
elsewhere. RAFT consensus alone cannot fence an already-open database
connection; database-specific fencing, leases, or connection termination
would need design and verification.

## Options before RAFT

- **Keep node-scoped behavior for now:** the current server returns `false`
  when S2 is absent locally. This avoids claiming that a remote branch is
  joinable, but it can also classify a stale S2 as a different resource.
- **Client-side branch routing:** a client may remember `Xid → owner` and
  route `TMJOIN`/`TMRESUME` to that owner. This only works while the client
  knows the branch owner and cannot safely move the backend session.
- **Prepared-branch recovery:** a separate recovery executor can use a fresh
  XA resource and native `recover()` to complete an unknown prepared Xid where
  the database supports it. It does not repair RM comparison or active joins.

An RM descriptor can make resource identity explicit, but matching descriptors
alone must not return `true` unless OJP can also honor the resulting join on
the target server. Keep descriptor identity, branch routing and recovery as
separate decisions.

## Failure handling

| Branch state | Safe expectation |
|---|---|
| Active | Report owner failure; do not replay SQL elsewhere |
| Suspended | Physical connection state generally cannot be migrated |
| Ended, not prepared | Outcome/recovery depends on backend and owner state |
| Prepared | Another server may recover and complete it where backend support permits |
| Commit outcome unknown | Let the transaction manager reconcile; never blindly repeat |
| Committed or rolled back | Do not resurrect or complete again |

An Xid missing from a recovery scan is not proof of successful commit. It may
have been rolled back or never prepared. OJP must not choose commit or rollback
because an owner disappeared; the transaction manager supplies that decision.

## Recommendation

Prioritize validating a database-backed recovery executor using a fresh XA
resource and native `recover()` on supported backends. Separately define RM
identity and test current `isSameRM` behavior with target transaction
managers. Treat RAFT as a later solution for cluster-wide branch discovery,
ownership and routing—not as a prerequisite for prepared-Xid recovery.

Before implementing RAFT-backed XA ownership, prove the complete lifecycle:
start, end, suspend/resume, join, prepare, owner loss, recovery, fencing and
completion. Test partitions, leader changes, duplicate decisions and unknown
commit outcomes against each supported database and transaction manager. Do
not claim transparent failover for active work.
