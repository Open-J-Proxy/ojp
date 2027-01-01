package org.openjproxy.grpc.server.extension;

import com.openjproxy.grpc.SessionInfo;
import io.grpc.stub.StreamObserver;
import org.openjproxy.extension.TransactionLifecycleEvent;
import org.openjproxy.extension.TransactionLifecycleListener;
import org.openjproxy.grpc.server.action.ActionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Observes transaction responses without participating in transaction execution. */
public final class TransactionEventObserver {
    private static final Logger logger = LoggerFactory.getLogger(TransactionEventObserver.class);

    private TransactionEventObserver() {
    }

    public record Outcome(SessionInfo session, boolean successful, Integer prepareResult) { }

    public static <T> StreamObserver<T> observe(PluginManager manager, ActionContext context, SessionInfo requestSession,
                                                TransactionLifecycleEvent.Operation operation,
                                                StreamObserver<T> delegate, Function<T, Outcome> outcome) {
        if (!manager.hasTransactionListeners()) {
            return delegate;
        }
        String datasourceId = SqlRequestProcessor.sessionDatasourceId(context, requestSession);
        String datasource = SqlRequestProcessor.datasourceName(context, datasourceId);
        List<TransactionLifecycleListener> listeners = manager.transactionListenersFor(datasource);
        if (listeners.isEmpty()) {
            return delegate;
        }
        return new StreamObserver<>() {
            private final AtomicBoolean terminated = new AtomicBoolean();
            private volatile Outcome response;

            @Override
            public void onNext(T value) {
                if (!terminated.get()) {
                    response = outcome.apply(value);
                    delegate.onNext(value);
                } else {
                    logger.warn("Ignored transaction response after terminal response");
                }
            }

            @Override
            public void onError(Throwable error) {
                if (terminated.compareAndSet(false, true)) {
                    try {
                        delegate.onError(error);
                    } finally {
                        notifyListeners(false);
                    }
                } else {
                    logger.warn("Ignored duplicate transaction terminal response", error);
                }
            }

            @Override
            public void onCompleted() {
                if (terminated.compareAndSet(false, true)) {
                    try {
                        delegate.onCompleted();
                    } finally {
                        notifyListeners(response != null && response.successful());
                    }
                } else {
                    logger.warn("Ignored duplicate transaction completion");
                }
            }

            private void notifyListeners(boolean successful) {
                Outcome current = response;
                SessionInfo responseSession = current == null ? null : current.session();
                String sessionId = responseSession == null || responseSession.getSessionUUID().isBlank()
                        ? requestSession.getSessionUUID() : responseSession.getSessionUUID();
                Integer prepareResult = current == null ? null : current.prepareResult();
                PluginManager.notifyTransactionLifecycle(listeners, new TransactionLifecycleEvent(operation,
                        datasourceId, datasource, sessionId, successful, prepareResult));
            }
        };
    }
}
