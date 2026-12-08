# Using a Relational Database for OJP Node Messaging

## Question and recommendation

Could OJP servers communicate by writing messages to a shared database table
instead of relying on application clients to relay them or opening direct
connections to each other?

**Yes, as an optional server-to-server transport.** Each node would connect
directly to the same configured relational database, write messages there,
and regularly check for messages addressed to it. This can work even when no
application clients are connected and does not require direct connections
between OJP nodes. It does, however, add database connections, traffic,
configuration, and a shared dependency.

Start with a small proof of concept for low-volume, non-critical notifications.
Do not treat the table as a drop-in replacement for the existing messaging
proposal, a consensus algorithm, or a hard connection-budget controller.
The design below is a proposal, not implemented functionality or a decision
to change the existing default.

## Related work

- [Generic messaging analysis](./OJP_MESSAGING_PROTOCOL_ANALYSIS.md) and its
  [summary](./OJP_MESSAGING_PROTOCOL_SUMMARY.md) propose a generic envelope,
  client relay by default, and an optional direct mesh. Their proposed
  `MessagingService` is not implemented. This document explores a third,
  explicitly configured server-to-server path; it does not change those
  recommendations.
- [Consensus analysis](./OJP_CONSENSUS_ALGORITHM_ANALYSIS.md) discusses RAFT
  over relay and mesh, including the limits of consensus for pool
  rebalancing. A database channel needs a separate evaluation.
- [Database connection budget analysis](./DATABASE_TOTAL_CONNECTION_BUDGET_ANALYSIS.md#12-multi-node-concerns)
  identifies shared cluster state as a possible future approach.
  [Health voting and pool rebalancing](../multinode/health-voting-and-pool-rebalancing.md)
  describes the current client-reported health votes and their limitations.

## How it could work

The operator configures a cluster ID and a shared coordination database.
Every participating OJP server uses its own small, dedicated JDBC pool
to connect **directly** to that database, not through an OJP endpoint. The
coordination database could be separate from the application databases or
one of them, but all nodes in the same messaging cluster must reach the same
authoritative database and schema. An OJP server can serve multiple databases;
there is no automatic choice of a common one.

```text
OJP node A -- write message and recipients --> shared database
OJP node B <-- poll its pending messages ----- shared database
OJP node C <-- poll its pending messages ----- shared database
```

For example, A publishes a cache-invalidation notification to B and C:

1. A creates one message and a separate pending delivery for B and C in
   one database transaction. A reports publication success only after commit.
2. B and C each poll for their own pending deliveries. Each processes the
   message and records its own acknowledgement.
3. If B is temporarily unavailable, its delivery remains pending until it
   returns or the message expires. C's acknowledgement does not remove B's.
4. Background cleanup removes completed or expired messages and deliveries
   according to a configured retention policy.

The payload should reuse the proposed generic envelope where practical:
message ID, cluster ID, topic, sender, payload, creation time, expiry and
delivery mode. The database transport is for **servers**; notifications to
connected clients still need a separate server-to-client mechanism.

## Proposed data and delivery model

This is a conceptual model, not portable SQL or a finished schema:

| Record | Purpose |
|---|---|
| Message | One immutable envelope, keyed by cluster ID and message ID. |
| Delivery | One row per message and recipient node, with pending/acknowledged state. Index by cluster, recipient and state for polling. |
| Membership | Configured or registered node identities and their lifecycle, used to determine broadcast recipients. |

Point-to-point messages create one delivery. Broadcast creates one delivery
for every intended recipient, not one row that the first reader deletes.
Define explicitly whether the sender receives its own broadcast.
Publication and creation of all delivery rows must commit together, so a
partially created broadcast is never reported as successful.

For an initial durable mode, keep pending rows until acknowledgement or
expiry. Poll in bounded batches; retry transient failures with backoff and
jitter. Acknowledge only after the handler succeeds. If the handler fails,
leave the delivery pending, surface the error, and retry according to a
bounded policy. A poison message must raise an alert and have an explicit
operator-visible failure or expiry outcome; it must not block all other
messages indefinitely.

The resulting guarantee is **at least once only for the recorded recipients,
until expiry**, provided the database retains the committed data, the
recipient returns and successfully processes it before expiry, and retry
continues. A database outage can delay both publication and delivery. A
crash after handling but before acknowledgement causes a duplicate, so
handlers must be idempotent or persistently deduplicate by message ID.
Exactly-once effects are not guaranteed: a deduplication marker and an
external side effect can themselves be separated by a crash. For effects in
the same database, a transaction may combine the effect and marker; other
effects need their own idempotency or recovery mechanism.

If publication times out, the sender may not know whether it committed.
Retry with the **same** message ID and use a uniqueness constraint so the
original message and its original recipient set are returned rather than
created again. Reusing an ID with a different envelope must be rejected.
Report an uncertain result if the outcome cannot be established; do not
silently claim success. A separate best-effort mode could be added later,
but its loss and expiry behavior must be explicit.

### Membership, ordering and recovery

- A broadcast targets a **snapshot** of registered recipients, not every
  node that may ever join. Serialize membership changes with recipient
  selection and publication so a concurrent join or removal has a clear
  before-or-after result. A new node needs a separate state snapshot or
  reconciliation before it can rely on future messages.
- Give nodes stable, cluster-scoped identities. Define how a restarted node
  resumes its pending deliveries and how an intentionally removed node is
  drained or expires. Prevent two live processes using the same identity:
  use a database-backed ownership lease with a fencing generation checked
  on processing and acknowledgement, or otherwise reject concurrent
  ownership. An expired lease alone cannot stop a paused old process from
  performing external effects; those effects need their own fencing or
  idempotency.
- Do not use a single increasing message ID as a simple high-water mark.
  Transactions can commit out of ID order, so advancing past a not-yet-
  committed row could lose it. Query pending delivery rows instead.
- No global order or per-sender FIFO is guaranteed in this initial model:
  concurrent publishes, retries and slow handlers can reorder delivery.
  Consumers must tolerate that, or a later design must specify and enforce
  ordering, including recovery from missing or expired messages.
- Expired or removed-recipient deliveries may be lost by design. A node
  returning after expiry must reconcile state, not assume it saw all
  messages. Use database time for expiry and lease decisions, and define
  how maintenance and failover affect them.

## Comparison with existing proposals

| | Client relay | Direct mesh | Database channel |
|---|---|---|---|
| Node-to-node connections | None | Yes | None; each node connects to database |
| Needs connected application clients | Yes, to bridge nodes | No | No |
| Shared dependency | Bridging clients and their paths | Peer network paths | One authoritative database and its network paths |
| Retain messages through a publisher crash | Existing proposal: no | Existing proposal: no | Possible after a successful durable commit, within retention |
| Main cost | Relay traffic and client coverage | Peer connections and credentials | Polling, writes, storage, connections and DBA operations |

Unlike the existing zero-new-connection default, this option needs
additional database connections and configuration. It is not automatically
available just because OJP already connects to application databases.
An independent coordination database reduces coupling to an application
database, but is still an additional service to operate.

## Suitability for OJP use cases

- **Cache invalidation:** a reasonable first experiment when bounded delay
  and expiry are acceptable. A missed invalidation can leave stale data, so
  define cache TTL and recovery behavior; do not use this for correctness
  that requires immediate invalidation.
- **Pool health and budget changes:** messages can distribute observations
  or hints, but do not by themselves agree on allocations, revoke old
  allocations, or prevent a disconnected node from holding connections.
  Keep the database-side connection limit or fixed shares where a hard cap
  is required.
- **Leader election / RAFT:** not recommended for an initial rollout.
  Polling, writes and database failover can delay heartbeats and elections,
  and a shared database outage or partition can stop communication between
  otherwise healthy nodes. RAFT still needs its own durable state, quorum,
  membership and fencing rules. First establish whether its chosen library
  can use this transport and measure end-to-end tail latency under load and
  failover before selecting timeouts or claiming it is viable. A database
  lease is a different coordination design, not RAFT.
- **Server-to-client restart notices:** this channel does not reach clients;
  use the separately proposed server-to-client path.

## Operational and security costs

- **Load:** with N nodes polling every T seconds there are roughly N/T
  polls per second even when idle. At 10 nodes and a 500 ms interval, that
  is about 20 polls per second. One broadcast to 10 recipients adds one
  message insert, 10 delivery inserts and up to 10 acknowledgement updates,
  before retries and cleanup. Batch where safe and measure real database
  load and p95/p99 delivery latency; these counts are illustrative, not
  performance guarantees. Smaller intervals improve latency at greater cost.
- **Capacity:** reserve and cap coordination connections separately and
  include them in the database's total connection budget. Never route
  coordination through the OJP application pool being managed. Bound payload
  size, pending rows, retention and batch size. At capacity, reject
  publication with a visible error instead of silently dropping messages.
- **Database failure:** fail publication visibly; retry delivery after
  recovery within expiry. Do not silently switch transports: peers could
  disagree about which path and membership are authoritative. Dependent
  coordination features must define whether they stop or continue in a
  safe degraded mode. Database failover durability, replication lag and
  transaction isolation must be validated; a stale read replica is not an
  authoritative messaging database.
- **Access:** provision schema and migrations explicitly, use TLS and
  least-privilege credentials, restrict table access and never put
  credentials or sensitive SQL/data in messages or logs. A shared table
  alone does not authenticate the claimed sender: a node with write access
  may forge another node's ID. Use per-node database identities with
  enforced permissions or authenticated message signatures if sender
  identity matters. Scope all queries and keys by cluster to avoid accidental
  cross-cluster delivery; cluster IDs alone are not a security boundary.
- **Operations:** expose publish failures, pending count and oldest age,
  delivery latency, retries, expired messages, database connectivity and
  cleanup failures. Define schema upgrade, backup/restore, retention and
  recovery procedures. Restoring an old database snapshot can replay or lose
  messages and must trigger reconciliation rather than an assumed guarantee.
- **Portability:** OJP supports several JDBC databases. Transaction isolation,
  locking, binary types, upserts and time functions differ. Do not assume
  one vendor's SQL works everywhere. Start with one tested database and
  explicitly document support; add dialects only with integration tests.
  Vendor notifications such as PostgreSQL `LISTEN/NOTIFY` could later wake
  pollers, but the table remains the source of truth because notifications
  can be missed.

## Suggested implementation and validation

1. Agree on the first database, membership and expiry rules, security model,
   expected traffic and acceptable latency. Provision the schema and direct,
   bounded coordination connections as an opt-in feature.
2. Implement the message and per-recipient delivery records, transactional
   publish, polling, acknowledgement, retry, observable expiry and cleanup.
   Start with a low-volume idempotent server-to-server notification.
3. Test broadcast to multiple nodes, recipient restart, duplicate handling,
   uncertain publish retry, concurrent membership change, ID/commit
   reordering, expiration, capacity limits and two processes claiming the
   same node identity. Exercise database outages, failover and recovery,
   including failed cleanup and poison messages.
4. Benchmark idle polling, sustained broadcasts, database connections and
   end-to-end latency under normal load and failover. Compare the results
   with relay and mesh before expanding to other topics.
5. Evaluate consensus or strict budget enforcement separately, only after
   defining and testing their own safety, fencing and failure requirements.

Open decisions include whether membership is static or leased, how long an
offline node retains deliveries, which first database and isolation level
are supported, and what operators expect when the coordination database is
unavailable. These choices must be settled before implementation; none is
implied by simply having a messages table.
