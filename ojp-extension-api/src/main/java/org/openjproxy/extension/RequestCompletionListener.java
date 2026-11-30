package org.openjproxy.extension;

/**
 * Observes a terminal response for an intercepted logical SQL request.
 * The callback must be thread-safe and must not block request processing.
 * Listener failures do not change the response.
 */
public interface RequestCompletionListener {
    void onRequestCompleted(RequestCompletion event);
}
