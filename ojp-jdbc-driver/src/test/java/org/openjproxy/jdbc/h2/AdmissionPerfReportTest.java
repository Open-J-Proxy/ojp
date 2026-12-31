package org.openjproxy.jdbc.h2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests the baseline comparison of {@link H2AdmissionPerformanceIntegrationTest}. */
class AdmissionPerfReportTest {

    private static final AdmissionPerfReport.Tolerances TOLERANCES =
            new AdmissionPerfReport.Tolerances(10, 15, 10, 2);

    private static AdmissionPerfReport report(double p95, double p99, double throughput, double rejectedPercent) {
        AdmissionPerfReport.Metrics metrics = new AdmissionPerfReport.Metrics();
        metrics.p95Ms = p95;
        metrics.p99Ms = p99;
        metrics.successPerSecond = throughput;
        metrics.rejectedPercent = rejectedPercent;
        AdmissionPerfReport report = new AdmissionPerfReport();
        report.settings.put("runs", "5");
        report.scenarios.add(new AdmissionPerfReport.Scenario("platform-16", List.of(metrics)));
        return report;
    }

    @Test
    void shouldAcceptChangesWithinTolerance() {
        AdmissionPerfReport baseline = report(10, 20, 1000, 1);

        assertTrue(report(10.9, 22.9, 901, 2.9).regressionsAgainst(baseline, TOLERANCES).isEmpty());
    }

    @Test
    void shouldReportEveryMetricBeyondTolerance() {
        List<String> failures = report(11.1, 23.1, 899, 3.1)
                .regressionsAgainst(report(10, 20, 1000, 1), TOLERANCES);

        assertEquals(4, failures.size(), failures.toString());
    }

    @Test
    void shouldFailWhenBaselineFileIsMissing(@TempDir Path directory) {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> AdmissionPerfReport.read(directory.resolve("missing.json")));

        assertTrue(error.getMessage().contains("does not exist"), error.getMessage());
    }

    @Test
    void shouldFailWhenRecordedBaselineHasDifferentSettings(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("baseline.json");
        report(10, 20, 1000, 1).write(file);
        AdmissionPerfReport baseline = AdmissionPerfReport.read(file);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> AdmissionPerfReport.requireSameSettings(Map.of("runs", "3"), baseline));

        assertTrue(error.getMessage().contains("runs: baseline=5, current=3"), error.getMessage());
    }
}
