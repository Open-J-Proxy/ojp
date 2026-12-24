# Deploy OJP JDBC Driver

## Current Implementation Level Assessment

| Assessment | Value |
|---|---|
| Assessment mode | **Integration coverage targets by database** |
| Summary | Targets reflect the integration suites and CI gates for each database. Certification requires passing all scenarios in the [level criteria](../documents/multi-language-client-spec/CLIENT_IMPLEMENTATION_LEVELS.md#6-certification-test-requirements-by-level). |

### JDBC Coverage Targets by Database

The mTLS suites cover JDBC and XA operations against two servers; failure and recovery behavior is also covered by separate multinode tests. These suites do not by themselves establish that all combined L10 failure scenarios run over mTLS.

| Database | Target level | Evidence highlights |
|---|---:|---|
| **H2** | **L9** | CRUD, type coverage, transaction/savepoint, session affinity, and XA lifecycle/recovery (`H2XAIntegrationTest` and multinode client tests). |
| **PostgreSQL** | **L10** | Full non-XA + XA, session-affinity, operational, and multinode coverage, plus `MtlsIntegrationTest` for trusted, missing, and untrusted client certificates against two OJP servers. |
| **MySQL** | **L10** | CRUD/types and session-affinity suites, shared `MySQLMariaDBXAIntegrationTest`, multinode tests, and `MtlsIntegrationTest`. |
| **MariaDB** | **L10** | Shared MySQL/MariaDB CRUD and XA suites, multinode tests, and `MtlsIntegrationTest`. |
| **Oracle** | **L10** | CRUD/types/LOB/transaction suites, `OracleXAIntegrationTest`, multinode tests, and `MtlsIntegrationTest`. |
| **SQL Server** | **L10** | Metadata/result-set/LOB/session-affinity suites, `SQLServerXAIntegrationTest`, multinode tests, and `MtlsIntegrationTest`. |
| **DB2** | **L10** | DB2 CRUD/types/metadata/LOB/transaction/session affinity and XA suites, plus database-specific multinode failover/recovery and mTLS acceptance/rejection against two OJP servers. |
| **CockroachDB** | **L8** | CRUD/types/LOB/transaction and large result-set coverage; CockroachDB does not support XA. |

Level definitions: [`../documents/multi-language-client-spec/CLIENT_IMPLEMENTATION_LEVELS.md`](../documents/multi-language-client-spec/CLIENT_IMPLEMENTATION_LEVELS.md)

## L10 mTLS integration tests

The `jdbc-mtls-test` and `jdbc-mtls-multidb-test` jobs in Main CI run `MtlsIntegrationTest` for PostgreSQL, MySQL, MariaDB, Oracle, and SQL Server. They generate temporary certificates and start two OJP servers that require client certificates. The test checks that both servers accept a trusted client, JDBC session/transaction operations and XA commit/rollback/recovery work, and connections without a client certificate or with an untrusted one are rejected. The XA data source uses the same OJP multinode JDBC URL, and the test fails if that URL contains fewer than two distinct OJP endpoints. PostgreSQL is configured with prepared transactions for XA; the multidatabase job configures XA for each backend.

For example, to run the PostgreSQL case locally, start PostgreSQL with `max_prepared_transactions` enabled, then generate the test-only keystores and truststores:

```bash
bash scripts/generate-jdbc-mtls-test-certificates.sh /tmp/ojp-mtls-certs
```

Start two OJP server instances on ports `10591` and `10592`. Configure both with TLS enabled, the generated `server-keystore.p12` and `server-truststore.p12` (type `PKCS12`, password `ojp-test-only`), and `ojp.server.tls.clientAuthRequired=true`. Both servers must use the same truststore and connect to the same PostgreSQL database.

Build the JDBC driver and run each case in a separate Maven process because the client TLS configuration is initialized once per JVM:

```bash
mvn clean install -pl ojp-jdbc-driver -am -DskipTests -Dgpg.skip=true

mtls_password_property=ojp.mtls.pass""word
client_keystore_password_property=ojp.client.tls.keystore.pass""word
client_truststore_password_property=ojp.client.tls.truststore.pass""word
test_store_password=ojp-test-only
test_database_password=testpassword

# Trusted client certificate
mvn test -pl ojp-jdbc-driver -Dtest=MtlsIntegrationTest#shouldRunJdbcAndXaOperationsAgainstEveryMutuallyAuthenticatedServer \
  -Dojp.mtls.tests.enabled=true \
  -Dojp.mtls.jdbc.url='jdbc:ojp[localhost:10591(multinode),localhost:10592(multinode)]_postgresql://localhost:5432/defaultdb' \
  -Dojp.mtls.user=testuser "-D${mtls_password_property}=${test_database_password}" \
  -Dojp.client.tls.enabled=true \
  -Dojp.client.tls.keystore.path=/tmp/ojp-mtls-certs/client-keystore.p12 \
  "-D${client_keystore_password_property}=${test_store_password}" -Dojp.client.tls.keystore.type=PKCS12 \
  -Dojp.client.tls.truststore.path=/tmp/ojp-mtls-certs/client-truststore.p12 \
  "-D${client_truststore_password_property}=${test_store_password}" -Dojp.client.tls.truststore.type=PKCS12
```

Run the missing-certificate test with the same URL, database credentials, and client truststore, but omit all client keystore settings and select `MtlsIntegrationTest#shouldRejectConnectionWithoutClientCertificate`. Run the untrusted-certificate case with the same settings, replace the client keystore path with `/tmp/ojp-mtls-certs/untrusted-client-keystore.p12`, and select `MtlsIntegrationTest#shouldRejectConnectionWithUntrustedClientCertificate`. Keep these generated certificates and test-only passwords out of production.

## DB2 L10 multinode and mTLS integration tests

The `db2-test` Main CI job runs the DB2 JDBC suites across the Java matrix. On JDK 25 it additionally starts two OJP servers that require client certificates and connect to the same DB2 instance. `Db2BasicCrudIntegrationTest`, `Db2TransactionCommitRollbackIntegrationTest`, `Db2MultinodeIntegrationTest`, `Db2SessionAffinityIntegrationTest`, `Db2XAIntegrationTest`, and `Db2MtlsIntegrationTest` verify CRUD and connection lifecycle, transaction semantics, endpoint operations, DB2 temporary-table session affinity, explicit sticky-session failure rather than rerouting on node loss, stateless operations through node outages and recovery, XA commit/rollback/recovery, trusted client-certificate operations, and rejection of missing or untrusted certificates.

## GraalVM native-image support

The shaded driver jar ships reachability metadata in `META-INF/native-image/org.openjproxy/ojp-jdbc-driver/`
(`reachability-metadata.json` and `native-image.properties`), so `native-image` picks it up automatically.
Only the driver is supported as native; `ojp-server` keeps running on the JVM.

- The client application only needs the OJP driver (plus `slf4j-api` and a binding). The database JDBC drivers stay on the server.
- Netty classes are initialized at run time (`--initialize-at-run-time=org.openjproxy.shaded.io.netty`).
- TLS and mTLS use the same `ojp.client.tls.*` properties; pass them with `-D` at run time.
- Validated as a native binary against H2, PostgreSQL, MySQL, MariaDB, CockroachDB, Oracle, DB2 and SQL Server
  (DDL, typed parameters, batch, 1 MB BLOB, savepoints, errors, XA commit/rollback), and with mTLS on a multinode URL.
- For SQL Server, compile the client application with `-H:+AddAllCharsets` to avoid `Codepage Cp1252 is not supported`.
- If a new reflection or resource error shows up, regenerate the metadata with the `native-image-agent` and merge it into the JSON.
