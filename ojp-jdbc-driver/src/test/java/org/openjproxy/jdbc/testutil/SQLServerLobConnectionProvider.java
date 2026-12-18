package org.openjproxy.jdbc.testutil;

import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.ArgumentsProvider;

import java.util.stream.Stream;

/**
 * SQL Server connections for the LOB tests: the default OJP server and, when enabled, the
 * OJP server that releases parameter LOBs right after execution.
 * The system property ojp.db.host.alias replaces "localhost" in the database part of the URL
 * for setups where the OJP server runs in a container and cannot reach the Testcontainers port on localhost.
 */
public class SQLServerLobConnectionProvider implements ArgumentsProvider {

    private static final String DEFAULT_OJP_ADDRESS = "[localhost:1059]";
    private static final String RELEASE_OJP_ADDRESS = "[localhost:10598]";

    @Override
    public Stream<? extends Arguments> provideArguments(ExtensionContext context) {
        if (!SQLServerTestContainer.isEnabled()) {
            return Stream.empty();
        }

        String defaultUrl = withDbHostAlias(SQLServerConnectionProvider.getOjpProxyAddress());
        Stream.Builder<Arguments> arguments = Stream.builder();
        arguments.add(toArguments(defaultUrl));
        if (Boolean.getBoolean("enableLobReleaseServer")) {
            arguments.add(toArguments(defaultUrl.replace(DEFAULT_OJP_ADDRESS, RELEASE_OJP_ADDRESS)));
        }
        return arguments.build();
    }

    private static Arguments toArguments(String url) {
        return Arguments.of("org.openjproxy.jdbc.Driver", url, SQLServerTestContainer.getUsername(),
                SQLServerTestContainer.getPassword());
    }

    private static String withDbHostAlias(String ojpUrl) {
        String alias = System.getProperty("ojp.db.host.alias");
        return alias == null || alias.isBlank() ? ojpUrl : ojpUrl.replace("_sqlserver://localhost:", "_sqlserver://" + alias + ":");
    }
}
