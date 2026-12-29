OJP Python client
=================

This is a synchronous Python DB-API 2.0 client implementing the levels in
``documents/multi-language-client-spec/``. It is not a full JDBC or higher-level
OJP implementation. ``apilevel = "2.0"``,
``threadsafety = 1`` (share the module, not connections or cursors), and
``paramstyle = "qmark"``.

Tested implementation levels
----------------------------

Reported levels are cumulative: every lower level must pass before a higher
one is claimed.

=========== ==============
Database    Achieved level
=========== ==============
H2          L9
PostgreSQL  L10
MySQL       L10
MariaDB     L10
Oracle      L10
SQL Server  L10
DB2         L10
CockroachDB L8
=========== ==============

L1 coverage for every listed database exercises connection creation and
non-pooling, synchronous session termination, closed-connection behavior,
SELECT/INSERT/UPDATE/DELETE results and row counts, empty results, SQL errors,
and the required connection/query/update/termination RPCs. L2 coverage on all
eight databases verifies scalar parameter round trips, NULLs and boundaries,
parameter rebinding, repeated execution, generated keys, result metadata and
supported DML-returning forms. Dialect-specific tests separately cover H2,
PostgreSQL/CockroachDB, MySQL/MariaDB, Oracle, SQL Server and DB2 type behavior.
L3 coverage on all eight databases verifies empty-result metadata, ordered
multi-block results through both the streaming and ``fetchNextRows`` paths
without missing or duplicated rows, fetch methods and end-of-results behavior,
plus result-set cleanup and early cursor invalidation. L4 coverage on all eight
databases verifies manual-commit visibility, commit and rollback outcomes,
rollback-on-close, connection-context commit/rollback, isolation changes,
autocommit visibility, named and unnamed savepoint rollback, nested partial
rollback and release behavior, and rejection of savepoints from another
connection or a completed transaction. Oracle and SQL Server do not support JDBC
savepoint release; the integration test verifies that the failure leaves the savepoint
usable until transaction completion. L5 on all eight databases covers large
binary and character stream input, Unicode payloads, empty and NULL values,
repeated stream binding, and hydrated binary/text results. Oracle JDBC stores
zero-length binary and character stream parameters as SQL NULL, so these
inputs cannot be distinguished from NULL after insertion. PostgreSQL and
CockroachDB use their BYTEA/TEXT-compatible types; every database binds input
through typed JDBC stream parameters. CLOB references are materialized through
``readLob`` where the database returns them, including MySQL/MariaDB text LOBs;
binary results are materialized by the server. SQL Server and DB2 use one-row
fetches when the server flags a LOB result. L6 coverage on all eight databases
verifies session affinity with database-local temporary state across multiple statements and transaction
boundaries. Endpoint-aware RPC assertions confirm every sticky-session call
uses its ``targetServer``; an unavailable bound endpoint is surfaced as an
``OperationalError`` without executing the operation on another healthy node.
The tests use H2 local temporary tables, PostgreSQL/MySQL/MariaDB/CockroachDB
temporary tables, Oracle global temporary tables, SQL Server local temporary
tables, and DB2 declared global temporary tables.
L7 coverage on all eight databases verifies health-probed endpoint selection,
least-connections and round-robin balancing, cluster-health
propagation, and initialization of the same pool identity on every healthy
server. When probed health changes, the client refreshes pool state on healthy
servers. Non-XA connections reuse the process-wide ``connHash`` cache; a
stateless ``NOT_FOUND`` triggers one pool reconnect and one safe operation
retry. Sticky sessions are never moved or retried on another endpoint.
L8 coverage verifies bounded stateless failover, recovery after stopping and
restarting an OJP node, pool initialization before recovered-node reuse, and
redistribution across healthy nodes. The suite also checks transaction and
batch results after recovery, failure of sticky sessions without replay, and
that SQL errors, cancellation, and pool exhaustion surface without failover.
L9 coverage on H2, PostgreSQL, MySQL, MariaDB, Oracle, SQL Server and DB2
verifies XA connection configuration, resource-manager identity, one- and
two-phase commit, recovery scans, rollback visibility, transaction timeouts,
session affinity and non-replay after transport errors. XA forget is intended
for heuristically completed branches, not ordinary commits. CockroachDB remains
at L8 because it does not support XA. L10 coverage on PostgreSQL, MySQL,
MariaDB, Oracle, SQL Server and DB2 reruns the cumulative L1-L9 integration
suite through two OJP endpoints requiring mutual TLS. The suite also exercises
stateless failover, recovered-node reuse, sticky-session loss, XA affinity and
commit/rollback/recovery over TLS; separate checks require successful
client-certificate authentication and reject missing or untrusted certificates.
H2 remains at L9 and CockroachDB at L8.

Installation
------------

Python 3.10 or later is required. Local validation uses Python 3.12.
From this directory::

    python -m pip install .

Once published to PyPI, install the distribution with::

    python -m pip install ojp-client-python-dbapi

The installable distribution is ``ojp-client-python-dbapi``; the import is ``ojp``. Runtime
dependencies are pinned in ``pyproject.toml``. Generated protobuf/gRPC bindings
are package-private and included in the wheel. No Java runtime is needed on the
Python client machine.

Release maintainers: see `RELEASING.md <https://github.com/Open-J-Proxy/ojp/blob/main/ojp-client-python-dbapi/RELEASING.md>`_
for registry setup and release instructions.

Start an OJP server on Java 25, with ``-Duser.timezone=UTC`` and an H2 JDBC
driver in its ``ojp-libs`` directory. Application-side connection pools must
be disabled: do not wrap ``ojp.connect`` in an application/framework connection
pool. The OJP server owns database connection pooling; double-pooling causes
incorrect behavior and unnecessary resource use.

API
---

::

    import os
    import ojp

    with ojp.connect(
        "jdbc:h2:mem:example;DB_CLOSE_DELAY=-1",
        os.environ.get("DB_USER", "sa"),
        os.environ.get("DB_PASSWORD", ""),
        endpoint="localhost:1059",
        timeout=30,
    ) as connection:
        with connection.cursor() as cursor:
            cursor.execute("CREATE TABLE example (id INTEGER, name VARCHAR(80))")
            cursor.executemany(
                "INSERT INTO example VALUES (?, ?)",
                [(1, "Alice"), (2, "Bob")],
            )
            cursor.execute("SELECT id, name FROM example WHERE id > ?", (0,))
            print(cursor.fetchall())
        # The connection context commits on success and always closes.

``connect(dsn, user="", password="", *, endpoint=None, timeout=30.0,
autocommit=False, xa=False, root_certificates=None, client_certificate=None,
client_key=None, load_balancing="least-connections", retry_attempts=3,
retry_delay=0.1, health_check_interval=1.0, throttle_mode="reactive",
connection_properties=None)`` accepts a backend JDBC URL or
``jdbc:ojp[host:port]_h2:mem:example``. The default endpoint is
``localhost:1059``. An explicit comma-separated endpoint list overrides the
embedded endpoint; bracketed IPv6 endpoints are accepted. New connections
probe configured endpoints using gRPC health and prefer healthy servers.
Initial pool creation tries every healthy endpoint. The default
``load_balancing="least-connections"`` breaks ties using round-robin;
``"round-robin"`` rotates through healthy endpoints regardless of load.
Non-XA connections reuse cached pool identity without a ``connect`` RPC
when topology is unchanged. A stateless ``NOT_FOUND`` recreates the pool
on its selected endpoint and retries that operation once.

Eligible stateless RPCs can retry on different healthy endpoints after a
transport failure. ``retry_attempts`` is the maximum number of failover
attempts after the initial dispatch; zero disables failover retries.
``retry_delay`` and ``health_check_interval`` are in seconds. Background
health checks warm the pool before admitting a recovered endpoint and
publish topology changes to healthy servers. Sticky operations, active
transactions, and queries that have begun streaming are not replayed.
The timeout is a deadline **per RPC**, not for an entire multi-RPC
``execute``.

``throttle_mode`` is ``reactive`` (default), ``proactive``, ``combined``, or
``off``. Autocommit clients sharing a pool share its admission budget. When
the budget is exhausted the client raises ``OperationalError`` without
sending the statement; manual transactions bypass this limit so they can
finish and release server resources. Server pool exhaustion also surfaces
without retry or a health change. ``connection_properties`` passes string
properties to OJP on pool initialization. Set ``ojp.datasource.name`` to
configure a separate pool for the same database credentials.

Manual commit is the default. A transaction starts lazily before the first
execution; ``commit()`` and ``rollback()`` finish it, and subsequent execution
starts another. ``close()`` rolls back pending work. Connection and cursor
close are idempotent; subsequent operations raise ``InterfaceError``.
``autocommit=True`` can be chosen when connecting and is read-only afterward.
H2 DDL can implicitly commit, as with its JDBC driver.

``execute`` and ``executemany`` return the cursor. ``executemany`` is repeated
execution, not an atomic batch; use a manual transaction for atomic DML.
Queries in ``executemany`` are unsupported. ``fetchone`` returns a tuple or
``None``; ``fetchmany`` uses ``arraysize`` (default 1); ``fetchall`` returns a
list. Iteration is supported. Fetching without a result raises
``ProgrammingError``. Empty SELECTs still have column metadata.

``description`` is a tuple of seven-item column tuples: name, JDBC integer
type code, display size, internal size (unknown: ``None``), precision, scale,
and nullability (``None`` if unknown). Compare type codes with ``STRING``,
``BINARY``, ``NUMBER``, ``DATETIME`` or ``ROWID``. ``rowcount`` is -1 before
execution/on failure, the exact update count for DML, and the buffered row
count for queries. Set ``return_generated_keys=True`` on ``execute`` for an
unambiguous update statement to retrieve generated keys. ``lastrowid`` is the
first column of the first generated-key row, and ``generated_keys`` contains
all generated-key rows as tuples; both reset on the next execution.
Oracle JDBC returns an opaque ROWID as bytes rather than the identity column.
``setinputsizes`` and ``setoutputsize`` are harmless hints.
``callproc`` and ``nextset`` raise ``NotSupportedError``.

Scalar parameters: ``None``, bool, signed 64-bit int, float, str, bytes-like,
date, time, and datetime. Readable binary streams returning bytes and text
streams returning str are also accepted as input parameters; ``read(0)`` must
return bytes-like data or str so the stream type can be identified. The client
consumes but does not close streams, reading in bounded 64 KiB chunks before
transmitting the complete value as a typed JDBC binary-stream or
character-reader parameter. Values are bound using JDBC setters, never SQL
interpolation.
Naive datetimes are treated as UTC; aware datetimes are normalized to UTC.
JDBC TIMESTAMP results are naive UTC datetimes. JDBC TIME may lose fractional
precision through ``java.sql.Time``; timezone-aware time parameters are
unsupported. SQL decimal results and parameters use ``decimal.Decimal`` with
exact precision; non-finite decimal parameters are rejected. Protocol-only
values without a DB-API scalar representation (for example ARRAY, REF, URL and
row-id parameters), direct LOB-handle objects, and stream-valued query results
are not exposed.
The DB-API date/time/timestamp constructors, ``*FromTicks`` and ``Binary`` are
available.

The complete DB-API exception hierarchy is exported. SQL errors preserve
``sqlstate``, ``vendor_code`` and ``grpc_status``; SQLSTATE classes select
``IntegrityError``, ``DataError``, ``ProgrammingError`` and related subclasses.
Transport errors and deadlines become ``OperationalError`` with the original
gRPC exception chained as the cause.
Deadline-triggered server cancellation may report gRPC ``CANCELLED`` rather
than ``DEADLINE_EXCEEDED``. A deadline does not guarantee cancellation of the
underlying JDBC statement; never retry a timed-out write automatically.

Scope and safety
----------------

SQL executes exactly once. A bounded lexical classifier skips leading
whitespace and SQL comments (including nested block comments). ``SELECT``
and ``VALUES`` use ``executeQuery``; ``INSERT``, ``UPDATE``, ``DELETE``,
``MERGE``, ``CREATE``, ``ALTER``, ``DROP`` and ``TRUNCATE`` use
``executeUpdate``. DML with result rows (``RETURNING``, ``OUTPUT`` or
``SELECT ... FROM FINAL TABLE (...)``) also uses ``executeUpdate`` with the
result-set response flag, so writes retain server-side write routing.
Other statements, notably **all WITH statements**, ``CALL`` and parenthesized
queries, use server-side JDBC ``PreparedStatement.execute`` through
``callResource``; JDBC decides their result kind. There is no speculative
execution or guessing whether a WITH statement contains a SELECT or DML.
Oracle ``RETURNING INTO`` output parameters and MySQL DML result sets are not
exposed by this DB-API interface.

Parameters use typed ``ParameterProto`` binding. On the JDBC fallback path,
the protocol's add-batch mode binds without executing, then ``clearBatch``
removes the staged batch before the single execution. This avoids the generic
reflective setter's ambiguity between bytes and serialized objects. The
staging RPC follows the server's update path (including its cache/write
routing bookkeeping); query caching and read/write splitting are outside this
client's supported scope. Metadata always comes from reflective JDBC metadata
calls, even for empty results. The client replaces its session from every RPC response that
carries one. Server result sets and statements are closed after buffering.
The server-side connection session remains allocated until connection close;
prefer short-lived connection contexts rather than leaving connections idle.

All query rows are buffered in memory during ``execute``. The normal query
path consumes the complete ``executeQuery`` stream, including every block;
the JDBC fallback pages results with ``fetchNextRows``. LOB results are
materialized in memory, including CLOB hydration through ``readLob``; output
stream objects are not exposed. Scrollable cursors and stored procedures are
unsupported. XA lifecycle methods are available with ``xa=True``. Configured
endpoints are health-checked for new connections and a bound session stays on
its selected server; an unavailable bound server is surfaced rather than
silently rerouted.
After a CLOB is hydrated, follow-on scalar writes use reflective JDBC setters
to avoid a server-side LOB registry cast failure; binary scalar parameters on
that same connection are rejected explicitly. LOB stream inputs continue to
use the typed update path.

Transport is plaintext by default. To use TLS, provide CA bytes with
``root_certificates``; mutual TLS additionally requires both
``client_certificate`` and ``client_key`` bytes. Credentials, SQL and data
travel without encryption on plaintext connections. Do not enable the
experimental SQL enhancer.

Experimental ODBC alternative: pyodbc
-------------------------------------

Another DB-API route is ``pyodbc`` → OJP C++ ODBC driver → OJP server.
This is a practical bridge candidate, not a tested replacement or a claim
that the ODBC driver's implementation levels transfer to Python.

A successful Linux driver build/install does not verify this bridge.
Windows and macOS driver builds and these wrapper integrations remain untested.

Build and register the driver as ``OJP`` with your platform's ODBC driver
manager; see `build requirements and registration
<../ojp-client-cpp-odbc/README.md#build-requirements>`_. An independently
installed ``pyodbc`` and matching-architecture driver manager/driver are
required; they are not dependencies of this native client. Start the server
with Java 25, UTC, and its H2 JDBC driver available.

Use a complete DSN-less connection string::

    DRIVER={OJP};SERVER=localhost:1059;DATABASE={jdbc:h2:mem:sample;DB_CLOSE_DELAY=-1};UID={environment-user};PWD=;

``SERVER`` is the OJP endpoint, ``DATABASE`` is the backend JDBC URL, and
``UID``/``PWD`` are database credentials. The template shows an empty password;
the example below reads both credentials from the environment.
``ENDPOINT``, ``URL``, and ``USER``
are accepted aliases for ``SERVER``, ``DATABASE``, and ``UID``. The driver
manager resolves ``DRIVER``. Braces preserve JDBC semicolons; double literal
``}`` characters. ``SQLConnect`` and DSN-only connections are unsupported;
the wrapper must use ``SQLDriverConnect`` with endpoint and URL supplied.

The driver is **ANSI-only**, with no Unicode ``W`` exports. Use ``ansi=True``
to request ANSI connection calls and UTF-8 for character data. These settings
do not guarantee that every pyodbc operation avoids Unicode calls. The driver
has limited ``SQLGetInfo`` and no ``SQLGetStmtAttr``, ``SQLMoreResults``,
``SQLColAttribute``, ``SQLTables``, or ``SQLColumns``. pyodbc may require
missing functions during connection, execution, fetching, or metadata access.
Validate your exact pyodbc/driver-manager versions before adoption.

Illustrative query, with ``DB_USER`` and ``DB_PASSWORD`` set in the environment
(the password may be empty for a suitably configured H2)::

    import os
    import pyodbc

    # This must happen before the process opens its first ODBC connection.
    pyodbc.pooling = False

    def brace(value):
        return "{" + value.replace("}", "}}") + "}"

    text = (
        "DRIVER={OJP};SERVER=localhost:1059;"
        "DATABASE={jdbc:h2:mem:sample;DB_CLOSE_DELAY=-1};"
        "UID=" + brace(os.environ["DB_USER"]) + ";"
        'PWD=' + brace(os.environ["DB_PASSWORD"]) + ";"
    )
    connection = pyodbc.connect(text, ansi=True, autocommit=True)
    try:
        connection.setencoding(encoding="utf-8")
        connection.setdecoding(pyodbc.SQL_CHAR, encoding="utf-8")
        cursor = connection.cursor()
        try:
            cursor.execute("SELECT 1")
            print(cursor.fetchone()[0])
        finally:
            cursor.close()
    finally:
        connection.close()

This is runnable API usage, not evidence of a passing OJP bridge test.
Do not enable application/framework or driver-manager pooling: OJP owns the
database pools. Do not log credential-bearing connection strings. The ODBC
route does not add transport security; use the same trusted/private or
externally secured deployment boundary as the native client.

Development and tests
---------------------

Tests use only standard-library ``unittest``::

    python -m pip install -e ".[dev]"
    python -m unittest discover -s tests -v
    ojp-generate-proto --check

To regenerate bindings after a canonical schema change::

    ojp-generate-proto

Generation uses ``grpcio-tools==1.78.0`` and installed
``googleapis-common-protos`` includes, and rewrites the generated sibling
import and message module identity to stay package-private. ``--check`` reproduces and compares both
bindings without modifying them. Outside the checkout, supply
``--repo-root /path/to/ojp``. Generation/check scratch output is under the
module's ignored ``build/`` directory.
The entrypoint always updates/checks the checkout's bindings, not an installed
site-packages copy. It discovers the checkout from the current directory or
the editable package location.

Real H2 integration tests are explicitly enabled::

    OJP_TEST_H2=true python -m unittest discover -s tests -v

The default fixture is ``tests/resources/h2.csv`` with three independent H2
in-memory database cases, including a CSV-quoted backend URL containing a
comma. Both backend JDBC URLs and wrapped OJP URLs are accepted. Every record
is tested. Each CSV record is exactly ``URL,user,password``,
without a header; CSV quoting supports commas in URLs or credentials.
``OJP_TEST_H2_CSV`` selects another CSV path and ``OJP_TEST_H2_ADDR`` optionally
overrides the endpoint for every record. Example environment overrides::

    OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 \
      OJP_TEST_H2_CSV=tests/resources/h2.csv \
      python -m unittest discover -s tests -v

When enabled, missing/malformed fixtures and unavailable servers are failures,
never skips. Tests create unique tables and drop them in cleanup; they verify
exact CRUD counts, rows and scalar types, empty-result metadata, server SQL
errors, lifecycle, commit/rollback visibility, deadlines, and complete results
beyond the server's default 100-row block size. Real gRPC interceptors verify
the required ``connect``, ``executeQuery``, ``executeUpdate`` and
``terminateSession`` calls; WITH SELECT and a data-changing WITH query exercise
JDBC fallback. H2 2.3.232 rejects top-level WITH UPDATE syntax; such server SQL
errors are surfaced, not reclassified or retried.

The two-node H2 tests require two OJP servers and read
``tests/resources/h2_multinode.csv`` (override with
``OJP_TEST_H2_MULTINODE_CSV``). The default in-memory database is independent
on each OJP server. For custom fixtures, the ``{directory}`` URL placeholder
is replaced with a temporary directory accessible to both local servers::

    OJP_TEST_H2_MULTINODE=true \
      OJP_TEST_H2_MULTINODE_ADDR=localhost:1059,localhost:1060 \
      python -m unittest tests.test_h2.H2MultinodeIntegrationTests -v

``tests/test_database.py`` contains the cumulative L1-L9 integration tests for
H2, PostgreSQL, MySQL, MariaDB, Oracle, SQL Server, DB2 and CockroachDB, plus
the L10 mTLS run for PostgreSQL, MySQL, MariaDB, Oracle, SQL Server and DB2. Each
database test runs for every applicable row in the selected CSV, like the JDBC tests. The
committed ``tests/resources/all_databases.csv`` contains connection URLs for
all eight databases and can be reused by multiple tests. Each row has exactly
``database,URL,user,password`` with no header; quote fields containing commas.
The database field is one of ``h2``, ``postgres``, ``mysql``, ``mariadb``,
``oracle``, ``sqlserver``, ``db2`` or ``cockroachdb``. It selects SQL dialect
and test applicability for that row, including distinguishing PostgreSQL
from CockroachDB when both use a PostgreSQL JDBC URL.

Copy the fixture to a restricted file outside the repository and configure its
URLs and credentials for your environment. Start OJP and every listed database,
or remove rows for unavailable databases. Set ``OJP_TEST_DATABASE_CSV`` to the
file and run::

    OJP_TEST_DATABASE_CSV=/path/to/connections.csv \
      python -m unittest \
        tests.test_database.DatabaseIntegrationTests.test_l1_connection_factory_termination_and_closed_state \
        tests.test_database.DatabaseIntegrationTests.test_l1_public_crud_empty_result_sql_error_and_rpc_path \
        tests.test_database.DatabaseIntegrationTests.test_l3_streamed_result_pagination_metadata_and_cleanup \
        -v

Run the cumulative L1-L9 database suite, including the dialect-specific type,
statement, generated-key, supported DML-returning and result-set protocol
scenarios, session-affinity checks, endpoint health/balancing, pool-cache reuse
failover/recovery and XA scenarios, against the same CSV rows and two healthy
OJP endpoints connected to the same backend databases. CockroachDB is skipped
for XA scenarios. Set ``OJP_TEST_DATABASE_XA=true`` when the CSV includes XA
backends. Provide the server JAR and JDBC driver directory so the restart test
can start and stop its own isolated OJP nodes::

    OJP_TEST_DATABASE_XA=true \
    OJP_TEST_DATABASE_ENDPOINT=localhost:1059,localhost:1060 \
    OJP_TEST_DATABASE_EXPECTED_HEALTHY=localhost:1059,localhost:1060 \
    OJP_TEST_DATABASE_CSV=/path/to/connections.csv \
    OJP_TEST_DATABASE_L8_SERVER_JAR=/path/to/ojp-server.jar \
    OJP_TEST_DATABASE_L8_SERVER_LIBS=/path/to/ojp-libs \
      python -m unittest tests.test_database.DatabaseIntegrationTests -v

For H2 alone, ``tests/resources/h2_database.csv`` provides three connection
rows for single-server testing. For shared H2 multinode coverage, run an H2 TCP
server and use ``tests/resources/h2_shared.csv`` or an equivalent CSV row.
``tests/resources/h2.csv`` remains the three-column fixture for ``test_h2.py``.
PostgreSQL CI creates a four-column CSV at runtime and reuses it for the database
and mTLS suites. For L10, the complete applicable L1-L9 database suite is run
again against the two mTLS endpoints, with the same backend CSV and client
certificates; XA tests also use the two-endpoint configuration themselves. The
L8 restart test starts its temporary OJP nodes with the same TLS trust
configuration. H2's L1-L9 integration suite is the required CI gate
before any non-H2 database jobs start. Set
``OJP_TEST_DATABASE_ENDPOINT`` to override the OJP server endpoint (default
``localhost:1059``). The suite fails if the CSV is missing, empty or malformed,
or if a connection fails.

For DB2, ``OJP_TEST_DATABASE_SCHEMA`` selects the test schema and defaults to
``DB2INST1``. For SQL Server, enable ``READ_COMMITTED_SNAPSHOT`` on the test
database, matching the JDBC integration configuration. CI runs the Python H2
tests first, including XA and shared-database multinode coverage. After the H2
gate passes, separate jobs run the database suite against PostgreSQL, MySQL,
MariaDB, Oracle, SQL Server, DB2 and CockroachDB.
