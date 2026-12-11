package org.openjproxy.extension;

/**
 * Observes terminal responses for local and XA transaction operations.
 * Callbacks run synchronously after a terminal response, must be thread-safe
 * and nonblocking, and cannot affect the operation. Nonfatal callback failures
 * are logged and isolated.
 */
public interface TransactionLifecycleListener {
    void onTransactionLifecycle(TransactionLifecycleEvent event);
}
