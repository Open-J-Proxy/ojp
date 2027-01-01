package org.openjproxy.extension;

/**
 * Observes logical session creation and removal. Implementations must be
 * thread-safe and must not block. Callback failures do not change the outcome.
 */
public interface SessionLifecycleListener {
    void onSessionLifecycle(SessionLifecycleEvent event);
}
