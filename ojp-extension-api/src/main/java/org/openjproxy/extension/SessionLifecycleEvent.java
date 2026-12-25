package org.openjproxy.extension;

/**
 * An event in the lifetime of a logical OJP session. Removal does not imply
 * that an XA backend session or every JDBC resource has been physically closed.
 */
public final class SessionLifecycleEvent {
    public enum Kind { CREATED, REMOVED }

    private final Kind kind;
    private final String datasourceId;
    private final String datasourceName;
    private final String sessionId;
    private final boolean xa;

    public SessionLifecycleEvent(Kind kind, String datasourceId, String datasourceName, String sessionId, boolean xa) {
        this.kind = kind;
        this.datasourceId = datasourceId;
        this.datasourceName = datasourceName;
        this.sessionId = sessionId;
        this.xa = xa;
    }

    public Kind kind() { return kind; }
    public String datasourceId() { return datasourceId; }
    public String datasourceName() { return datasourceName; }
    public String sessionId() { return sessionId; }
    public boolean xa() { return xa; }
}
