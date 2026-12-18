package org.openjproxy.jdbc.testutil;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Support for running LOB tests against a second OJP server started with
 * {@code -Dojp.server.lob.keepUntilSessionEnd=false}, which releases parameter LOBs right after execution.
 */
public final class LobReleaseServer {

    public static final String ENABLE_PROPERTY = "enableLobReleaseServer";
    private static final String RELEASE_SERVER_MARKER = "[localhost:10598]";

    private LobReleaseServer() {
    }

    /** Skips the test when the URL targets the release-LOBs server and that server was not enabled. */
    public static void assumeServerEnabled(String url) {
        if (url.contains(RELEASE_SERVER_MARKER)) {
            assumeTrue(Boolean.getBoolean(ENABLE_PROPERTY), "LOB release server tests are not enabled");
        }
    }
}
