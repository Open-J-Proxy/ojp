package org.openjproxy.jdbc.xa;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.openjproxy.grpc.client.MultinodeUrlParser;
import org.openjproxy.grpc.client.StatementService;

import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MultinodeXAHashIntegrationTest {

    @ParameterizedTest
    @CsvFileSource(resources = {"/h2_connection.csv", "/postgres_xa_connection.csv"}, emptyValue = "")
    void shouldCompareHashesAcrossServers(String driver, String fixtureUrl, String user, String password)
            throws Exception {
        assumeTrue(Boolean.getBoolean("enableMultinodeXaHashTests"), "Multinode XA hash tests are disabled");
        boolean h2 = fixtureUrl.contains("_h2:");
        assumeTrue(Boolean.getBoolean(h2 ? "enableH2Tests" : "enablePostgresTests"), "Database tests are disabled");

        String first = System.getProperty("ojp.test.xaHash.server1", "localhost:10591");
        String second = System.getProperty("ojp.test.xaHash.server2", "localhost:10592");
        assertFalse(first.equals(second), "The test requires two distinct servers");
        String backend = h2
                ? System.getProperty("ojp.test.xaHash.h2Url", "h2:tcp://localhost:9092/mem:xa_hash")
                : fixtureUrl.substring(fixtureUrl.indexOf("]_") + 2);
        String url = "jdbc:ojp[" + first + "," + second + "]_" + backend;
        List<String> endpoints = Arrays.asList(first, second);
        StatementService firstService = MultinodeUrlParser.getOrCreateStatementService(
                "jdbc:ojp[" + first + "]_" + backend).getService();
        StatementService secondService = MultinodeUrlParser.getOrCreateStatementService(
                "jdbc:ojp[" + second + "]_" + backend).getService();

        Properties enabled = new Properties();
        enabled.setProperty("ojp.xa.experimental.sameRmByHash", "true");
        Properties disabled = new Properties();
        Properties different = new Properties();
        different.putAll(enabled);
        different.setProperty("ojp.datasource.name", "xa_hash_other");

        OjpXAConnection firstConnection = new OjpXAConnection(firstService, url, user, password, enabled, endpoints);
        OjpXAConnection secondConnection = new OjpXAConnection(secondService, url, user, password, enabled, endpoints);
        OjpXAConnection disabledConnection = new OjpXAConnection(firstService, url, user, password, disabled, endpoints);
        OjpXAConnection disabledSecond = new OjpXAConnection(secondService, url, user, password, disabled, endpoints);
        OjpXAConnection differentConnection = new OjpXAConnection(firstService, url, user, password, different, endpoints);
        try {
            XAResource firstResource = firstConnection.getXAResource();
            XAResource secondResource = secondConnection.getXAResource();
            XAResource disabledResource = disabledConnection.getXAResource();
            XAResource disabledSecondResource = disabledSecond.getXAResource();
            XAResource differentResource = differentConnection.getXAResource();

            assertTrue(firstResource.isSameRM(secondResource));
            assertTrue(secondResource.isSameRM(firstResource));
            assertFalse(firstResource.isSameRM(disabledResource));
            assertFalse(disabledResource.isSameRM(firstResource));
            assertFalse(firstResource.isSameRM(differentResource));
            assertThrows(XAException.class, () -> firstResource.isSameRM(disabledSecondResource));
            assertThrows(XAException.class, () -> disabledSecondResource.isSameRM(firstResource));

            byte[] id = UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Xid xid = new Xid() {
                public int getFormatId() {
                    return 42;
                }

                public byte[] getGlobalTransactionId() {
                    return id;
                }

                public byte[] getBranchQualifier() {
                    return new byte[] {1};
                }
            };
            firstResource.start(xid, XAResource.TMNOFLAGS);
            try {
                firstResource.end(xid, XAResource.TMSUCCESS);
                XAException error = assertThrows(XAException.class,
                        () -> secondResource.start(xid, XAResource.TMJOIN));
                assertEquals(XAException.XAER_RMERR, error.errorCode);
                assertTrue(error.getCause() instanceof SQLException);
            } finally {
                firstResource.rollback(xid);
            }
        } finally {
            differentConnection.close();
            disabledSecond.close();
            disabledConnection.close();
            secondConnection.close();
            firstConnection.close();
        }
    }
}
