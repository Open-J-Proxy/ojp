package org.openjproxy.grpc.server.extension;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.RequestRejectedException;
import org.openjproxy.extension.SqlRequestContext;

/** Bounded-cardinality metrics for configured interceptors. */
final class PluginMetrics {
    private final LongCounter invocations;
    private final LongCounter failures;
    private final LongCounter rejections;
    private final LongCounter transformations;
    private final DoubleHistogram duration;

    PluginMetrics(OpenTelemetry telemetry) {
        Meter meter = telemetry.getMeter("ojp.plugins");
        invocations = meter.counterBuilder("ojp.plugin.invocations").build();
        failures = meter.counterBuilder("ojp.plugin.failures").build();
        rejections = meter.counterBuilder("ojp.plugin.rejections").build();
        transformations = meter.counterBuilder("ojp.plugin.sql.transformations").build();
        duration = meter.histogramBuilder("ojp.plugin.duration").setUnit("ms")
                .setDescription("Interceptor duration including downstream processing").build();
    }

    RequestInterceptor instrument(String id, RequestInterceptor interceptor) {
        Attributes attributes = Attributes.of(AttributeKey.stringKey("plugin.id"), id);
        return (context, chain) -> {
            long start = System.nanoTime();
            invocations.add(1, attributes);
            SqlRequestContext sql = context instanceof SqlRequestContext ? (SqlRequestContext) context : null;
            String originalEffectiveSql = sql == null ? null : sql.effectiveSql();
            Throwable[] downstreamFailure = new Throwable[1];
            boolean[] continued = new boolean[1];
            try {
                interceptor.intercept(context, () -> {
                    if (!continued[0] && sql != null && !originalEffectiveSql.equals(sql.effectiveSql())) {
                        transformations.add(1, attributes);
                    }
                    continued[0] = true;
                    try {
                        chain.proceed();
                    } catch (Exception | Error exception) {
                        downstreamFailure[0] = exception;
                        throw exception;
                    }
                });
                if (!continued[0]) {
                    failures.add(1, attributes);
                }
            } catch (RequestRejectedException rejection) {
                if (rejection != downstreamFailure[0]) {
                    if (continued[0]) {
                        failures.add(1, attributes);
                    } else {
                        rejections.add(1, attributes);
                    }
                }
                throw rejection;
            } catch (Exception exception) {
                if (exception != downstreamFailure[0]) {
                    failures.add(1, attributes);
                }
                throw exception;
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Error error) {
                if (error != downstreamFailure[0]) {
                    failures.add(1, attributes);
                }
                throw error;
            } finally {
                duration.record((System.nanoTime() - start) / 1_000_000.0, attributes);
            }
        };
    }
}
