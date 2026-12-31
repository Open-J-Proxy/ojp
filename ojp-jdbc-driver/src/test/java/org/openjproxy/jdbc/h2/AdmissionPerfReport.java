package org.openjproxy.jdbc.h2;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Results of {@link H2AdmissionPerformanceIntegrationTest}. The same JSON layout is used for
 * the results file and for the baseline file.
 */
class AdmissionPerfReport {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Everything that must be identical for two reports to be comparable. */
    Map<String, String> settings = new TreeMap<>();
    List<Scenario> scenarios = new ArrayList<>();

    static class Metrics {
        double p95Ms;
        double p99Ms;
        double successPerSecond;
        double rejected;
        double rejectedPercent;
        double otherErrors;
        double serverCpuMsPerSuccess;

        static Metrics average(List<Metrics> runs) {
            Metrics avg = new Metrics();
            for (Metrics run : runs) {
                avg.p95Ms += run.p95Ms / runs.size();
                avg.p99Ms += run.p99Ms / runs.size();
                avg.successPerSecond += run.successPerSecond / runs.size();
                avg.rejected += run.rejected / runs.size();
                avg.rejectedPercent += run.rejectedPercent / runs.size();
                avg.otherErrors += run.otherErrors / runs.size();
                avg.serverCpuMsPerSuccess += run.serverCpuMsPerSuccess / runs.size();
            }
            return avg;
        }
    }

    static class Scenario {
        String name;
        List<Metrics> runs;
        Metrics average;

        Scenario(String name, List<Metrics> runs) {
            this.name = name;
            this.runs = runs;
            this.average = Metrics.average(runs);
        }
    }

    static class Tolerances {
        final double p95Percent;
        final double p99Percent;
        final double throughputPercent;
        final double rejectionPoints;

        Tolerances(double p95Percent, double p99Percent, double throughputPercent, double rejectionPoints) {
            this.p95Percent = p95Percent;
            this.p99Percent = p99Percent;
            this.throughputPercent = throughputPercent;
            this.rejectionPoints = rejectionPoints;
        }
    }

    static AdmissionPerfReport read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("Comparison requested but baseline file does not exist: "
                    + file.toAbsolutePath() + ". Record one with -DadmissionPerf.recordBaseline=<file>.");
        }
        AdmissionPerfReport report = GSON.fromJson(
                Files.readString(file, StandardCharsets.UTF_8), AdmissionPerfReport.class);
        if (report == null || report.settings == null || report.scenarios == null) {
            throw new IllegalStateException("Baseline file is not an admission performance report: " + file);
        }
        return report;
    }

    void write(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Files.writeString(file, GSON.toJson(this), StandardCharsets.UTF_8);
    }

    /** Fails if the baseline was recorded with different settings or on a different machine. */
    static void requireSameSettings(Map<String, String> current, AdmissionPerfReport baseline) {
        List<String> differences = new ArrayList<>();
        TreeSet<String> keys = new TreeSet<>(current.keySet());
        keys.addAll(baseline.settings.keySet());
        for (String key : keys) {
            String now = current.get(key);
            String then = baseline.settings.get(key);
            if (!Objects.equals(now, then)) {
                differences.add(key + ": baseline=" + then + ", current=" + now);
            }
        }
        if (!differences.isEmpty()) {
            throw new IllegalStateException("Baseline settings differ, record a new baseline:\n  "
                    + String.join("\n  ", differences));
        }
    }

    /** Returns one message per metric that is worse than the baseline by more than its tolerance. */
    List<String> regressionsAgainst(AdmissionPerfReport baseline, Tolerances tolerances) {
        List<String> failures = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            Metrics now = scenario.average;
            Metrics then = baseline.scenarios.stream()
                    .filter(s -> s.name.equals(scenario.name))
                    .map(s -> s.average)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Baseline has no scenario " + scenario.name));
            check(failures, scenario.name, "p95 ms", now.p95Ms, then.p95Ms,
                    then.p95Ms * (1 + tolerances.p95Percent / 100), true);
            check(failures, scenario.name, "p99 ms", now.p99Ms, then.p99Ms,
                    then.p99Ms * (1 + tolerances.p99Percent / 100), true);
            check(failures, scenario.name, "successful req/s", now.successPerSecond, then.successPerSecond,
                    then.successPerSecond * (1 - tolerances.throughputPercent / 100), false);
            check(failures, scenario.name, "rejected %", now.rejectedPercent, then.rejectedPercent,
                    then.rejectedPercent + tolerances.rejectionPoints, true);
        }
        return failures;
    }

    private static void check(List<String> failures, String scenario, String metric,
                              double now, double baseline, double limit, boolean higherIsWorse) {
        if (higherIsWorse ? now > limit : now < limit) {
            failures.add(String.format(Locale.ROOT, "%s %s: %.3f, baseline %.3f, limit %.3f",
                    scenario, metric, now, baseline, limit));
        }
    }

    String summaryTable() {
        StringBuilder table = new StringBuilder(String.format(Locale.ROOT,
                "%n%-14s %-4s %9s %9s %10s %10s %8s %7s %12s%n",
                "scenario", "run", "p95 ms", "p99 ms", "ok req/s", "rejected", "rej %", "errors", "cpu ms/ok"));
        for (Scenario scenario : scenarios) {
            for (int i = 0; i < scenario.runs.size(); i++) {
                appendRow(table, scenario.name, String.valueOf(i + 1), scenario.runs.get(i));
            }
            appendRow(table, scenario.name, "avg", scenario.average);
        }
        return table.toString();
    }

    private static void appendRow(StringBuilder table, String name, String run, Metrics m) {
        table.append(String.format(Locale.ROOT, "%-14s %-4s %9.3f %9.3f %10.1f %10.1f %8.3f %7.0f %12.4f%n",
                name, run, m.p95Ms, m.p99Ms, m.successPerSecond, m.rejected, m.rejectedPercent,
                m.otherErrors, m.serverCpuMsPerSuccess));
    }
}
