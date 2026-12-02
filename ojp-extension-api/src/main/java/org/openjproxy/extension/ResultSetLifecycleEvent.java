package org.openjproxy.extension;

/**
 * An observation of a result set registered with OJP. These events do not
 * expose the JDBC result set or guarantee physical resource closure. Events
 * are emitted at most once per registered identifier; registration precedes
 * other events and removal is last.
 */
public final class ResultSetLifecycleEvent {
    public enum Kind {
        /** OJP assigned an identifier to the result set. */
        REGISTERED,
        /** OJP first observed next() return false; a scrollable cursor may move again. */
        EXHAUSTED,
        /** A direct result-set close() call returned normally. */
        EXPLICIT_CLOSE_SUCCEEDED,
        /** OJP removed the owning session and its result-set registry. */
        REMOVED
    }

    private final Kind kind;
    private final String datasourceId;
    private final String datasourceName;
    private final String sessionId;
    private final String resultSetId;

    public ResultSetLifecycleEvent(Kind kind, String datasourceId, String datasourceName,
                                   String sessionId, String resultSetId) {
        this.kind = kind;
        this.datasourceId = datasourceId;
        this.datasourceName = datasourceName;
        this.sessionId = sessionId;
        this.resultSetId = resultSetId;
    }

    public Kind kind() { return kind; }
    public String datasourceId() { return datasourceId; }
    public String datasourceName() { return datasourceName; }
    public String sessionId() { return sessionId; }
    public String resultSetId() { return resultSetId; }
}
