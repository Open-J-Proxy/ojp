package benchmark;

import java.util.Map;
import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;

/** Sample delayed pass-through plugin for benchmarking the extension pipeline. */
public final class BenchmarkPlugins {
    private BenchmarkPlugins() { }

    public static final class Delay implements OjpPlugin, RequestInterceptor {
        public String id() { return "bench-delay"; }
        public String version() { return "1"; }
        public int apiMajorVersion() { return API_MAJOR_VERSION; }
        public void initialize(Map<String, String> config) { }
        public void shutdown() { }
        public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
            Thread.sleep(5L);
            chain.proceed();
        }
    }
}
