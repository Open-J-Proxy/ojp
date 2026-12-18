# Setting up and testing OJP

### Prerequisites
- **For OJP JDBC Driver**: Java 11 or higher
- **For OJP Server**: Java 25 or higher
- **For Development/Testing**: Java 25
- Maven 3.9+
- Docker (for running databases and OJP server)

### Getting Started

1. **Clone the repository**
   ```bash
   git clone https://github.com/Open-J-Proxy/ojp.git
   cd ojp
   ```

2. **Build the project**
   ```bash
   mvn clean install -DskipTests
   ```

3. **Download JDBC drivers** (required before starting the OJP server)
   
   > **⚠️ Required for v0.4.0-beta and later:** Starting from version 0.4.0-beta, JDBC drivers are no longer included in the OJP Server JAR and must be downloaded separately.
   
   OJP Server requires JDBC drivers to connect to databases. The open source drivers (H2, PostgreSQL, MySQL, MariaDB) are not packaged with OJP by default and must be downloaded separately.
   
   Run the download script from the project root:
   ```bash
   bash ojp-server/download-drivers.sh
   ```
   
   This script downloads the following drivers from Maven Central:
   - H2 Database
   - PostgreSQL
   - MySQL
   - MariaDB
   
   The drivers will be placed in the `ojp-server/ojp-libs` directory. You can optionally specify a custom directory:
   ```bash
   bash ojp-server/download-drivers.sh /path/to/custom/directory
   ```
   
   **Note:** For proprietary databases (Oracle, SQL Server, DB2), you'll need to manually download and place their JDBC drivers in the ojp-libs directory. 
   See the [Oracle Testing Guide](../../documents/environment-setup/oracle-testing-guide.md), 
   [SQL Server Testing Guide](../../documents/environment-setup/sqlserver-testing-guide.md), 
   and [DB2 Testing Guide](../../documents/environment-setup/db2-testing-guide.md) for specific instructions.

4. **Start OJP server** (required for running tests)
   ```bash
   mvn verify -pl ojp-server -Prun-ojp-server -Duser.timezone=UTC
   ```

5. **Run integration tests**
   Navigate to the ojp-jdbc-driver folder first:
   ```bash
   cd ojp-jdbc-driver
   mvn test -DenableH2Tests=true
   ```
**Note:** By default, all database tests (including H2) are disabled. To run specific database tests locally, use the appropriate enable flags (e.g., `-DenableH2Tests=true`, `-DenablePostgresTests=true`). To run the full set of integration tests, you have to run all the databases locally. Follow the instructions at [Run Local Databases](../../documents/environment-setup/run-local-databases.md)

### Running Integration Tests from IDE

When running integration tests via IDEs (IntelliJ IDEA, Eclipse, VSCode, etc.) against Docker containers of ojp-server, you must configure the following JVM parameters:

```
-Dfile.encoding=UTF-8
-Duser.timezone=UTC
```

**Why these parameters are required:**
- **`-Dfile.encoding=UTF-8`**: Ensures consistent character encoding across different environments and prevents encoding-related test failures when handling database data with special characters.
- **`-Duser.timezone=UTC`**: Standardizes timezone handling to prevent time-related test failures due to local timezone differences.

**How to configure in your IDE:**

**IntelliJ IDEA:**
1. Go to Run → Edit Configurations
2. Select your test configuration (or create a new JUnit configuration)
3. In the "VM options" field, add: `-Dfile.encoding=UTF-8 -Duser.timezone=UTC`
4. Apply and run your tests

**Eclipse:**
1. Right-click on your test → Run As → Run Configurations
2. Select your JUnit configuration
3. Go to the "Arguments" tab
4. In the "VM arguments" section, add: `-Dfile.encoding=UTF-8 -Duser.timezone=UTC`
5. Apply and run your tests

**VSCode:**
1. Open `.vscode/settings.json` in your project
2. Add or modify the Java test configuration:
   ```json
   {
     "java.test.config": {
       "vmArgs": ["-Dfile.encoding=UTF-8", "-Duser.timezone=UTC"]
     }
   }
   ```
3. Run your tests

**Note:** These parameters are automatically set in Maven Surefire plugin configuration for command-line test execution, but IDE test runners require manual configuration.

### Databases with integration tests
We have comprehensive JDBC integration tests with OJP for the following databases:
- Postgres
- MariaDB
- MySQL
- CockroachDB
- Oracle
- SQL Server
- DB2
- H2

The free and open source databases (H2, Postgres, MySQL, MariaDB and CockroachDB) JDBC drivers must be downloaded separately using the `download-drivers.sh` script (see step 3 above) for both runnable JAR and Docker deployments.

> **📌 Version 0.4.0-beta and Later:** Starting from v0.4.0-beta, JDBC drivers are not included in either the runnable JAR or Docker images.

Database integration tests are disabled by default and must be explicitly enabled using their respective flags (e.g., `-DenableH2Tests=true`). Main CI runs selected H2 tests first, then selected database-specific tests. For proprietary databases like Oracle and SQL Server, see specific sections below.

### Oracle Database Setup (Optional)
Oracle integration tests require the Oracle JDBC driver and due to licensing restrictions we do not pack it with OJP.
For detailed Oracle setup instructions, see [Oracle Testing Guide](../../documents/environment-setup/oracle-testing-guide.md).

### SQL Server Database Setup (Optional)
SQL Server integration tests use the Microsoft SQL Server JDBC driver which is not included in OJP dependencies.
For detailed SQL Server setup instructions, see [SQL Server Testing Guide](../../documents/environment-setup/sqlserver-testing-guide.md).

### DB2 Database Setup (Optional)
DB2 integration tests use the IBM JDBC driver which is not included in OJP dependencies.
For detailed DB2 instructions, see [DB2 Testing Guide](../../documents/environment-setup/db2-testing-guide.md).

### CockroachDB Database Setup (Optional)
CockroachDB integration tests use the PostgreSQL JDBC driver. Starting from version 0.4.0-beta, you must download drivers and place them in the `ojp-libs` folder.
For detailed CockroachDB setup instructions, see [CockroachDB Testing Guide](../../documents/environment-setup/cockroachdb-testing-guide.md).


### How we design tests

Unit tests check individual components, often with mocks or fake servers. Real-server integration tests exercise the public client API through OJP and a database; they cover things like SQL, types, transactions, failover and resource cleanup. Use both: a unit test alone does not prove that a client works with a real server.

For client integration scenarios, use a CSV fixture with one or more connection configurations and run each scenario for every applicable row. This lets the same scenarios check different configurations of one database or multiple databases. For example, [`h2_mysql_mariadb_connections.csv`](../../ojp-jdbc-driver/src/test/resources/h2_mysql_mariadb_connections.csv) contains three JDBC connection rows; JUnit tests commonly use `@ParameterizedTest` and `@CsvFileSource`. Other clients keep fixtures in their own test directories and may configure the OJP endpoint separately. Database flags and test assumptions decide which rows run. Unit tests and some specialized integration tests do not use CSV.

When adding a client test, follow the [client specification](../multi-language-client-spec/CLIENT_SPEC.md) and its [machine-oriented contract](../multi-language-client-spec/CLIENT_SPEC_AI.md). The [implementation levels](../multi-language-client-spec/CLIENT_IMPLEMENTATION_LEVELS.md) describe cumulative L1–L10 coverage: L1 starts with connectivity and CRUD; later levels add types, cursors, transactions, LOBs, routing, multinode recovery, XA and finally combined operations with mTLS. Test the requirements for the intended level against a real server and each claimed database; a target is not a claim that the tests have passed. See the levels document for the detailed checklist and current coverage.

For database setup, see [run-local-databases.md](../environment-setup/run-local-databases.md). Start a fresh virtual connection for each independent unit of work and close it promptly; do not add client-side connection pooling.

### Test Options
- `-DenableH2Tests` - Enable H2 integration tests (disabled by default)
- `-DenablePostgresTests` - Enable PostgreSQL integration tests (disabled by default)
- `-DenableMySQLTests` - Enable MySQL integration tests (disabled by default)
- `-DenableMariaDBTests` - Enable MariaDB integration tests (disabled by default)
- `-DenableCockroachDBTests` - Enable CockroachDB integration tests (disabled by default)
- `-DenableOracleTests` - Enable Oracle integration tests (disabled by default, requires manual Oracle JDBC driver setup)
- `-DenableSqlServerTests` - Enable SQL Server integration tests (disabled by default)
- `-DenableDb2Tests` - Enable DB2 integration tests (disabled by default)

### Main CI: builds, tests and dependencies

This diagram summarizes the major dependencies in [Main CI](../../.github/workflows/main.yml). Arrows show dependencies or artifact flow; grouped boxes represent several jobs, not one job.

```mermaid
flowchart TD
    S["detect-changes: select suites"] --> V["java-verify: JDK 25<br/>verify selected modules"]
    S --> R["resolve-version"]
    S --> J["build-jdbc: JDK 11, 17, 21, 25<br/>compile driver and tests"]
    V -->|server JAR| I["build-ojp-image<br/>slim and full images"]
    R --> I
    I -->|matching image| H["build-test: JDBC H2<br/>4 JDKs × 2 images"]
    J -->|matching JDBC build| H
    S --> O[".NET, Ruby, Python and C++<br/>H2 jobs in parallel"]
    H --> G["h2-integration-gate"]
    O --> G
    G --> D["JDBC database, multinode,<br/>XA and mTLS jobs"]
    I -->|server image| D
    J -->|matching JDBC build| D
    G --> C["Python database jobs and<br/>C++ PostgreSQL / MariaDB jobs"]
    G --> Q["C++ SQL Server job"]
    G --> N["framework integration notification<br/>(when applicable)"]
    V --> F["main-ci-result"]
    J --> F
    G --> F
    D --> F
    C --> F
    N --> F
```

- On pull requests, [suite selection](../../.github/workflows/ci-test-selection.yml) uses changed paths. Pushes, manual runs, shared changes and uncertain detection select the full suite. Unselected H2 jobs may be skipped; every selected H2 job must pass the gate before downstream database jobs start.
- `java-verify` builds selected modules on Java 25 and uploads the server JAR when Java integration tests are selected. `build-ojp-image` uses it to produce reusable slim and full Docker image artifacts. Java integration jobs load these images rather than rebuilding them.
- `build-jdbc` installs reactor dependencies on Java 25, runs the shared gRPC commons tests in the Java 25 matrix entry, then builds the JDBC driver and test classes for each of Java 11, 17, 21 and 25. Maven build commands retry HTTP 429 download failures. Each version's artifact contains `ojp-jdbc-driver/target` and locally built `org/openjproxy` Maven artifacts.
- JDBC H2 and downstream JDBC jobs restore the matching artifact and run the compiled tests with `mvn surefire:test`, without recompiling. They still set up their own servers and databases. PostgreSQL also runs a dedicated SQL enhancer test; the enhancer remains experimental and disabled by default.
- The database jobs cover PostgreSQL, MySQL, MariaDB, CockroachDB, DB2, Oracle and SQL Server, as well as multinode, XA and mTLS scenarios. Python and C++ jobs build their own servers rather than restoring the shared Java image or JDBC build.
- `main-ci-result` checks the listed selected jobs, including the shared JDBC build. The C++ SQL Server job also follows the H2 gate but is not in that result job's dependency list.

Other clients, including Node, Go, Dart and PHP, have [separate workflows](../../.github/workflows/) with their own build and test setup; the diagram does not imply they wait for Main CI or reuse its artifacts.

### Contributing code
1. Fork the repository
2. Create a feature branch
3. Make your changes with tests
4. Ensure all tests pass
5. Submit a pull request

For questions or support, please open an issue on GitHub.
