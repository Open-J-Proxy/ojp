# Extension benchmark protocol

This is a reproducible test setup; the shared-host results below are not acceptance results. Run on dedicated machines with
the same Java version, CPU limits, heap, GC, OJP settings, backend, dataset and client configuration.
Record the commit, plugin layout fingerprint, hardware, JVM flags and workload with every result.

## Build

With JDK 25, build the server, JDBC driver and experimental enhancer:

```bash
./mvnw -pl ojp-server,ojp-jdbc-driver,ojp-plugin-sql-enhancer -am package -DskipTests
VERSION=$(./mvnw -q -pl ojp-extension-api help:evaluate -Dexpression=project.version -DforceStdout)
mkdir -p target/extension-benchmark/classes target/extension-benchmark/libs
javac -cp "ojp-extension-api/target/ojp-extension-api-${VERSION}.jar" \
  -d target/extension-benchmark/classes scripts/extension-benchmark/BenchmarkPlugins.java
javac -d target/extension-benchmark/classes scripts/extension-benchmark/JdbcBenchmark.java
jar --create --file target/extension-benchmark/libs/benchmark-plugins.jar \
  -C target/extension-benchmark/classes benchmark \
  -C scripts/extension-benchmark META-INF
cp "ojp-plugin-sql-enhancer/target/ojp-plugin-sql-enhancer-${VERSION}.jar" target/extension-benchmark/libs/
./mvnw dependency:copy -Dartifact=com.h2database:h2:2.5.252 \
  -DoutputDirectory="$PWD/target/extension-benchmark/libs"
./mvnw dependency:copy -Dartifact=org.slf4j:slf4j-api:2.0.20 \
  -DoutputDirectory="$PWD/target/extension-benchmark"
```

For the pre-extension baseline, build the merge-base/main commit in a separate worktree and use
its server artifact with the same H2 driver, Java flags and client. Do not install the new
plugins in the baseline. Use a disposable database and isolated ports.

## Profiles

Start a fresh server for each profile. Set `ojp.libs.path` to the prepared `libs` directory and
select the plugin properties below as JVM `-D` options before `-jar`. No plugin is activated
merely because its JAR is present.

| Profile | Additional JVM options |
| --- | --- |
| Baseline | Pre-extension server; no plugins |
| No plugins | None |
| One no-op | `-Dojp.plugins=bench-1` |
| Five no-op | `-Dojp.plugins=bench-1,bench-2,bench-3,bench-4,bench-5` |
| Ten no-op | `-Dojp.plugins=bench-1,bench-2,bench-3,bench-4,bench-5,bench-6,bench-7,bench-8,bench-9,bench-10` |
| Enhancer disabled | `-Dojp.plugins=sql-enhancer -Dojp.plugin.sql-enhancer.enabled=false` |
| Enhancer enabled | `-Dojp.sql.enhancer.enabled=true -Dojp.sql.enhancer.mode=OPTIMIZE -Dojp.sql.enhancer.dialect=H2` |
| Rejection | `-Dojp.plugins=bench-reject` |

For example:

```bash
java -Dojp.libs.path="$PWD/target/extension-benchmark/libs" \
  -Dojp.plugins=bench-1 -jar "ojp-server/target/ojp-server-${VERSION}.jar"
```

Run the client from a separate process, for example:

```bash
java -cp "target/extension-benchmark/classes:ojp-jdbc-driver/target/ojp-jdbc-driver-${VERSION}.jar:target/extension-benchmark/slf4j-api-2.0.20.jar" \
  JdbcBenchmark 'jdbc:ojp[localhost:1059]_h2:mem:bench;DB_CLOSE_DELAY=-1' 8 30 120 true
```

Arguments are URL, client threads, warmup seconds, measurement seconds and whether to open/close
a connection on each operation. Set `OJP_BENCH_USER`, `OJP_BENCH_PASSWORD` and `OJP_BENCH_SQL`
as needed; the default query is `SELECT 1`. Use reconnect=true for the enhancer profile so requests
can reach its pre-session metadata boundary; also run reconnect=false to characterize long-lived
sessions. Connection setup and teardown are included in reconnect latency. The client prints total
successful and failed requests, throughput and p50/p95/p99 latency from the first million samples.
The rejection profile should report failures, not successful queries. Do not compare its error
latency as if it were database execution latency. For production-shaped workloads, repeat using
STRESSAR or the workload harness in the performance engineering guide.

For CPU and peak RSS, start each server using `/usr/bin/time -v` and record its output on exit.
For allocation and GC behavior, run with
`-XX:StartFlightRecording=filename=server.jfr,settings=profile,dumponexit=true`
and `-Xlog:gc*:file=server-gc.log`, then inspect JFR allocation events and GC pause/count/heap
statistics. Record process/container CPU and RSS throughout the run as well as peaks. Use the same
instrumentation on baseline and candidates. Run at least three independent repetitions per profile
after warmup, and publish all runs rather than only the best.

For an initial gate under a stable fixed workload, require the median no-plugin throughput to be
at least 97% of baseline, p95 and p99 latency at most 105% of baseline, and CPU, peak RSS, allocation
rate and total GC pause time at most 105% of baseline. Treat noisy runs whose variation exceeds the
threshold as inconclusive, not passing. Define separate workload-specific budgets for active plugins
and failure profiles before measurement.

## Exploratory no-plugin measurements

On 2026-11-30, baseline `173e4752` and extension commit `69bae710` were run alternately three
times on a shared Linux host (AMD EPYC 9V74, two available CPUs, Temurin 25.0.5.1). Server and
client were pinned to separate CPUs; the server used a 256-512 MiB heap, Serial GC, JFR `profile`
and GC logging. The same JDBC driver and in-memory H2 database were used for both servers.
Eight client threads used persistent connections and `SELECT 1`; each run had a 10-second warmup
and 30-second measurement. No requests failed.

CPU and peak RSS are server-process values including startup and warmup. Allocation is the sum of
JFR allocation-sample weights divided by process elapsed time, not an exact allocation counter.
GC counts and pause totals cover the server lifetime.

| Run | Requests/s | p50 / p95 / p99 ms | CPU | Peak RSS MiB | Estimated allocation MiB/s | GC pauses / ms |
| --- | ---: | --- | ---: | ---: | ---: | --- |
| Baseline 1 | 5839.87 | 1.057 / 3.528 / 6.801 | 90.7% | 339.3 | 196.7 | 146 / 1041.5 |
| No plugins 1 | 5673.13 | 1.066 / 3.727 / 7.067 | 91.5% | 322.0 | 197.6 | 141 / 933.3 |
| Baseline 2 | 5946.53 | 1.081 / 3.120 / 6.444 | 91.1% | 344.2 | 201.2 | 148 / 946.1 |
| No plugins 2 | 5533.20 | 1.116 / 3.645 / 7.229 | 92.1% | 322.6 | 190.9 | 139 / 921.7 |
| Baseline 3 | 5621.70 | 1.089 / 3.658 / 7.839 | 87.7% | 331.8 | 189.1 | 139 / 947.6 |
| No plugins 3 | 5823.57 | 1.081 / 3.323 / 6.745 | 91.8% | 323.9 | 199.1 | 146 / 962.0 |

These are **inconclusive**, not acceptance results: the host was shared, the runs were shorter than
the protocol above, and baseline p95 and p99 varied by more than 5% between repetitions.

## Longer shared-host measurements

The same setup was repeated with 30 seconds warmup and 120 seconds measurement per run. All
requests succeeded. CPU, RSS, allocation and GC measurements use the same definitions as above.

| Run | Requests/s | p50 / p95 / p99 ms | CPU | Peak RSS MiB | Estimated allocation MiB/s | GC pauses / ms |
| --- | ---: | --- | ---: | ---: | ---: | --- |
| Baseline 1 | 6981.83 | 1.012 / 1.423 / 5.025 | 90.9% | 618.9 | 290.0 | 736 / 5889.9 |
| No plugins 1 | 6693.73 | 1.040 / 1.506 / 5.485 | 92.4% | 603.6 | 278.9 | 704 / 6051.1 |
| Baseline 2 | 6881.10 | 1.047 / 1.467 / 4.650 | 93.2% | 604.0 | 287.0 | 729 / 5771.0 |
| No plugins 2 | 7033.76 | 1.025 / 1.429 / 4.357 | 94.5% | 601.4 | 296.5 | 748 / 6572.1 |
| Baseline 3 | 7054.32 | 1.024 / 1.421 / 4.103 | 94.0% | 612.5 | 288.7 | 734 / 6692.0 |
| No plugins 3 | 6887.75 | 1.044 / 1.451 / 4.517 | 94.2% | 596.8 | 287.3 | 724 / 6281.5 |

These results are also **inconclusive**: baseline p99 varied by more than 20% and the host was
shared. Active interceptors and enhancer profiles have not been measured. Repeat the protocol
on dedicated hardware before claiming the performance gate passes.
