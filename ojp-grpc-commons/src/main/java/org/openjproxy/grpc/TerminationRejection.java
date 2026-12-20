package org.openjproxy.grpc;

import io.grpc.Metadata;

public final class TerminationRejection {

    public static final Metadata.Key<String> REASON =
            Metadata.Key.of("ojp-rejection-reason", Metadata.ASCII_STRING_MARSHALLER);
    public static final String GLOBAL_RPC_LIMIT = "global-rpc-limit";

    private TerminationRejection() {
    }
}
