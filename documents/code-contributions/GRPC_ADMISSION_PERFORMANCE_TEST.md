# gRPC admission performance test

`H2AdmissionPerformanceIntegrationTest` (in `ojp-jdbc-driver`) detects performance degradation in
gRPC admission. It is opt-in and only compares runs made on the same machine.

## Running it

It needs Java 25+ and takes about 7 minutes. From the repository root:

```bash
./mvnw clean install -DskipTests -Dgpg.skip=true   # the test runs the server jar built here
bash ojp-server/download-drivers.sh ojp-server/ojp-libs

# 1. Record a baseline on the unchanged code
./mvnw test -pl ojp-jdbc-driver -Dtest=H2AdmissionPerformanceIntegrationTest \
  -DenableAdmissionPerfTest=true -DadmissionPerf.recordBaseline=$HOME/admission-baseline.json

# 2. Apply your change, rebuild (first command above), then compare
./mvnw test -pl ojp-jdbc-driver -Dtest=H2AdmissionPerformanceIntegrationTest \
  -DenableAdmissionPerfTest=true -DadmissionPerf.baseline=$HOME/admission-baseline.json
```

Use absolute paths; relative ones resolve against `ojp-jdbc-driver/`. The test fails if the server
jar is older than the server sources. Run it on an otherwise idle machine.

## What it does

For platform and virtual thread mode (`ojp.server.virtualThreads.enabled`) it starts a server in a
separate JVM with `maxConcurrentRequests=32`, `threadPoolSize=64` and a 512 MB heap. Telemetry, slow
query segregation and client throttling are off; the pool (100) and admission queue are large enough
that only the global cap rejects requests. The cap admits 31 queries at once because one permit is
reserved for session termination.

The load is **open loop**: each client sends at a fixed schedule (100 requests/s per client),
independent of response times, and latency is measured from the time a request was due. 16, 24 and
48 is the number of open connections. Each scenario has one discarded warm-up and 5 runs of 10 s, each
on fresh connections.

A request is one `executeQuery` plus closing its result set (two RPCs). It counts as rejected if
either returns `RESOURCE_EXHAUSTED`. Any other error fails the test.

## Output

A summary table is printed and `target/admission-perf-results.json` holds the settings, every run and
the averages. Server logs are in `target/admission-perf-server-{platform,virtual}.log`.

## Pass/fail

Averages are compared per scenario. The test fails if the baseline is missing, or if it was recorded
with different settings, Java version, operating system, processor count or host.

| Metric | Fails when | Property (`-D`) | Default |
|---|---|---|---|
| p95 latency | higher by more than | `admissionPerf.tolerance.p95Percent` | 75 |
| p99 latency | higher by more than | `admissionPerf.tolerance.p99Percent` | 50 |
| successful req/s | lower by more than | `admissionPerf.tolerance.throughputPercent` | 10 |
| rejection rate | higher by more than (percentage points) | `admissionPerf.tolerance.rejectionPoints` | 2 |

Server CPU time per successful request is reported only.

Because the load is open loop, throughput equals the offered rate while the server keeps up. It only
drops when the server falls behind or rejects more.

## Natural variation

Seven full runs of unchanged code on a 2 CPU, 7 GB Linux VM with JDK 27, with the load generator on
the same machine. Each value is the lowest and highest 5-run average:

| Scenario | p95 ms | p99 ms | rejected % |
|---|---|---|---|
| platform-16 | 2.53 - 3.51 | 7.81 - 11.28 | 0 |
| platform-24 | 0.74 - 1.39 | 7.43 - 10.73 | 0 |
| platform-48 | 2.64 - 3.54 | 13.12 - 16.30 | 1.16 - 1.30 |
| virtual-16 | 1.07 - 5.79 | 5.19 - 40.42 | 0 |
| virtual-24 | 0.70 - 1.02 | 8.08 - 9.58 | 0 |
| virtual-48 | 2.61 - 5.97 | 14.44 - 25.95 | 1.24 - 1.57 |

Throughput varied by at most 0.4% and CPU time per request by about 6%.

The initial tolerances of p95 +10% and p99 +15% would have failed unchanged code, so the latency
defaults were widened. **False failures are still possible.** In two of the seven runs a single
stalled 10 s run multiplied a scenario average (`virtual-16`, `virtual-48`), and one of those failed
a comparison of unchanged code. When latency fails, look at the per-run values: if only one run is
high, run the comparison again. Do not use a run with such an outlier as a baseline. The test catches
large latency regressions, not small ones. Measure your own machine before tightening.

## Options

| Property | Default |
|---|---|
| `admissionPerf.ratePerClient` | 100 |
| `admissionPerf.warmupSeconds` / `runSeconds` / `runs` | 10 / 10 / 5 |
| `admissionPerf.resultsFile` | `target/admission-perf-results.json` |
| `admissionPerf.driversPath` | `ojp-server/ojp-libs` |
| `admissionPerf.clientLogLevel` | `off` |

## Limitations found while building the test

- The server keeps every result set until its session closes, even after the client closes it. With
  long-lived connections this exhausted the 512 MB heap within minutes, so connections are reopened
  for each run. Keep this in mind when increasing `runSeconds` or `ratePerClient`.
- With `ojp.redistribution.enabled` (the default), a server at its cap can reject the driver's health
  check, after which the driver marks it down and fails requests. The test disables redistribution.
