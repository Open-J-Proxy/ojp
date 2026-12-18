package external;

import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;
import org.openjproxy.extension.SqlRequestContext;
import org.openjproxy.extension.SessionLifecycleEvent;
import org.openjproxy.extension.SessionLifecycleListener;
import org.openjproxy.extension.TransactionLifecycleEvent;
import org.openjproxy.extension.TransactionLifecycleListener;
import org.openjproxy.extension.ResultSetLifecycleEvent;
import org.openjproxy.extension.ResultSetLifecycleListener;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;

public final class ExternalRewritePlugin implements OjpPlugin, RequestInterceptor, SessionLifecycleListener,
        TransactionLifecycleListener, ResultSetLifecycleListener {
    private Path events;
    private Path transactionEvents;
    private Path resultSetEvents;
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
        transactionEvents = Path.of(configuration.get("transactionEvents"));
        resultSetEvents = Path.of(configuration.get("resultSetEvents"));
    }

    public void shutdown() {
    }

    public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
        SqlRequestContext sql = (SqlRequestContext) context;
        if (sql.originalSql().equals("select 1")) {
            sql.replaceSql("select 2");
        } else if (sql.originalSql().equals("select 12")) {
            sql.replaceSql("select 13");
            throw new IllegalStateException("simulated optional plugin failure");
        } else if (sql.originalSql().equals("select 11")
                || sql.originalSql().equals("create table guard_test (id integer)")) {
            sql.requireMatchingExecutionSchema("wrong-catalog", "PUBLIC");
        }
        chain.proceed();
    }

    public synchronized void onSessionLifecycle(SessionLifecycleEvent event) {
        append(events, event.kind() + "|" + event.datasourceName() + "|" + event.sessionId() + "|" + event.xa());
    }

    public synchronized void onTransactionLifecycle(TransactionLifecycleEvent event) {
        append(transactionEvents, event.operation() + "|" + event.datasourceName()
                + "|" + event.sessionId() + "|" + event.successful());
    }

    public synchronized void onResultSetLifecycle(ResultSetLifecycleEvent event) {
        append(resultSetEvents, event.kind() + "|" + event.datasourceName() + "|" + event.sessionId()
                + "|" + event.resultSetId());
    }

    private void append(Path file, String line) {
        try {
            Files.writeString(file, line + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
