package benchmark;

import java.util.Map;
import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;

/** Sample no-op plugin for benchmarking the extension pipeline. */
public final class BenchmarkPlugins {
    private BenchmarkPlugins() { }

    public static final class Noop implements OjpPlugin, RequestInterceptor {
        public String id() { return "bench-noop"; }
        public String version() { return "1"; }
        public int apiMajorVersion() { return API_MAJOR_VERSION; }
        public void initialize(Map<String, String> config) { }
        public void shutdown() { }
        public void intercept(RequestContext context, InterceptorChain chain) throws Exception { chain.proceed(); }
    }
}
