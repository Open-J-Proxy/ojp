package org.openjproxy.jdbc.xa;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.openjproxy.grpc.client.MultinodeUrlParser;
import org.openjproxy.grpc.client.StatementService;

import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MultinodeXASameRMIntegrationTest {
    @ParameterizedTest
    @CsvFileSource(resources = {"/h2_connection.csv", "/postgres_xa_connection.csv"}, emptyValue = "")
    void shouldCompleteSeparateBranchesAcrossServers(String driver, String fixtureUrl, String user, String password)
            throws Exception {
        assumeTrue(Boolean.getBoolean("enableMultinodeXaTests"), "Multinode XA tests are disabled");
        boolean h2 = fixtureUrl.contains("_h2:");
        assumeTrue(Boolean.getBoolean(h2 ? "enableH2Tests" : "enablePostgresTests"), "Database tests are disabled");

        String first = System.getProperty("ojp.test.xa.server1", "localhost:10591");
        String second = System.getProperty("ojp.test.xa.server2", "localhost:10592");
        assertFalse(first.equals(second), "The test requires two distinct servers");
        String backend = h2
                ? System.getProperty("ojp.test.xa.h2Url", "h2:tcp://localhost:9092/mem:xa_multinode")
                : fixtureUrl.substring(fixtureUrl.indexOf("]_") + 2);
        String url = "jdbc:ojp[" + first + "," + second + "]_" + backend;
        List<String> endpoints = Arrays.asList(first, second);
        StatementService firstService = MultinodeUrlParser.getOrCreateStatementService(
                "jdbc:ojp[" + first + "]_" + backend).getService();
        StatementService secondService = MultinodeUrlParser.getOrCreateStatementService(
                "jdbc:ojp[" + second + "]_" + backend).getService();
        String table = "xa_multi_" + UUID.randomUUID().toString().replace("-", "");

        try (Connection verification = DriverManager.getConnection("jdbc:ojp[" + first + "]_" + backend, user, password);
             Statement statement = verification.createStatement()) {
            statement.execute("CREATE TABLE " + table + " (id INT PRIMARY KEY)");
            OjpXAConnection firstConnection = new OjpXAConnection(firstService, url, user, password, new Properties(), endpoints);
            OjpXAConnection secondConnection = new OjpXAConnection(secondService, url, user, password, new Properties(), endpoints);
            try {
                XAResource a = firstConnection.getXAResource();
                XAResource b = secondConnection.getXAResource();
                assertFalse(a.isSameRM(b));
                assertFalse(b.isSameRM(a));

                byte[] global = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
                Xid branchA = xid(global, (byte) 1);
                Xid branchB = xid(global, (byte) 2);
                a.start(branchA, XAResource.TMNOFLAGS);
                try (Statement write = firstConnection.getConnection().createStatement()) {
                    write.executeUpdate("INSERT INTO " + table + " VALUES (1)");
                }
                a.end(branchA, XAResource.TMSUCCESS);
                b.start(branchB, XAResource.TMNOFLAGS);
                try (Statement write = secondConnection.getConnection().createStatement()) {
                    write.executeUpdate("INSERT INTO " + table + " VALUES (2)");
                }
                b.end(branchB, XAResource.TMSUCCESS);
                assertEquals(XAResource.XA_OK, a.prepare(branchA));
                assertEquals(XAResource.XA_OK, b.prepare(branchB));
                a.commit(branchA, false);
                b.commit(branchB, false);

                try (ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                    result.next();
                    assertEquals(2, result.getInt(1));
                }
            } finally {
                secondConnection.close();
                firstConnection.close();
                statement.execute("DROP TABLE " + table);
            }
        }
    }

    private static Xid xid(byte[] global, byte branch) {
        return new Xid() {
            public int getFormatId() {
                return 42;
            }

            public byte[] getGlobalTransactionId() {
                return global;
            }

            public byte[] getBranchQualifier() {
                return new byte[] {branch};
            }
        };
    }
}
