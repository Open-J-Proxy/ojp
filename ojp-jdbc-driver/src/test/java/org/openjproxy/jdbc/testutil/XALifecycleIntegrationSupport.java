package org.openjproxy.jdbc.testutil;

import org.openjproxy.jdbc.xa.OjpXADataSource;

import javax.sql.XAConnection;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class XALifecycleIntegrationSupport {

    private XALifecycleIntegrationSupport() {
    }

    public static void verify(String url, String user, String password, String tablePrefix) throws Exception {
        String tableName = tablePrefix + UUID.randomUUID().toString().replace("-", "");
        try {
            try (Connection connection = DriverManager.getConnection(url, user, password);
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE " + tableName
                        + " (id INTEGER PRIMARY KEY, label VARCHAR(100) NOT NULL)");
            }

            OjpXADataSource dataSource = new OjpXADataSource(url, user, password);
            XAConnection xaConnection = dataSource.getXAConnection(user, password);
            try {
                try (Connection connection = xaConnection.getConnection();
                     Connection verificationConnection = DriverManager.getConnection(url, user, password)) {
                    XAResource resource = xaConnection.getXAResource();
                    Xid committedXid = new TestXid(1, "commit-" + tableName);
                    resource.start(committedXid, XAResource.TMNOFLAGS);
                    insert(connection, tableName, 1, "two-phase-commit");
                    resource.end(committedXid, XAResource.TMSUCCESS);
                    assertEquals(XAResource.XA_OK, resource.prepare(committedXid));

                    Xid[] recovered = resource.recover(XAResource.TMSTARTRSCAN);
                    assertTrue(Arrays.stream(recovered).anyMatch(xid -> sameXid(xid, committedXid)),
                            "A prepared transaction must be visible to recovery");
                    resource.recover(XAResource.TMENDRSCAN);
                    resource.commit(committedXid, false);

                    Xid rolledBackXid = new TestXid(2, "rollback-" + tableName);
                    resource.start(rolledBackXid, XAResource.TMNOFLAGS);
                    insert(connection, tableName, 2, "rollback");
                    resource.end(rolledBackXid, XAResource.TMSUCCESS);
                    resource.rollback(rolledBackXid);

                    Xid onePhaseXid = new TestXid(3, "one-phase-" + tableName);
                    resource.start(onePhaseXid, XAResource.TMNOFLAGS);
                    insert(connection, tableName, 3, "one-phase-commit");
                    resource.end(onePhaseXid, XAResource.TMSUCCESS);
                    resource.commit(onePhaseXid, true);

                    assertEquals(1, rowCount(verificationConnection, tableName, 1));
                    assertEquals(0, rowCount(verificationConnection, tableName, 2));
                    assertEquals(1, rowCount(verificationConnection, tableName, 3));
                }
            } finally {
                xaConnection.close();
            }
        } finally {
            try (Connection connection = DriverManager.getConnection(url, user, password);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + tableName);
            }
        }
    }

    private static void insert(Connection connection, String tableName, int id, String label) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO " + tableName + " (id, label) VALUES (?, ?)")) {
            statement.setInt(1, id);
            statement.setString(2, label);
            assertEquals(1, statement.executeUpdate());
        }
    }

    private static int rowCount(Connection connection, String tableName, int id) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM " + tableName + " WHERE id = ?")) {
            statement.setInt(1, id);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue(resultSet.next());
                return resultSet.getInt(1);
            }
        }
    }

    private static boolean sameXid(Xid left, Xid right) {
        return left.getFormatId() == right.getFormatId()
                && Arrays.equals(left.getGlobalTransactionId(), right.getGlobalTransactionId())
                && Arrays.equals(left.getBranchQualifier(), right.getBranchQualifier());
    }

    private static final class TestXid implements Xid {
        private final String globalId;

        private TestXid(int formatId, String globalId) {
            this.formatId = formatId;
            this.globalId = globalId;
            this.branchQualifier = ("branch-" + formatId).getBytes();
        }

        private final int formatId;
        private final byte[] branchQualifier;

        @Override
        public int getFormatId() {
            return formatId;
        }

        @Override
        public byte[] getGlobalTransactionId() {
            return globalId.getBytes();
        }

        @Override
        public byte[] getBranchQualifier() {
            return branchQualifier;
        }
    }
}
