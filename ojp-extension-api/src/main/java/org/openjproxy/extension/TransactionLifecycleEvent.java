package org.openjproxy.extension;

import java.util.OptionalInt;

/**
 * Terminal response for a transaction operation. Success describes the
 * server response, not delivery to the client or definitive database state.
 * A failed response does not prove that a commit or rollback did not occur.
 * Events from separate requests may arrive out of order. XA branch identifiers
 * are not exposed.
 */
public final class TransactionLifecycleEvent {
    public enum Operation {
        BEGIN, COMMIT, ROLLBACK, XA_START, XA_END, XA_PREPARE, XA_COMMIT, XA_ROLLBACK, XA_FORGET
    }

    private final Operation operation;
    private final String datasourceId;
    private final String datasourceName;
    private final String sessionId;
    private final boolean successful;
    private final Integer prepareResult;

    public TransactionLifecycleEvent(Operation operation, String datasourceId, String datasourceName,
                                     String sessionId, boolean successful, Integer prepareResult) {
        this.operation = operation;
        this.datasourceId = datasourceId;
        this.datasourceName = datasourceName;
        this.sessionId = sessionId;
        this.successful = successful;
        this.prepareResult = prepareResult;
    }

    public Operation operation() { return operation; }
    public String datasourceId() { return datasourceId; }
    public String datasourceName() { return datasourceName; }
    public String sessionId() { return sessionId; }
    public boolean successful() { return successful; }
    /** XA prepare result if a response was produced, otherwise empty. */
    public OptionalInt prepareResult() {
        return prepareResult == null ? OptionalInt.empty() : OptionalInt.of(prepareResult);
    }
}
