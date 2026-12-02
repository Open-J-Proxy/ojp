package org.openjproxy.extension;

/**
 * Terminal response notification, not a result-set consumption or closure event.
 */
public final class RequestCompletion {
    private final String requestId;
    private final String requestType;
    private final String datasourceId;
    private final boolean successful;
    private final boolean cancelled;
    private final long elapsedNanos;

    public RequestCompletion(String requestId, String requestType, String datasourceId,
                             boolean successful, boolean cancelled, long elapsedNanos) {
        this.requestId = requestId;
        this.requestType = requestType;
        this.datasourceId = datasourceId;
        this.successful = successful;
        this.cancelled = cancelled;
        this.elapsedNanos = elapsedNanos;
    }

    public String requestId() { return requestId; }
    public String requestType() { return requestType; }
    public String datasourceId() { return datasourceId; }
    public boolean successful() { return successful; }
    public boolean cancelled() { return cancelled; }
    public long elapsedNanos() { return elapsedNanos; }
}
