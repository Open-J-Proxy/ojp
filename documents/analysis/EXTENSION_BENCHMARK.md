# Extension benchmark protocol

This is a reproducible test setup, not a performance result. Run on dedicated machines with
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
and failure profiles before measurement. No results have been measured for this implementation.
