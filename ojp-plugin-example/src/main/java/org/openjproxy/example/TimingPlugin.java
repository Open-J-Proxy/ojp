package org.openjproxy.example;

import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;

import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counts requests and accumulated execution time without recording SQL or parameters.
 */
public final class TimingPlugin implements OjpPlugin, RequestInterceptor {
    private static final System.Logger logger = System.getLogger(TimingPlugin.class.getName());
    private final LongAdder invocations = new LongAdder();
    private final LongAdder elapsedNanos = new LongAdder();

    @Override
    public String id() {
        return "example-timing";
    }

    @Override
    public String version() {
        return "1.0";
    }

    @Override
    public int apiMajorVersion() {
        return API_MAJOR_VERSION;
    }

    @Override
    public void initialize(Map<String, String> configuration) {
        if (!configuration.isEmpty()) {
            throw new IllegalArgumentException("The timing plugin does not accept configuration");
        }
    }

    @Override
    public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
        long start = System.nanoTime();
        try {
            chain.proceed();
        } finally {
            invocations.increment();
            elapsedNanos.add(System.nanoTime() - start);
        }
    }

    @Override
    public void shutdown() {
        logger.log(System.Logger.Level.INFO, "Timing plugin: {0} requests, {1} total nanoseconds",
                invocations.sum(), elapsedNanos.sum());
    }
}
