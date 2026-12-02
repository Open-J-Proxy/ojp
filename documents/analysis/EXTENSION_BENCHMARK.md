# Measuring extension performance

This guide measures how OJP extensions affect throughput, latency and resource use. It compares OJP
before extensions, OJP with no plugins, chains of no-op plugins, the SQL enhancer and a rejecting
plugin. Use it to assess extension overhead and the cost of selected plugins—not to test whether a
plugin works correctly. Test plugin behavior separately.

The measurements below are exploratory, not acceptance results. For a useful comparison, run on
dedicated machines and keep the Java version, CPU limits, heap, garbage collector, OJP settings,
database, dataset and client settings the same. Record the commit, plugin layout fingerprint,
hardware, JVM flags and workload for every run.

## Build

Use JDK 25 to build the server, JDBC driver and experimental enhancer, then prepare the benchmark
plugins and client:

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

To create the baseline, build the main/merge-base commit in a separate worktree and use its server
with the same H2 driver, Java flags and client. Do not add the new plugins to the baseline. Use a
disposable database and separate ports.

## Choose a server profile

There are two separate parts to each run:

- The **client workload** is the SQL and connection activity sent to OJP. Keep it the same when
  comparing profiles.
- The **server profile** is which plugins OJP runs while handling that workload. Start a fresh
  server for each profile.

`bench-1` through `bench-10` are IDs for ten tiny, benchmark-only plugins in
`scripts/extension-benchmark/BenchmarkPlugins.java`. Each one is a no-op interceptor: it passes
the request to the next plugin without changing the SQL. They are plugins, not workloads. Selecting
five IDs runs five no-op plugins in a chain, so you can measure the overhead of adding extensions.
`bench-reject` is a separate test plugin that rejects every request; it is not a successful-query
workload.

Set `ojp.libs.path` to the prepared `libs` directory. Add the selected profile's JVM `-D` options
before `-jar`. A plugin JAR is not activated unless its ID is selected.

| Server profile | Plugins selected for this run |
| --- | --- |
| Baseline | Pre-extension server; no plugins |
| No plugins | No plugin IDs selected |
| One no-op plugin | `-Dojp.plugins=bench-1` |
| Five no-op plugins | `-Dojp.plugins=bench-1,bench-2,bench-3,bench-4,bench-5` |
| Ten no-op plugins | `-Dojp.plugins=bench-1,bench-2,bench-3,bench-4,bench-5,bench-6,bench-7,bench-8,bench-9,bench-10` |
| Enhancer disabled | `-Dojp.plugins=sql-enhancer -Dojp.plugin.sql-enhancer.enabled=false` |
| Enhancer enabled | `-Dojp.sql.enhancer.enabled=true -Dojp.sql.enhancer.mode=OPTIMIZE -Dojp.sql.enhancer.dialect=H2` |
| Rejection test | `-Dojp.plugins=bench-reject` |

For example:

```bash
java -Dojp.libs.path="$PWD/target/extension-benchmark/libs" \
  -Dojp.plugins=bench-1 -jar "ojp-server/target/ojp-server-${VERSION}.jar"
```

This starts the server with one no-op plugin. Run the same client workload, in a separate process,
for each server profile:

```bash
java -cp "target/extension-benchmark/classes:ojp-jdbc-driver/target/ojp-jdbc-driver-${VERSION}.jar:target/extension-benchmark/slf4j-api-2.0.20.jar" \
  JdbcBenchmark 'jdbc:ojp[localhost:1059]_h2:mem:bench;DB_CLOSE_DELAY=-1' 8 30 120 true
```

The five client arguments are:

1. JDBC URL
2. Number of client threads (`8` in this example)
3. Warmup duration in seconds (`30`)
4. Measurement duration in seconds (`120`)
5. Whether to open and close a connection for each operation (`true`)

Keep these arguments and the SQL the same when comparing server profiles. Set
`OJP_BENCH_USER`, `OJP_BENCH_PASSWORD` and `OJP_BENCH_SQL` if needed; the default query is
`SELECT 1`.

For the enhancer profile, use `reconnect=true` so each operation opens a fresh OJP session and
exercises the enhancer's metadata check. Also run with `reconnect=false` to measure long-lived
sessions. Reconnect latency includes opening and closing the connection. The client reports
successful and failed requests, throughput, and p50/p95/p99 latency for up to one million samples.

The rejection profile should produce failures. Its error latency is not query execution latency, so
do not compare it with successful query profiles. For workloads closer to production, use STRESSAR
or the workload harness in the performance engineering guide.

Measure CPU and peak memory (RSS) by starting each server with `/usr/bin/time -v` and saving its
output. To measure allocations and garbage collection, add
`-XX:StartFlightRecording=filename=server.jfr,settings=profile,dumponexit=true` and
`-Xlog:gc*:file=server-gc.log`; then inspect JFR allocation samples and GC statistics. Track CPU
and RSS during each run, not only at the end. Use the same measurements for the baseline and every
profile. After warmup, run each profile at least three times and publish every result.

For an initial performance gate with a stable workload, compare the median results. No-plugin
throughput must be at least 97% of baseline. p95 and p99 latency, CPU, peak RSS, allocation rate
and total GC pause time must each be no more than 105% of baseline. If run-to-run variation is
larger than these limits, the result is inconclusive, not a pass. Set separate budgets for active
plugins and rejection tests before running them.

## Exploratory no-plugin measurements

On 2026-11-30, baseline `173e4752` and extension commit `69bae710` were each run three times,
alternating on a shared Linux host (AMD EPYC 9V74, two available CPUs, Temurin 25.0.5.1). The
server and client used separate CPUs. The server used a 256–512 MiB heap, Serial GC, JFR `profile`
and GC logging. Both used the same JDBC driver and in-memory H2 database. Eight client threads
used persistent connections and `SELECT 1`; each run had a 10-second warmup and a 30-second
measurement. No requests failed.

CPU and peak RSS cover the server process, including startup and warmup. Estimated allocation is
the JFR allocation-sample weight divided by process runtime; it is not an exact count. GC counts
and pause totals cover the server's full lifetime.

| Run | Requests/s | p50 / p95 / p99 ms | CPU | Peak RSS MiB | Estimated allocation MiB/s | GC pauses / ms |
| --- | ---: | --- | ---: | ---: | ---: | --- |
| Baseline 1 | 5839.87 | 1.057 / 3.528 / 6.801 | 90.7% | 339.3 | 196.7 | 146 / 1041.5 |
| No plugins 1 | 5673.13 | 1.066 / 3.727 / 7.067 | 91.5% | 322.0 | 197.6 | 141 / 933.3 |
| Baseline 2 | 5946.53 | 1.081 / 3.120 / 6.444 | 91.1% | 344.2 | 201.2 | 148 / 946.1 |
| No plugins 2 | 5533.20 | 1.116 / 3.645 / 7.229 | 92.1% | 322.6 | 190.9 | 139 / 921.7 |
| Baseline 3 | 5621.70 | 1.089 / 3.658 / 7.839 | 87.7% | 331.8 | 189.1 | 139 / 947.6 |
| No plugins 3 | 5823.57 | 1.081 / 3.323 / 6.745 | 91.8% | 323.9 | 199.1 | 146 / 962.0 |

These results are **inconclusive**, not acceptance results. The host was shared, the runs were
shorter than the protocol above, and baseline p95 and p99 varied by more than 5% between runs.

## Longer shared-host measurements

The same setup was repeated with a 30-second warmup and 120-second measurement per run. All
requests succeeded. CPU, RSS, allocation and GC measurements use the same definitions as above.

| Run | Requests/s | p50 / p95 / p99 ms | CPU | Peak RSS MiB | Estimated allocation MiB/s | GC pauses / ms |
| --- | ---: | --- | ---: | ---: | ---: | --- |
| Baseline 1 | 6981.83 | 1.012 / 1.423 / 5.025 | 90.9% | 618.9 | 290.0 | 736 / 5889.9 |
| No plugins 1 | 6693.73 | 1.040 / 1.506 / 5.485 | 92.4% | 603.6 | 278.9 | 704 / 6051.1 |
| Baseline 2 | 6881.10 | 1.047 / 1.467 / 4.650 | 93.2% | 604.0 | 287.0 | 729 / 5771.0 |
| No plugins 2 | 7033.76 | 1.025 / 1.429 / 4.357 | 94.5% | 601.4 | 296.5 | 748 / 6572.1 |
| Baseline 3 | 7054.32 | 1.024 / 1.421 / 4.103 | 94.0% | 612.5 | 288.7 | 734 / 6692.0 |
| No plugins 3 | 6887.75 | 1.044 / 1.451 / 4.517 | 94.2% | 596.8 | 287.3 | 724 / 6281.5 |

These results are also **inconclusive**: baseline p99 varied by more than 20%, and the host was
shared. Active interceptors and enhancer profiles have not been measured. Run the protocol on
dedicated hardware before claiming the performance gate passes.
