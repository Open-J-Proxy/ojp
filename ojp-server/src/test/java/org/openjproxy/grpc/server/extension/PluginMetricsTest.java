package org.openjproxy.grpc.server.extension;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import org.junit.jupiter.api.Test;
import org.openjproxy.extension.RequestRejectedException;
import org.openjproxy.extension.SqlRequestContext;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PluginMetricsTest {
    @Test
    void recordsPluginOutcomesWithoutCountingDownstreamDatabaseFailures() throws Exception {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        try (SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build()) {
            PluginMetrics metrics = new PluginMetrics(OpenTelemetrySdk.builder().setMeterProvider(provider).build());
            SqlRequestContext sql = mock(SqlRequestContext.class);
            when(sql.effectiveSql()).thenReturn("select 1", "select 2", "select 1", "select 1");

            metrics.instrument("example", (context, chain) -> chain.proceed()).intercept(sql, () -> { });
            assertThrows(SQLException.class, () -> metrics.instrument("example", (context, chain) -> chain.proceed())
                    .intercept(sql, () -> { throw new SQLException("database error"); }));
            assertThrows(RequestRejectedException.class, () -> metrics.instrument("example", (context, chain) -> {
                throw new RequestRejectedException("rejected");
            }).intercept(sql, () -> { }));
            assertThrows(IllegalStateException.class, () -> metrics.instrument("example", (context, chain) -> {
                throw new IllegalStateException("plugin failure");
            }).intercept(sql, () -> { }));
            assertThrows(AssertionError.class, () -> metrics.instrument("example", (context, chain) -> {
                throw new AssertionError("plugin error");
            }).intercept(sql, () -> { }));
            assertThrows(AssertionError.class, () -> metrics.instrument("example", (context, chain) -> chain.proceed())
                    .intercept(sql, () -> { throw new AssertionError("downstream error"); }));

            assertEquals(6, value(reader, "ojp.plugin.invocations"));
            assertEquals(2, value(reader, "ojp.plugin.failures"));
            assertEquals(1, value(reader, "ojp.plugin.rejections"));
            assertEquals(1, value(reader, "ojp.plugin.sql.transformations"));
            assertTrue(reader.collectAllMetrics().stream().filter(metric -> metric.getName().equals("ojp.plugin.invocations"))
                    .flatMap(metric -> metric.getLongSumData().getPoints().stream())
                    .allMatch(point -> point.getAttributes().size() == 1
                            && "example".equals(point.getAttributes().get(AttributeKey.stringKey("plugin.id")))));
        }
    }

    private long value(InMemoryMetricReader reader, String name) {
        return reader.collectAllMetrics().stream().filter(metric -> metric.getName().equals(name))
                .flatMap(metric -> metric.getLongSumData().getPoints().stream())
                .mapToLong(LongPointData::getValue).sum();
    }
}
