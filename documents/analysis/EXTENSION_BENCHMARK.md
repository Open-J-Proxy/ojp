# Measuring extension performance

This guide helps plugin developers compare the same OJP workload with their plugin disabled and
enabled. The difference shows the plugin's performance impact. It does not test whether the plugin
works correctly; test that separately.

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

## Compare without and with your plugin

Use the same client workload for both runs. The workload is the SQL, client thread count,
connection behavior and run duration. Start a fresh server for each run, using the same OJP
settings and database.

**Run 1: plugin disabled.** Keep the plugin JAR in `ojp.libs.path` if you want, but do not select
it in `ojp.plugins`. No plugin is activated just because its JAR is present:

```bash
java -Dojp.libs.path="$PWD/target/extension-benchmark/libs" \
  -jar "ojp-server/target/ojp-server-${VERSION}.jar"
```

**Run 2: plugin enabled.** Select your plugin by its configured ID using `-Dojp.plugins`. For
example, the benchmark's sample delayed pass-through plugin has ID `bench-delay`:

```bash
java -Dojp.libs.path="$PWD/target/extension-benchmark/libs" \
  -Dojp.plugins=bench-delay -jar "ojp-server/target/ojp-server-${VERSION}.jar"
```

This sample waits 5 ms before passing each request along. That artificial delay makes the added
latency visible in the benchmark output; it is not a model of real plugin work. To measure your
plugin instead, put its JAR in the server's `ojp.libs.path` directory and replace `bench-delay`
with your plugin's ID. Run once without that ID and once with it selected.

Run the client in a separate process against each server, using the same command and SQL:

```bash
java -cp "target/extension-benchmark/classes:ojp-jdbc-driver/target/ojp-jdbc-driver-${VERSION}.jar:target/extension-benchmark/slf4j-api-2.0.20.jar" \
  JdbcBenchmark 'jdbc:ojp[localhost:1059]_h2:mem:bench;DB_CLOSE_DELAY=-1' 8 30 120 true
```

For example, the run without `-Dojp.plugins=bench-delay` should have lower latency than the run
with it. The benchmark reports successful requests, throughput and p50/p95/p99 latency for each
run; with this sample, latency should increase by about 5 ms per request. Treat that as a check
that the comparison is wired correctly, not as a performance result for your plugin.

The five client arguments are:

1. JDBC URL
2. Number of client threads (`8` in this example)
3. Warmup duration in seconds (`30`)
4. Measurement duration in seconds (`120`)
5. Whether to open and close a connection for each operation (`true`)

Keep these arguments and the SQL the same when comparing server profiles. Set
`OJP_BENCH_USER`, `OJP_BENCH_PASSWORD` and `OJP_BENCH_SQL` if needed; the default query is
`SELECT 1`.

For plugins that inspect metadata before a session starts, run with `reconnect=true` so each
operation opens a fresh session; also run `reconnect=false` to measure long-lived sessions.
Reconnect latency includes opening and closing the connection. The client retains up to one
million latency samples.

For workloads closer to production, use [STRESSAR](https://github.com/rrobetti/stressar) or the
workload harness in the performance engineering guide.

Measure CPU and peak memory (RSS) by starting each server with `/usr/bin/time -v` and saving its
output. To measure allocations and garbage collection, add
`-XX:StartFlightRecording=filename=server.jfr,settings=profile,dumponexit=true` and
`-Xlog:gc*:file=server-gc.log`; then inspect JFR allocation samples and GC statistics. Track CPU
and RSS during each run, not only at the end. Use the same measurements for the baseline and every
profile. After warmup, run each profile at least three times and publish every result.

For an initial performance gate with a stable workload, compare the median results. No-plugin
throughput must be at least 97% of baseline. p95 and p99 latency, CPU, peak RSS, allocation rate
and total GC pause time must each be no more than 105% of baseline. If run-to-run variation is
larger than these limits, the result is inconclusive, not a pass. Set a separate performance
budget for each active plugin before measuring it.

Earlier shared-host runs compared the server with no plugins against an older baseline. They did
not measure an active plugin, and run-to-run variation made them inconclusive, so their tables are
omitted. Use the procedure above to measure your plugin on dedicated hardware.
