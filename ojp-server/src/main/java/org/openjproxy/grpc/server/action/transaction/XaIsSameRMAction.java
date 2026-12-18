package org.openjproxy.grpc.server.action.transaction;

import com.openjproxy.grpc.XaIsSameRMRequest;
import com.openjproxy.grpc.XaIsSameRMResponse;
import io.grpc.stub.StreamObserver;
import lombok.extern.slf4j.Slf4j;
import org.openjproxy.grpc.server.Session;
import org.openjproxy.grpc.server.action.Action;
import org.openjproxy.grpc.server.action.ActionContext;

import java.sql.SQLException;

import static org.openjproxy.grpc.server.GrpcExceptionHandler.sendSQLExceptionMetadata;

/**
 * gRPC action that checks whether two XA sessions are associated with the same
 * underlying
 * resource manager (RM), delegating to
 * {@code javax.transaction.xa.XAResource#isSameRM}.
 *
 * <p>
 * The action validates the first local XA session and delegates to its backend
 * when the second session is also local and valid. A missing second session
 * produces {@code false}.
 * </p>
 *
 * <p>
 * On failure, the error is reported back to the client as SQL exception
 * metadata.
 * </p>
 */
@Slf4j
public class XaIsSameRMAction implements Action<XaIsSameRMRequest, XaIsSameRMResponse> {

    private static final XaIsSameRMAction INSTANCE = new XaIsSameRMAction();

    /**
     * Private constructor prevents external instantiation.
     */
    private XaIsSameRMAction() {
        // Private constructor for singleton pattern
    }

    /**
     * Returns the singleton instance of XaIsSameRMAction.
     *
     * @return the singleton instance
     */
    public static XaIsSameRMAction getInstance() {
        return INSTANCE;
    }

    /**
     * Executes the {@code xaIsSameRM} operation for two sessions.
     *
     * <p>
     * The first session must be a local XA session. A second session not found
     * locally is treated as a different resource; locally found sessions must
     * be XA-enabled and expose an XA resource.
     * </p>
     *
     * @param context          the action context containing the session manager
     * @param request          the gRPC request containing {@code session1} and
     *                         {@code session2}
     * @param responseObserver observer used to emit the {@link XaIsSameRMResponse}
     *                         or an error via
     *                         SQL exception metadata
     */
    @Override
    public void execute(ActionContext context, XaIsSameRMRequest request, StreamObserver<XaIsSameRMResponse> responseObserver) {
        log.debug("xaIsSameRM: session1={}, session2={}",
                request.getSession1().getSessionUUID(), request.getSession2().getSessionUUID());

        try {
            var sessionManager = context.getSessionManager();

            Session session1 = sessionManager.getSession(request.getSession1());
            Session session2 = sessionManager.getSession(request.getSession2());

            if (session1 == null || !session1.isXA() || session1.getXaResource() == null) {
                throw new SQLException("Session1 is not an XA session");
            }
            if (request.getSession2().getSessionUUID().isEmpty()) {
                throw new SQLException("Session2 is not an XA session");
            }
            if (session2 != null && (!session2.isXA() || session2.getXaResource() == null)) {
                throw new SQLException("Session2 is not an XA session");
            }

            boolean isSame = session2 != null && session1.getXaResource().isSameRM(session2.getXaResource());

            XaIsSameRMResponse response = XaIsSameRMResponse.newBuilder()
                    .setIsSame(isSame)
                    .build();
            responseObserver.onNext(response);
            responseObserver.onCompleted();

        } catch (Exception e) {
            log.error("Error in xaIsSameRM", e);
            SQLException sqlException = (e instanceof SQLException ex) ? ex : new SQLException(e);
            sendSQLExceptionMetadata(sqlException, responseObserver);
        }
    }
}
