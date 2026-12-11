package external;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.SqlRequestContext;

public final class CaptureSqlPlugin implements OjpPlugin, RequestInterceptor {
    private Path output;
    public String id() { return "sql-capture"; }
    public String version() { return "1"; }
    public int apiMajorVersion() { return API_MAJOR_VERSION; }
    public void initialize(Map<String, String> config) { output = Path.of(config.get("output")); }
    public void shutdown() { }
    public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
        if (context instanceof SqlRequestContext && "QUERY".equals(context.requestType())) {
            Files.writeString(output, ((SqlRequestContext) context).effectiveSql());
        }
        chain.proceed();
    }
}
