package external;

import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.SqlRequestContext;

import java.util.Map;

public final class ExternalRewritePlugin implements OjpPlugin, RequestInterceptor {
    public String id() {
        return "external-rewrite";
    }

    public String version() {
        return "1";
    }

    public int apiMajorVersion() {
        return API_MAJOR_VERSION;
    }

    public void initialize(Map<String, String> configuration) {
    }

    public void shutdown() {
    }

    public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
        SqlRequestContext sql = (SqlRequestContext) context;
        if (sql.originalSql().equals("select 1")) {
            sql.replaceSql("select 2");
        }
        chain.proceed();
    }
}
