package org.openjproxy.extension;

/**
 * Observes registered result sets. Callbacks are synchronous, must be
 * thread-safe and nonblocking, and cannot change operation outcomes.
 */
public interface ResultSetLifecycleListener {
    void onResultSetLifecycle(ResultSetLifecycleEvent event);
}
