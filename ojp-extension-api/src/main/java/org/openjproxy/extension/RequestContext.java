package org.openjproxy.extension;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * Request-scoped metadata. Instances and attributes must not be retained after
 * the interceptor returns or accessed from another thread.
 */
public interface RequestContext {
    String requestId();

    String requestType();

    String datasourceId();

    /**
     * Configured datasource name; unlike datasourceId, this is not a cache identity.
     */
    default String datasourceName() {
        return "";
    }

    String sessionId();

    Optional<Instant> deadline();

    boolean isCancelled();

    Map<String, Object> attributes();
}
