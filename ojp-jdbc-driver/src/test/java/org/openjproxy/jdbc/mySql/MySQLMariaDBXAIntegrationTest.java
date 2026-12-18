package org.openjproxy.jdbc.mySql;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.openjproxy.jdbc.testutil.XALifecycleIntegrationSupport;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MySQLMariaDBXAIntegrationTest {

    private static boolean mysqlTestsEnabled;
    private static boolean mariadbTestsEnabled;

    @BeforeAll
    static void checkTestConfiguration() {
        mysqlTestsEnabled = Boolean.parseBoolean(System.getProperty("enableMySQLTests", "false"));
        mariadbTestsEnabled = Boolean.parseBoolean(System.getProperty("enableMariaDBTests", "false"));
    }

    @ParameterizedTest
    @CsvFileSource(resources = "/mysql_xa_connection.csv")
    void shouldSupportXaLifecycleAndRecovery(String driverClass, String url, String user, String password)
            throws Exception {
        assumeTrue(mysqlTestsEnabled, "MySQL tests are disabled");
        Class.forName(driverClass);
        XALifecycleIntegrationSupport.verify(url, user, password, "ojp_mysql_xa_");
    }

    @ParameterizedTest
    @CsvFileSource(resources = "/mariadb_xa_connection.csv")
    void shouldSupportXaLifecycleAndRecoveryForMariaDB(String driverClass, String url, String user, String password)
            throws Exception {
        assumeTrue(mariadbTestsEnabled, "MariaDB tests are disabled");
        Class.forName(driverClass);
        XALifecycleIntegrationSupport.verify(url, user, password, "ojp_mariadb_xa_");
    }
}
