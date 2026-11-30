package external;

import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.SqlRequestContext;
import org.openjproxy.extension.SessionLifecycleEvent;
import org.openjproxy.extension.SessionLifecycleListener;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;

public final class ExternalRewritePlugin implements OjpPlugin, RequestInterceptor, SessionLifecycleListener {
    private Path events;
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
        events = Path.of(configuration.get("events"));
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

    public synchronized void onSessionLifecycle(SessionLifecycleEvent event) {
        try {
            Files.writeString(events, event.kind() + "|" + event.datasourceName() + "|"
                    + event.sessionId() + "|" + event.xa() + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
