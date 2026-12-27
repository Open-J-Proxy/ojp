# Optional LLM-assisted operations for OJP

**Status:** Analysis and proposal, not an implemented feature  
**Scope:** Let an operator optionally use a large language model (LLM), such as
Claude or a model available through OpenAI's API, to suggest or request a small
set of OJP actions when defined conditions occur.

## Summary and opinion

An LLM could help explain an unusual workload and suggest a response when, for
example, a service-level objective (SLO) is close to being missed. It might
suggest cancelling a particular long-running query or temporarily lowering a
pool limit. An SLO is a measurable target; an SLA is the agreement that may
include consequences for missing a target. OJP would need an operator-provided
signal to know whether the relevant target is actually at risk.

**My recommendation:** start with an optional, read-only advisor, then add
human-approved actions. Consider tightly limited automatic actions only after
measuring the advisor and building a separate, deterministic safety layer.
The model should never receive direct database, shell, or OJP administrator
credentials. It proposes; OJP checks and acts.

**Confidence: medium.** OJP already has useful telemetry, admission control,
slow-query segregation, and pool resizing primitives. However, safe
operator-initiated cancellation, trustworthy workload identity, a durable
action controller, and multi-node coordination need design and testing. An
LLM cannot reliably infer an application's business priorities from metrics.
The proposals and example values below are illustrative, not existing settings
or guarantees.

## What exists today and what is missing

| Area | Existing building block | Gap for this proposal |
|---|---|---|
| Observability | [Telemetry](../telemetry/README.md) describes pool, SQL execution, session, and circuit-breaker metrics. [`QueryPerformanceMonitor`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/QueryPerformanceMonitor.java) tracks execution history for classification. | Define fresh, scoped incident snapshots, active-operation identity and age, and an external SLO signal. Completed-query history alone cannot identify a currently running query to cancel. |
| Existing protection | [Slow-query segregation](../designs/SLOW_QUERY_SEGREGATION.md), admission control and circuit breakers already apply deterministic protection. | The advisor must complement these controls, not bypass or replace them. Decide which signals and controls are safe to expose. |
| Cancellation | JDBC clients can request `Statement.cancel()` through `CALL_CANCEL` in the [protocol](../../ojp-grpc-contract/proto/StatementService.proto) and [driver](../../ojp-jdbc-driver/src/main/java/org/openjproxy/jdbc/Statement.java). | This is not proof of a safe administrator API for selecting and cancelling any in-flight statement. Add and test ownership, race handling and driver-specific behavior before offering such an action. |
| Pool resizing | [`ConnectionPoolProvider`](../../ojp-datasource-api/src/main/java/org/openjproxy/datasource/ConnectionPoolProvider.java) exposes optional dynamic resizing; Hikari and DBCP implement it. OJP also resizes admission capacity in existing pool/cluster flows. | A temporary operator action needs supported-provider checks, coordination with admission and cluster rebalancing, expiry, recovery and an audit trail. XA and custom providers need separate capability checks. |
| Shared capacity | [`MultinodePoolCoordinator`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/MultinodePoolCoordinator.java) calculates per-node allocations. The [database-wide budget analysis](./DATABASE_TOTAL_CONNECTION_BUDGET_ANALYSIS.md) describes a separate proposed budget controller. | Per-pool controls do not establish a hard database-wide or cluster-wide budget. Do not claim or depend on one until it exists and is enforced. |

OJP is not necessarily aware of end-to-end application latency, contractual
SLA terms, business importance, or database load outside OJP. Those inputs need
an explicit, trusted source. They must not be invented by the model.

## Proposed shape

```text
OJP metrics + trusted external SLO alert
                  |
       deterministic trigger and cooldown
                  |
       bounded, redacted incident snapshot
                  |
       optional model provider adapter
                  |
       structured proposal (including "do nothing")
                  |
       deterministic policy + fresh-state checks
                  |
       human approval, or separately enabled automation
                  |
       narrow OJP action executor -> outcome and audit
```

Keep the model request off the query and connection-acquisition paths. A
background controller or separately deployed service could do this work; an
external controller reduces server dependencies but needs a secure management
interface. **Suggestion:** begin with a separate optional controller and a
read-only OJP snapshot interface. Decide the deployment boundary after a small
prototype; do not add a generic remote command interface.

### When to call the model

An operator defines per-service or per-datasource triggers. For example:

1. A trusted monitoring system reports that checkout's 5-minute p95 latency
   has exceeded 800 ms for 2 minutes, with at least 100 requests in the window.
2. OJP has fresh evidence of pool pressure or a long-running operation for the
   matching, authorized datasource.
3. There is no active incident request or cooldown for the same scope, and
   the configured call and cost budgets have not been exhausted.

This is an example, not a universal SLA calculation. Define the measurement
source, service-to-datasource mapping, time window, sample minimum and freshness
limit explicitly. For an approaching breach, use a separately defined and
validated error-budget or trend rule; do not ask the model to guess it. Missing
or stale data should suppress automatic action and be visible to operators.
Use hysteresis, deduplication and a cooldown so an alert storm does not create
an LLM call storm. Ordinary queries must never wait for the model.

### What the model receives

Send a small, versioned snapshot: incident ID and timestamp, scope aliases,
trigger and time window, aggregate latency/error/pool signals, relevant
existing control states, and a short list of eligible operation handles with
age and trusted workload class. Include allowed actions, operator instructions,
and explicit limits. State when data is missing. Fetch current state again before
acting; the snapshot is evidence, not an authorization token.

Default to **no SQL text, parameter values, result rows, connection strings,
usernames, credentials, or personal data**. Even query hashes, aliases and
metrics can reveal information or be linkable; classify them and use short-lived
opaque handles. If operators opt in to sharing additional context, require
explicit review, redaction, size limits and a documented retention policy.
Avoid raw prompts and responses in normal logs. Choose provider, region,
retention/training terms and network route according to the deployment's
privacy requirements; support private or self-hosted endpoints where feasible.

Treat all supplied text, including SQL comments, application labels, alerts
and model output, as untrusted. Do not let it override system policy. Store
operator-authored instructions separately with change control. Structured
output reduces ambiguity but does not make the model trustworthy.

### Provider and response contract

Use a small provider-neutral interface for submitting a bounded request and
receiving a typed response. Provider adapters can support different APIs rather
than assuming chat products are interchangeable. Pin a configured model and
version where possible; define authentication via a secret manager, TLS,
deadlines, token limits, retries, rate limits and cost budgets. Do not ship
API keys. Provider errors, refusal, malformed output, timeout or budget
exhaustion mean **no model-driven action**, with a visible reason. OJP's
existing protections continue independently.

Illustrative response, **not an existing API**:

```json
{
  "schema_version": 1,
  "incident_id": "inc-123",
  "action": "cancel_operation",
  "target_handle": "op-opaque-42",
  "reason": "A low-priority report is still running while checkout is under pressure.",
  "expires_at": "2026-12-13T21:06:00Z"
}
```

The allowlist could initially contain `no_action`, `recommend_investigation`,
`cancel_operation`, and `temporarily_limit_pool`. Each action has its own strict
schema and required fields. Reject unknown actions, fields, targets, expired
proposals, invalid values and responses for another incident. Never execute
free-form commands or SQL. A model's confidence score or explanation is not
proof that an action is safe.

## Example scenarios

### 1. Long-running report affects checkout

A 5-minute checkout SLO is breached. A trusted workload label marks a report as
best-effort, and its operation has been running for 12 minutes. The model
suggests cancelling that specific operation. A policy allows cancellation
only for that workload after 10 minutes, excludes protected transactions, and
requires an operator's approval. Before acting, OJP verifies that the same
operation is still running on the owning node and still meets the policy.

Cancellation is a request, not a promise of immediate termination. Depending
on the database and JDBC driver it may fail or arrive after completion. A
cancelled statement can fail the application request, affect transaction
state, require rollback, or leave cleanup work. Do not assume retry is safe,
especially for writes. Report attempted, confirmed, failed, already completed
and unknown outcomes separately. Do not automatically abort connections or
terminate database sessions as a fallback.

### 2. Temporarily reduce a pool

The database team reports overload, and a best-effort batch pool has a maximum
of 20. The model suggests a maximum of 15 for 10 minutes. A policy allows only
that pool, a minimum of 12, at most a 25% reduction, one change per cooldown,
and a maximum 10-minute lease. OJP checks the provider supports resizing,
coordinates admission capacity and any cluster rebalancing, records the old
and effective limits, and schedules expiry.

Lowering a maximum may **not** immediately close active connections, and it
may increase waits or hurt other work. It is not necessarily the right response
to a latency breach. Never interrupt active transactions merely to force the
new limit. Restore by recomputing from current operator configuration and
cluster allocation, not blindly writing the old value: an operator or another
controller may have changed it in the meantime. Persist the lease and reconcile
on restart; if safe reconciliation is impossible, stop automation and alert.
No automatic increase above the current authorized budget is permitted.

### 3. Recommend doing nothing

An SLO is close to its limit, but the only long operation is a protected
financial transaction and the database load signal is missing. The advisor
should recommend no action and explain the missing evidence. An operator can
investigate rather than sacrifice an important transaction based on a guess.

### 4. Suggest an operational investigation

Pool acquisition waits rise after a deployment, but the database is healthy.
The advisor suggests checking for leaked application sessions or a client-side
pool. It does not restart servers, change application settings or contact the
database. Such explanations may be useful even when no automatic action is
safe; validate them against actual deployment evidence.

## Safety and authorization requirements

- **Disabled by default:** no model calls, credentials, additional outbound
  traffic or changed query behavior unless explicitly enabled. Separate
  switches for advice, approvals and each automatic action; default to advice
  only. A kill switch prevents new actions immediately and lets temporary
  leases expire or be reconciled safely.
- **Deterministic authority:** operators configure allowed scopes, workload
  classes, actions, time windows, minimum/maximum limits, rates and protected
  resources. Policies override model instructions. Deny unknown identity,
  unsafe transaction state, unsupported provider and missing evidence.
- **Least privilege:** authenticated and authorized management endpoints, TLS,
  scoped service identities, separate read/propose/approve/execute permissions
  and tenant isolation. A model must not choose arbitrary resources, invoke
  tools directly, or widen its own policy.
- **Freshness and races:** use unique, non-reused operation identities bound to
  node, session and execution generation; revalidate identity, state, scope,
  policy version and deadline at execution. Approval must bind to the exact
  proposal, target, limits and expiry. Reject stale or changed proposals.
  Serialize conflicting actions and use idempotency keys; do not replay a
  previously approved action on a new operation.
- **Transactions:** initially exclude writes, unknown transaction state,
  critical workloads and XA branches from automated cancellation. XA prepare,
  recovery and ownership have special rules; see
  [multinode XA limitations](./MULTINODE_XA_LIMITATIONS_ANALYSIS.md).
  Even a read inside a transaction may have side effects or affect its state;
  SQL classification alone is not sufficient authorization.
- **Failure handling:** model/controller/network failures must not block OJP's
  normal operations. Bound queues, concurrency and retries. Surface action
  failures and uncertain outcomes; never silently report success. Existing
  circuit breakers and admission controls keep working without the LLM.
- **Audit:** record incident and policy version, source and timestamps of
  signals, model/provider version, redacted proposal and reason, validation
  result, approver or automation identity, action ID, before/after state,
  expiry and observed outcome. Restrict access and retention; never record
  secrets by default. Measure rejected proposals as well as accepted ones.

Multi-node automation needs one authoritative action owner or equivalent
fencing, durable leases and deduplication across nodes. Ownership changes,
partitions and retries must not create duplicate cancellations or conflicting
pool limits. Until that is proven, keep automatic actions disabled in
multi-node deployments. Similarly, do not claim a global database connection
limit from a temporary change to one OJP pool.

## Implementation and rollout

1. **Define policy and evidence.** Agree on SLO source and identity mapping,
   snapshot schema, data classification, operator roles, incident and action
   lifecycle, and a threat model. Inventory provider, database and XA support.
2. **Read-only advisor.** Build bounded background trigger, redacted snapshot,
   provider adapter and structured proposal validation. Include a deterministic
   mock provider for development. Produce explanations and audit records only;
   compare against simple threshold-based advice and measure latency, cost and
   usefulness.
3. **Human-approved actions.** Build an authenticated management surface,
   active-operation registry and narrowly scoped cancellation, plus temporary
   pool-limit leases where providers support them. Add revalidation, fencing,
   audit, expiry/restart recovery and outcome reporting before enabling each
   action. Start with one node and explicitly selected test workloads.
4. **Limited automation, if justified.** Opt in per action and workload after
   shadow-mode results and real-server tests. Use conservative bounds, an
   operator kill switch and alerts. Expand providers and multi-node support
   only after their separate safety gates pass.

Suggested acceptance checks:

- Disabled mode makes no provider calls and preserves existing behavior.
  Slow or unavailable providers cannot add latency to query execution.
- A fake provider exercises trigger thresholds, sample/freshness checks,
  deduplication, cooldown, call budgets and invalid or hostile responses.
  Check no secrets or raw SQL leave the approved boundary by default.
- For cancellation, real-server tests cover completion during approval,
  reused handles, concurrent cancel/close, unsupported and slow drivers,
  error propagation, transaction cleanup and protected/XA rejection.
- For pool limits, test provider capability and bounds, admission consistency,
  active connections above the new cap, concurrent operator or cluster changes,
  lease expiry, restart reconciliation, failure and rollback behavior.
- Exercise permission separation, tenant isolation, duplicate requests,
  partitions/failover and fencing before multi-node automation. Test provider
  outages and emergency disablement. Confirm audit outcomes match reality.
- In a representative workload, compare against existing OJP controls and a
  simple rules-only baseline: measure SLO impact, false or harmful actions,
  approval rate, cost and recovery time. Set acceptable thresholds with
  operators before a production rollout.

## Questions, concerns and suggestions

1. Which SLOs and trusted monitoring systems should supply triggers, and who
   owns the mapping from service to datasource and workload priority?
2. Which actions are valuable enough to justify automation? Would reliable
   deterministic rules already solve the first use cases more cheaply?
3. Who may approve a cancellation, and how should application owners declare
   critical, transactional or never-cancel workloads?
4. Which databases, JDBC drivers and pool providers must be certified first?
   What is the acceptable behavior when cancellation cannot be confirmed?
5. Should a temporary limit survive a controller restart or server restart?
   How should it interact with operator changes, failover and a future shared
   database budget? The lease design above recommends durable reconciliation,
   but the exact ownership and storage mechanism needs agreement.
6. Are external model services allowed to receive even anonymized operational
   data? What retention, regional and cost limits apply?
7. Can the team measure whether advice improves outcomes rather than merely
   sounding plausible? A wrong action can turn a slow incident into an outage.

**Bottom line:** use the model for interpretation and a bounded proposal, not
as the safety system. If we cannot identify the target, explain the impact,
enforce limits, and verify the outcome, the correct action is no action.
