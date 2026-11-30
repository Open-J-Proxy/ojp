package benchmark;

import java.util.Map;
import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.RequestRejectedException;

/** Separate provider classes allow the normal manager to configure chains of different lengths. */
public final class BenchmarkPlugins {
    private BenchmarkPlugins() { }

    public abstract static class Noop implements OjpPlugin, RequestInterceptor {
        public String version() { return "1"; }
        public int apiMajorVersion() { return API_MAJOR_VERSION; }
        public void initialize(Map<String, String> config) { }
        public void shutdown() { }
        public void intercept(RequestContext context, InterceptorChain chain) throws Exception { chain.proceed(); }
    }

    public static final class One extends Noop { public String id() { return "bench-1"; } }
    public static final class Two extends Noop { public String id() { return "bench-2"; } }
    public static final class Three extends Noop { public String id() { return "bench-3"; } }
    public static final class Four extends Noop { public String id() { return "bench-4"; } }
    public static final class Five extends Noop { public String id() { return "bench-5"; } }
    public static final class Six extends Noop { public String id() { return "bench-6"; } }
    public static final class Seven extends Noop { public String id() { return "bench-7"; } }
    public static final class Eight extends Noop { public String id() { return "bench-8"; } }
    public static final class Nine extends Noop { public String id() { return "bench-9"; } }
    public static final class Ten extends Noop { public String id() { return "bench-10"; } }

    public static final class Reject extends Noop {
        public String id() { return "bench-reject"; }
        public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
            throw new RequestRejectedException("benchmark rejection");
        }
    }
}
