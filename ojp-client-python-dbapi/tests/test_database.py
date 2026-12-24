"""Real-server tests for H2, PostgreSQL, MySQL, MariaDB, Oracle, SQL Server, DB2 and CockroachDB."""

from contextlib import ExitStack, closing, contextmanager
import csv
from datetime import date, datetime, time
from decimal import Decimal
import io
import os
from pathlib import Path
import tempfile
import time as clock
import unittest
from unittest.mock import Mock, patch
import uuid

import grpc
import ojp
import ojp.dbapi as dbapi_module
from ojp import _admission
from ojp.dbapi import pb
from tests.database_fixtures import (
    for_each_connection,
    load_connections,
    require_l10_multinode_endpoints,
)
from tests.l8_servers import Server


class DatabaseFixtureTests(unittest.TestCase):
    def test_prefetched_result_metadata_and_missing_attribute_fallback(self):
        connection = Mock()
        connection._scalar.return_value = 7
        cursor = dbapi_module.Cursor(connection)
        cursor._prefetched_result_uuid = "rs"
        cursor._prefetched_metadata = [pb.ResultColumnMetadata(label="alias", scale=0)]

        self.assertEqual(cursor._metadata("rs", "ColumnCount"), 1)
        self.assertEqual(cursor._metadata("rs", "ColumnLabel", 1), "alias")
        self.assertEqual(cursor._metadata("rs", "Scale", 1), 0)
        connection._scalar.assert_not_called()
        self.assertEqual(cursor._metadata("rs", "Precision", 1), 7)
        connection._scalar.assert_called_once()

    def test_l8_restart_server_enables_mtls_before_the_jar_argument(self):
        server = Server("server.jar", "drivers", "/tmp/test-certificates")
        jar_index = server.command.index("-jar")
        self.assertIn("-Dojp.server.tls.enabled=true", server.command[:jar_index])
        self.assertIn("-Dojp.server.tls.clientAuthRequired=true", server.command[:jar_index])
        self.assertEqual(server.command[jar_index + 1], "server.jar")

    def test_csv_rows_and_quoted_values(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "connections.csv"
            path.write_text('h2,"jdbc:h2:mem:a,b",user,\npostgres,jdbc:postgresql://localhost/db,,\n', encoding="utf-8")
            self.assertEqual(load_connections(path), [
                ["h2", "jdbc:h2:mem:a,b", "user", ""],
                ["postgres", "jdbc:postgresql://localhost/db", "", ""],
            ])

    def test_invalid_csv_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "connections.csv"
            for content in ("", "h2,jdbc:h2:mem:a,user\n", "h2,,user,\n",
                            "unknown,jdbc:h2:mem:a,user,\n", 'h2,"unclosed,user,\n'):
                with self.subTest(content=content):
                    path.write_text(content, encoding="utf-8")
                    with self.assertRaises((ValueError, csv.Error)):
                        load_connections(path)

    def test_l10_requires_two_distinct_ojp_endpoints(self):
        self.assertEqual(
            require_l10_multinode_endpoints("localhost:1059,localhost:1060"),
            ["localhost:1059", "localhost:1060"],
        )
        for endpoints in ("localhost:1059", "localhost:1059,localhost:1059", "localhost:1059,"):
            with self.subTest(endpoints=endpoints), self.assertRaisesRegex(
                ValueError, "at least two distinct"
            ):
                require_l10_multinode_endpoints(endpoints)

    def test_each_connection_runs_even_after_a_failure(self):
        visited = []

        class Scenario(unittest.TestCase):
            cases = [("h2", "first", "", ""), ("oracle", "second", "", "")]

            @for_each_connection
            def test_scenario(self):
                visited.append(self.url)
                self.assertNotEqual(self.url, "first")

        result = unittest.TestResult()
        Scenario("test_scenario").run(result)
        self.assertEqual(visited, ["first", "second"])
        self.assertEqual(len(result.failures), 1)

    def test_committed_fixture_covers_all_databases(self):
        from tests.database_fixtures import DATABASES
        cases = load_connections(Path(__file__).parent / "resources/all_databases.csv")
        self.assertEqual({row[0] for row in cases}, DATABASES)

    def test_sql_dialect_is_selected_per_row(self):
        test = DatabaseIntegrationTests("test_l1_connection_factory_termination_and_closed_state")
        for database, expected in (("oracle", "SELECT 1 FROM DUAL"), ("db2", "VALUES 1"),
                                   ("postgres", "SELECT 1"), ("cockroachdb", "SELECT 1")):
            with self.subTest(database=database):
                test.database = database
                self.assertEqual(test.scalar_query(), expected)

    def test_db2_temporary_table_logs_changes_for_rollback(self):
        test = DatabaseIntegrationTests("test_l6_temporary_session_state_survives_commit_and_rollback")
        test.database = "db2"
        cursor = Mock()
        with test.l6_temporary_table(cursor) as table:
            cursor.execute.assert_called_once_with(
                f"DECLARE GLOBAL TEMPORARY TABLE {table} "
                "(id INTEGER, label VARCHAR(100)) ON COMMIT PRESERVE ROWS LOGGED",
            )

    def test_skipped_row_does_not_skip_later_rows(self):
        visited = []

        class Scenario(unittest.TestCase):
            cases = [("h2", "first", "", ""), ("postgres", "second", "", "")]

            @for_each_connection
            def test_scenario(self):
                if self.database == "h2":
                    self.skipTest("PostgreSQL only")
                visited.append(self.url)

        result = unittest.TestResult()
        Scenario("test_scenario").run(result)
        self.assertEqual(visited, ["second"])
        self.assertEqual(len(result.skipped), 1)

    def test_xa_insert_checks_rowcount_before_closing_cursor(self):
        test = DatabaseIntegrationTests("test_l9_xa_rollback_discards_writes")
        for rowcount in (1, 0):
            with self.subTest(rowcount=rowcount):
                connection = Mock()
                connection._cursors = set()
                cursor = dbapi_module.Cursor(connection)
                connection.cursor.return_value = cursor

                def execute(*args):
                    cursor.rowcount = rowcount

                with patch.object(cursor, "execute", side_effect=execute):
                    if rowcount == 1:
                        test.xa_insert(connection, "test_table", 1, "test")
                    else:
                        with self.assertRaises(AssertionError):
                            test.xa_insert(connection, "test_table", 1, "test")
                self.assertTrue(cursor.closed)

    def test_xa_recovery_keeps_cluster_configuration_and_closes_other_sessions(self):
        test = DatabaseIntegrationTests("test_l9_xa_two_phase_commit_recovery_and_session_affinity")
        test.endpoint = "server1:1059,server2:1059"
        other, target = Mock(), Mock()
        other._session.targetServer = "server2:1059"
        target._session.targetServer = "server1:1059"
        test.connect = Mock(side_effect=[other, target])
        self.assertIs(test.xa_recovery_connection("server1:1059"), target)
        self.assertEqual(test.connect.call_args_list, [unittest.mock.call(xa=True)] * 2)
        other.close.assert_called_once()
        target.close.assert_not_called()


class RPCRecorder(
    grpc.UnaryUnaryClientInterceptor,
    grpc.UnaryStreamClientInterceptor,
):
    def __init__(self):
        self.methods = set()
        self.terminated_sessions = []
        self.closed_resources = []
        self.lob_reads = []
        self.parameter_types = []
        self.fetch_sizes = []

    def intercept_unary_unary(self, continuation, details, request):
        method = details.method.rsplit("/", 1)[-1]
        self.methods.add(method)
        if method == "terminateSession":
            self.terminated_sessions.append(request.sessionUUID)
        if method == "executeUpdate":
            self.parameter_types.extend(parameter.type for parameter in request.parameters)
        if method == "fetchNextRows":
            self.fetch_sizes.append(request.size)
        response = continuation(details, request)
        if method == "callResource":
            target = request.target
            if target.callType == pb.CALL_CLOSE:
                self.closed_resources.append((request.resourceType, request.resourceUUID))
            if target.nextCall.callType == pb.CALL_CLOSE:
                self.closed_resources.append((request.resourceType, request.resourceUUID))
        return response

    def intercept_unary_stream(self, continuation, details, request):
        method = details.method.rsplit("/", 1)[-1]
        self.methods.add(method)
        if method == "readLob":
            self.lob_reads.append(request)
        return continuation(details, request)


class EndpointRPCRecorder(
    grpc.UnaryUnaryClientInterceptor,
    grpc.UnaryStreamClientInterceptor,
):
    def __init__(self):
        self.calls = []
        self.connect_requests = []
        self.faults = {}

    def _record(self, details, request):
        method = details.method.rsplit("/", 1)[-1]
        if method == "connect":
            self.connect_requests.append((
                request.clusterHealth, tuple(request.serverEndpoints),
            ))
        session = request if isinstance(request, pb.SessionInfo) else getattr(request, "session", None)
        session_uuid = (
            session.sessionUUID if session is not None
            else getattr(request, "sessionUUID", "")
        )
        if method in {"connect", "startTransaction", "commitTransaction", "rollbackTransaction",
                      "executeQuery", "executeUpdate", "fetchNextRows", "callResource", "terminateSession",
                      "xaStart", "xaEnd", "xaPrepare", "xaCommit", "xaRollback", "xaRecover",
                      "xaForget", "xaSetTransactionTimeout", "xaGetTransactionTimeout"}:
            self.calls.append((
                method,
                session_uuid,
                session.targetServer if session is not None else "",
            ))

    def intercept_unary_unary(self, continuation, details, request):
        self._record(details, request)
        fault = self.faults.get(details.method.rsplit("/", 1)[-1])
        if fault is not None:
            fault()
        return continuation(details, request)

    def intercept_unary_stream(self, continuation, details, request):
        self._record(details, request)
        fault = self.faults.get(details.method.rsplit("/", 1)[-1])
        if fault is not None:
            fault()
        return continuation(details, request)


class InjectedRPCError(grpc.RpcError):
    def __init__(self, status):
        self.status = status

    def code(self):
        return self.status

    def details(self):
        return "injected OJP RPC failure"

    def trailing_metadata(self):
        return ()


def fail_with(status):
    def fail():
        raise InjectedRPCError(status)
    return fail


class UnavailableRpcError(grpc.RpcError):
    def code(self):
        return grpc.StatusCode.UNAVAILABLE

    def details(self):
        return "simulated unavailable bound endpoint"

    def trailing_metadata(self):
        return ()


class NotFoundRpcError(grpc.RpcError):
    def code(self):
        return grpc.StatusCode.NOT_FOUND

    def details(self):
        return "simulated stale connection pool"

    def trailing_metadata(self):
        return ()


class NotFoundOnceCallResourceStub:
    def __init__(self, delegate):
        self._delegate = delegate
        self.calls = 0
        self._failed_operation = None
        self.retries = 0

    def callResource(self, request, timeout=None):
        self.calls += 1
        operation = (
            request.resourceType, request.resourceUUID,
            request.target.callType, request.target.resourceName,
        )
        if self.calls == 1:
            self._failed_operation = operation
            raise NotFoundRpcError()
        if operation == self._failed_operation:
            self.retries += 1
        return self._delegate.callResource(request, timeout=timeout)

    def __getattr__(self, name):
        return getattr(self._delegate, name)


class UnavailableQueryStub:
    def __init__(self, delegate):
        self._delegate = delegate

    def executeQuery(self, request, timeout=None):
        raise UnavailableRpcError()

    def __getattr__(self, name):
        return getattr(self._delegate, name)


@unittest.skipUnless(os.environ.get("OJP_TEST_DATABASE_CSV"), "set OJP_TEST_DATABASE_CSV to run integration tests")
class DatabaseIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cases = load_connections(os.environ["OJP_TEST_DATABASE_CSV"])
        cls.endpoint = os.environ.get("OJP_TEST_DATABASE_ENDPOINT", "localhost:1059")
        if os.environ.get("OJP_TEST_MTLS", "").lower() == "true":
            cls.endpoint = ",".join(require_l10_multinode_endpoints(cls.endpoint))

    def connect(self, **kwargs):
        tls = {}
        root_certificate = os.environ.get("OJP_TEST_DATABASE_ROOT_CERT")
        client_certificate = os.environ.get("OJP_TEST_DATABASE_CLIENT_CERT")
        client_key = os.environ.get("OJP_TEST_DATABASE_CLIENT_KEY")
        if root_certificate:
            tls["root_certificates"] = Path(root_certificate).read_bytes()
        if client_certificate:
            tls["client_certificate"] = Path(client_certificate).read_bytes()
        if client_key:
            tls["client_key"] = Path(client_key).read_bytes()
        return ojp.connect(
            self.url, self.user, self.password,
            endpoint=kwargs.pop("endpoint", self.endpoint), **tls, **kwargs,
        )

    def clear_connection_cache(self):
        key = self.connection_cache_key()
        with dbapi_module._CONNECTION_CACHE_LOCK:
            dbapi_module._CONNECTION_CACHE.pop(key, None)
            dbapi_module._CONNECTION_HEALTH.pop(key, None)

    def connection_cache_key(self):
        dsn, _ = dbapi_module._configuration(self.url, self.endpoint)
        return dbapi_module._connection_key(dsn, self.user, self.password)

    @contextmanager
    def endpoint_recorders(self):
        recorders = {}
        insecure_channel = grpc.insecure_channel
        secure_channel = grpc.secure_channel

        def instrument(factory):
            def create(endpoint, *args, **kwargs):
                recorder = recorders.setdefault(endpoint, EndpointRPCRecorder())
                return grpc.intercept_channel(factory(endpoint, *args, **kwargs), recorder)
            return create

        with patch("ojp.dbapi.grpc.insecure_channel", side_effect=instrument(insecure_channel)), patch(
            "ojp.dbapi.grpc.secure_channel", side_effect=instrument(secure_channel),
        ):
            yield recorders

    def assert_endpoint_routing(self, recorders, session_uuid, target):
        self.assertTrue(session_uuid, "session affinity must be established before routing")
        calls = [
            (endpoint, call)
            for endpoint, recorder in recorders.items()
            for call in recorder.calls
            if call[1] == session_uuid and call[0] != "connect"
        ]
        self.assertTrue(calls, "the bound session should issue database RPCs")
        for endpoint, (_, _, request_target) in calls:
            self.assertEqual(endpoint, target, "sticky session RPCs must use the bound OJP server")
            self.assertEqual(request_target, target, "sticky RPCs must carry the bound targetServer")
        self.assertEqual(
            sum(call[0] == "terminateSession" for _, call in calls),
            1,
            "closing a sticky connection must terminate its bound server session exactly once",
        )

    def scalar_query(self):
        if self.database == "oracle":
            return "SELECT 1 FROM DUAL"
        if self.database == "db2":
            return "VALUES 1"
        return "SELECT 1"

    @contextmanager
    def table(self):
        name = "PY_L1_" + uuid.uuid4().hex[:12].upper()
        if self.database == "db2":
            schema = os.environ.get("OJP_TEST_DATABASE_SCHEMA", "DB2INST1")
            if not schema or not schema[0].isalpha() or not all(
                character.isalnum() or character == "_" for character in schema
            ):
                raise ValueError("OJP_TEST_DATABASE_SCHEMA must be a SQL identifier")
            name = f"{schema}.{name}"
        with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            cursor.execute(
                f"CREATE TABLE {name} (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(100) NOT NULL, "
                "amount DECIMAL(20,5), created DATE)",
            )
        try:
            yield name
        finally:
            with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
                cursor.execute(f"DROP TABLE {name}")

    @contextmanager
    def generated_key_table(self):
        name = "PY_L2_KEY_" + uuid.uuid4().hex[:10].upper()
        identity = {
            "h2": "INTEGER GENERATED BY DEFAULT AS IDENTITY",
            "postgres": "INTEGER GENERATED BY DEFAULT AS IDENTITY",
            "mysql": "INTEGER AUTO_INCREMENT",
            "mariadb": "INTEGER AUTO_INCREMENT",
            "oracle": "NUMBER GENERATED BY DEFAULT AS IDENTITY",
            "sqlserver": "INTEGER IDENTITY(1,1)",
            "db2": "INTEGER GENERATED ALWAYS AS IDENTITY",
            "cockroachdb": "INTEGER GENERATED BY DEFAULT AS IDENTITY",
        }[self.database]
        with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            cursor.execute(
                f"CREATE TABLE {name} (id {identity} PRIMARY KEY, label VARCHAR(100) NOT NULL)",
            )
        try:
            yield name
        finally:
            with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
                cursor.execute(f"DROP TABLE {name}")

    @contextmanager
    def l2_type_table(self, columns):
        name = "PY_L2_TYPES_" + uuid.uuid4().hex[:10].upper()
        with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            cursor.execute(f"CREATE TABLE {name} ({columns})")
        try:
            yield name
        finally:
            with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
                cursor.execute(f"DROP TABLE {name}")

    @contextmanager
    def l5_lob_table(self):
        name = "PY_L5_LOB_" + uuid.uuid4().hex[:10].upper()
        binary_type, text_type = {
            "h2": ("BLOB", "CLOB"),
            "postgres": ("BYTEA", "TEXT"),
            "mysql": ("LONGBLOB", "LONGTEXT"),
            "mariadb": ("LONGBLOB", "LONGTEXT"),
            "oracle": ("BLOB", "CLOB"),
            "sqlserver": ("VARBINARY(MAX)", "NVARCHAR(MAX)"),
            "db2": ("BLOB(1M)", "CLOB(1M)"),
            "cockroachdb": ("BYTES", "STRING"),
        }[self.database]
        if self.database == "db2":
            schema = os.environ.get("OJP_TEST_DATABASE_SCHEMA", "DB2INST1")
            if not schema or not schema[0].isalpha() or not all(
                character.isalnum() or character == "_" for character in schema
            ):
                raise ValueError("OJP_TEST_DATABASE_SCHEMA must be a SQL identifier")
            name = f"{schema}.{name}"
        with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            cursor.execute(
                f"CREATE TABLE {name} (id INTEGER NOT NULL PRIMARY KEY, "
                f"binary_payload {binary_type}, text_payload {text_type})",
            )
        try:
            yield name
        finally:
            with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
                cursor.execute(f"DROP TABLE {name}")

    @contextmanager
    def l6_temporary_table(self, cursor):
        name = "PY_L6_" + uuid.uuid4().hex[:12].upper()
        if self.database == "h2":
            table = name
            create = f"CREATE LOCAL TEMPORARY TABLE {table} (id INTEGER, label VARCHAR(100))"
        elif self.database == "sqlserver":
            table = "#" + name
            create = f"CREATE TABLE {table} (id INTEGER, label VARCHAR(100))"
        elif self.database == "oracle":
            table = name
            create = (
                f"CREATE GLOBAL TEMPORARY TABLE {table} "
                "(id INTEGER, label VARCHAR(100)) ON COMMIT PRESERVE ROWS"
            )
        elif self.database == "db2":
            table = "SESSION." + name
            create = (
                f"DECLARE GLOBAL TEMPORARY TABLE {table} "
                "(id INTEGER, label VARCHAR(100)) ON COMMIT PRESERVE ROWS LOGGED"
            )
        else:
            table = name
            create = f"CREATE TEMPORARY TABLE {table} (id INTEGER, label VARCHAR(100))"
        if self.database == "cockroachdb":
            if not cursor.connection.autocommit:
                # CockroachDB requires serializable isolation for transactional DDL.
                cursor.connection.set_transaction_isolation(8)
            cursor.execute("SET experimental_enable_temp_tables = true")
        cursor.execute(create)
        try:
            yield table
        finally:
            if self.database == "oracle":
                cursor.execute(f"TRUNCATE TABLE {table}")
                cursor.execute(f"DROP TABLE {table}")

    @for_each_connection
    def test_l1_connection_factory_termination_and_closed_state(self):
        recorder = RPCRecorder()
        original_insecure_channel = grpc.insecure_channel
        original_secure_channel = grpc.secure_channel

        def insecure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_insecure_channel(*args, **kwargs), recorder)

        def secure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_secure_channel(*args, **kwargs), recorder)

        with patch("ojp.dbapi.grpc.insecure_channel", side_effect=insecure_channel_factory), patch(
            "ojp.dbapi.grpc.secure_channel", side_effect=secure_channel_factory,
        ):
            self.clear_connection_cache()
            first = self.connect(autocommit=True)
            second = None
            try:
                second = self.connect(autocommit=True)
                for connection in (first, second):
                    with connection.cursor() as cursor:
                        cursor.execute(self.scalar_query())
                        self.assertEqual(cursor.fetchone(), (1,))
                self.assertIsNot(first, second, "connect() must return distinct virtual connections")
                self.assertNotEqual(
                    first._session.sessionUUID,
                    second._session.sessionUUID,
                    "separate virtual connections must have separate server sessions",
                )
                cursor = first.cursor()
                first_session = first._session.sessionUUID
                first.close()
                self.assertIn(
                    first_session,
                    recorder.terminated_sessions,
                    "close() must synchronously terminate the server session",
                )
                first.close()
                self.assertTrue(first.closed)
                self.assertTrue(cursor.closed, "closing a connection must invalidate its cursors")
                with self.assertRaises(ojp.InterfaceError):
                    first.cursor()
                with self.assertRaises(ojp.InterfaceError):
                    cursor.execute("SELECT 1")
            finally:
                first.close()
                if second is not None:
                    second.close()
            self.assertIn("connect", recorder.methods)
            self.assertIn("terminateSession", recorder.methods)

    @for_each_connection
    def test_l1_public_crud_empty_result_sql_error_and_rpc_path(self):
        recorder = RPCRecorder()
        original_insecure_channel = grpc.insecure_channel
        original_secure_channel = grpc.secure_channel

        def insecure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_insecure_channel(*args, **kwargs), recorder)

        def secure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_secure_channel(*args, **kwargs), recorder)

        channel_patches = (
            patch("ojp.dbapi.grpc.insecure_channel", side_effect=insecure_channel_factory),
            patch("ojp.dbapi.grpc.secure_channel", side_effect=secure_channel_factory),
        )
        with self.table() as table, channel_patches[0], channel_patches[1]:
            self.clear_connection_cache()
            with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
                cursor.execute(self.scalar_query())
                self.assertEqual(cursor.fetchone(), (1,))

                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "first"))
                self.assertEqual(cursor.rowcount, 1)
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (2, "second"))
                self.assertEqual(cursor.rowcount, 1)

                cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(cursor.rowcount, 2)
                self.assertEqual(cursor.fetchall(), [(1, "first"), (2, "second")])

                cursor.execute(f"UPDATE {table} SET label=? WHERE id=?", ("updated", 1))
                self.assertEqual(cursor.rowcount, 1)
                cursor.execute(f"SELECT id, label FROM {table} WHERE id=1")
                self.assertEqual(cursor.fetchall(), [(1, "updated")])
                cursor.execute(f"DELETE FROM {table} WHERE id=?", (2,))
                self.assertEqual(cursor.rowcount, 1)
                cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchall(), [(1, "updated")])
                cursor.execute(f"DELETE FROM {table} WHERE id=?", (99,))
                self.assertEqual(cursor.rowcount, 0)

                cursor.execute(f"SELECT id, label FROM {table} WHERE id < 0")
                self.assertEqual(cursor.rowcount, 0)
                self.assertEqual(cursor.description[0][0].upper(), "ID")
                self.assertEqual(cursor.fetchall(), [])

                with self.assertRaises(ojp.DatabaseError) as caught:
                    cursor.execute(f"SELECT * FROM {table}_MISSING")
                self.assertTrue(str(caught.exception), "SQL failures must retain a diagnostic")
                self.assertTrue(caught.exception.sqlstate, "SQL failures must retain SQLSTATE")

            self.assertTrue(
                {"connect", "executeQuery", "executeUpdate", "terminateSession"} <= recorder.methods,
                f"required L1 RPCs were not observed: {recorder.methods}",
            )

    @for_each_connection
    def test_l2_supported_scalar_types_nulls_and_result_metadata(self):
        timestamp_type = {
            "mysql": "TIMESTAMP(3)", "mariadb": "TIMESTAMP(3)", "sqlserver": "DATETIME2(3)",
        }.get(self.database, "TIMESTAMP")
        long_type = "NUMBER(19,0)" if self.database == "oracle" else "BIGINT"
        text_type = "NVARCHAR(100)" if self.database == "sqlserver" else "VARCHAR(100)"
        columns = (
            f"id INTEGER NOT NULL PRIMARY KEY, small_value SMALLINT, long_value {long_type}, "
            "double_value DOUBLE PRECISION, amount DECIMAL(20,5), "
            f"text_value {text_type}, day_value DATE, timestamp_value {timestamp_type}"
        )
        with self.l2_type_table(columns) as table_name, self.connect(
            autocommit=True,
        ) as connection, connection.cursor() as cursor:
            values = (
                1, -32768, 2**63 - 1, 1.25, Decimal("123456789012.34000"),
                "λ🙂", date(2026, 1, 2), datetime(2026, 1, 2, 3, 4, 5, 123000),
            )
            placeholders = ", ".join("?" for _ in values)
            cursor.execute(
                f"INSERT INTO {table_name} VALUES ({placeholders})",
                values,
            )
            self.assertEqual(cursor.rowcount, 1)

            selected_columns = (
                "id, small_value, long_value, double_value, amount, "
                "text_value, day_value, timestamp_value"
            )
            cursor.execute(f"SELECT {selected_columns} FROM {table_name} WHERE id=?", (1,))
            row = cursor.fetchone()
            self.assertEqual(row[0], 1)
            self.assertEqual(row[1:4], (-32768, 2**63 - 1, 1.25))
            self.assertEqual(row[4], Decimal("123456789012.34000"))
            expected_date = datetime(2026, 1, 2) if self.database == "oracle" else date(2026, 1, 2)
            self.assertEqual(row[5:7], ("λ🙂", expected_date))
            self.assertEqual(row[7], datetime(2026, 1, 2, 3, 4, 5, 123000))

            cursor.execute(f"SELECT {selected_columns} FROM {table_name} WHERE id < 0")
            self.assertEqual(len(cursor.description), len(values))
            self.assertTrue(all(len(item) == 7 for item in cursor.description))
            self.assertEqual(cursor.fetchall(), [])

            null_values = (2,) + (None,) * (len(values) - 1)
            cursor.execute(
                f"INSERT INTO {table_name} VALUES ({placeholders})",
                null_values,
            )
            cursor.execute(f"SELECT {selected_columns} FROM {table_name} WHERE id=2")
            self.assertEqual(cursor.fetchone(), null_values)

    @for_each_connection
    def test_l2_h2_boolean_binary_and_time(self):
        if self.database != "h2":
            self.skipTest("H2-specific scalar types")
        with self.l2_type_table(
            "id INTEGER PRIMARY KEY, flag BOOLEAN, payload VARBINARY(16), "
            "time_value TIME",
        ) as table, self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            values = (1, True, b"\x00\xff", time(3, 4, 5))
            cursor.execute(f"INSERT INTO {table} VALUES (?, ?, ?, ?)", values)
            cursor.execute(f"SELECT flag, payload, time_value FROM {table} WHERE id=?", (1,))
            self.assertEqual(cursor.fetchone(), values[1:])

    @for_each_connection
    def test_l2_postgres_family_boolean_byte_types_and_time(self):
        if self.database not in {"postgres", "cockroachdb"}:
            self.skipTest("PostgreSQL/CockroachDB scalar types")
        binary_type = "BYTEA" if self.database == "postgres" else "BYTES"
        with self.l2_type_table(
            f"id INTEGER PRIMARY KEY, flag BOOLEAN, payload {binary_type}, time_value TIME",
        ) as table, self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            values = (1, False, b"\x00\xff", time(23, 59, 58))
            cursor.execute(f"INSERT INTO {table} VALUES (?, ?, ?, ?)", values)
            cursor.execute(f"SELECT flag, payload, time_value FROM {table} WHERE id=?", (1,))
            self.assertEqual(cursor.fetchone(), values[1:])

    @for_each_connection
    def test_l2_mysql_family_boolean_binary_and_time(self):
        if self.database not in {"mysql", "mariadb"}:
            self.skipTest("MySQL/MariaDB scalar types")
        with self.l2_type_table(
            "id INTEGER NOT NULL PRIMARY KEY, flag BOOLEAN, payload VARBINARY(16), time_value TIME",
        ) as table, self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            values = (1, True, b"\x00\xff", time(12, 34, 56))
            cursor.execute(f"INSERT INTO {table} VALUES (?, ?, ?, ?)", values)
            cursor.execute(f"SELECT flag, payload, time_value FROM {table} WHERE id=?", (1,))
            row = cursor.fetchone()
            self.assertTrue(bool(row[0]))
            self.assertEqual(row[1:], values[2:])

    @for_each_connection
    def test_l2_oracle_number_raw_and_datetime(self):
        if self.database != "oracle":
            self.skipTest("Oracle-specific scalar types")
        with self.l2_type_table(
            "id NUMBER PRIMARY KEY, flag NUMBER(1), payload RAW(16), "
            "created DATE, amount NUMBER(38,10)",
        ) as table, self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            amount = Decimal("12345678901234567890.1234567890")
            cursor.execute(
                f"INSERT INTO {table} VALUES (?, ?, ?, ?, ?)",
                (1, True, b"\x00\xff", datetime(2026, 1, 2, 3, 4, 5), amount),
            )
            cursor.execute(f"SELECT flag, payload, created, amount FROM {table} WHERE id=?", (1,))
            row = cursor.fetchone()
            self.assertTrue(bool(row[0]))
            self.assertEqual(row[1], b"\x00\xff")
            self.assertEqual(row[2], datetime(2026, 1, 2, 3, 4, 5))
            self.assertEqual(row[3], amount)

    @for_each_connection
    def test_l2_sqlserver_bit_binary_and_datetime2(self):
        if self.database != "sqlserver":
            self.skipTest("SQL Server-specific scalar types")
        with self.l2_type_table(
            "id INTEGER PRIMARY KEY, flag BIT, payload VARBINARY(16), "
            "created DATETIME2(6)",
        ) as table, self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            created = datetime(2026, 1, 2, 3, 4, 5, 123000)
            cursor.execute(
                f"INSERT INTO {table} VALUES (?, ?, ?, ?)",
                (1, True, b"\x00\xff", created),
            )
            cursor.execute(f"SELECT flag, payload, created FROM {table} WHERE id=?", (1,))
            self.assertEqual(cursor.fetchone(), (True, b"\x00\xff", created))

    @for_each_connection
    def test_l2_db2_boolean_binary_and_time(self):
        if self.database != "db2":
            self.skipTest("DB2-specific scalar types")
        with self.l2_type_table(
            "id INTEGER NOT NULL PRIMARY KEY, flag BOOLEAN, payload VARBINARY(16), time_value TIME",
        ) as table, self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            values = (1, True, b"\x00\xff", time(12, 34, 56))
            cursor.execute(f"INSERT INTO {table} VALUES (?, ?, ?, ?)", values)
            cursor.execute(f"SELECT flag, payload, time_value FROM {table} WHERE id=?", (1,))
            self.assertEqual(cursor.fetchone(), values[1:])

    @for_each_connection
    def test_l2_statement_and_prepared_parameter_reexecution(self):
        with self.table() as table, self.connect(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} VALUES (1, 'plain statement', NULL, NULL)")
                self.assertEqual(cursor.rowcount, 1)
                self.assertIsNone(cursor.description)

                cursor.execute(f"SELECT label FROM {table} WHERE id=?", (1,))
                self.assertEqual(cursor.fetchone(), ("plain statement",))
                self.assertEqual(len(cursor.description[0]), 7)
                cursor.execute(f"SELECT label FROM {table} WHERE id=?", (2,))
                self.assertEqual(cursor.fetchall(), [])
                self.assertEqual(cursor.rowcount, 0)
                self.assertEqual(len(cursor.description), 1)

                cursor.executemany(
                    f"INSERT INTO {table} (id, label) VALUES (?, ?)",
                    [(2, "first batch row"), (3, "second batch row")],
                )
                self.assertEqual(cursor.rowcount, 2)
                cursor.executemany(
                    f"UPDATE {table} SET label=? WHERE id=?",
                    [("first updated", 2), ("second updated", 3)],
                )
                self.assertEqual(cursor.rowcount, 2)
                cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchall(), [
                    (1, "plain statement"),
                    (2, "first updated"),
                    (3, "second updated"),
                ])

    @for_each_connection
    def test_l2_generated_keys_and_lastrowid(self):
        with self.generated_key_table() as table, self.connect(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute(
                    f"INSERT INTO {table} (label) VALUES (?)",
                    ("generated",),
                    return_generated_keys=True,
                )
                self.assertEqual(cursor.rowcount, 1)
                self.assertIsNotNone(cursor.lastrowid)
                self.assertEqual(len(cursor.generated_keys), 1)
                self.assertEqual(cursor.generated_keys[0][0], cursor.lastrowid)
                if self.database == "oracle":
                    generated_rowid = cursor.lastrowid
                    cursor.execute(f"SELECT ROWID FROM {table} WHERE label=?", ("generated",))
                    self.assertEqual(cursor.fetchone(), (generated_rowid,))
                else:
                    cursor.execute(f"SELECT label FROM {table} WHERE id=?", (cursor.lastrowid,))
                    self.assertEqual(cursor.fetchone(), ("generated",))

    @for_each_connection
    def test_l2_typed_parameters_precision_and_dates(self):
        with self.table() as table:
            with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
                cursor.execute(
                    f"INSERT INTO {table} VALUES (?, ?, ?, ?)",
                    (1, "typed", Decimal("123456789012.34000"), date(2026, 1, 2)),
                )
                self.assertEqual(cursor.rowcount, 1)
                cursor.execute(f"SELECT id, label, amount, created FROM {table}")
                expected_date = datetime(2026, 1, 2) if self.database == "oracle" else date(2026, 1, 2)
                self.assertEqual(cursor.fetchall(), [
                    (1, "typed", Decimal("123456789012.34000"), expected_date),
                ])

    @for_each_connection
    def test_l4_commit_rollback_and_close_visibility(self):
        with self.table() as table, closing(self.connect()) as writer, self.connect(autocommit=True) as observer:
            def rows():
                with observer.cursor() as cursor:
                    cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                    return cursor.fetchall()

            with writer.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "before"))
                self.assertEqual(cursor.rowcount, 1)
                self.assertEqual(rows(), [], "uncommitted inserts must not be visible to another connection")

                writer.commit()
                self.assertEqual(rows(), [(1, "before")], "commit must make the insert visible")

                cursor.execute(f"UPDATE {table} SET label=? WHERE id=?", ("rolled back", 1))
                self.assertEqual(cursor.rowcount, 1)
                self.assertEqual(rows(), [(1, "before")], "uncommitted updates must remain isolated")
                writer.rollback()
                self.assertEqual(rows(), [(1, "before")], "rollback must restore the committed value")

                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (2, "closed"))
                self.assertEqual(cursor.rowcount, 1)

            writer.close()
            self.assertEqual(rows(), [(1, "before")], "closing must roll back pending changes")

    @for_each_connection
    def test_l4_autocommit_writes_are_visible_without_commit(self):
        with self.table() as table, self.connect(autocommit=True) as writer:
            with self.connect(autocommit=True) as observer, writer.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "autocommitted"))
                self.assertEqual(cursor.rowcount, 1)
                with observer.cursor() as read:
                    read.execute(f"SELECT id, label FROM {table}")
                    self.assertEqual(read.fetchall(), [(1, "autocommitted")])

    @for_each_connection
    def test_l4_connection_context_commits_and_rolls_back(self):
        with self.table() as table, self.connect(autocommit=True) as observer:
            def rows():
                with observer.cursor() as cursor:
                    cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                    return cursor.fetchall()

            with self.connect() as connection, connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "context commit"))
                self.assertEqual(cursor.rowcount, 1)
            self.assertTrue(connection.closed)
            self.assertEqual(rows(), [(1, "context commit")])

            with self.assertRaisesRegex(ValueError, "context rollback"):
                with self.connect() as connection, connection.cursor() as cursor:
                    cursor.execute(
                        f"INSERT INTO {table} (id, label) VALUES (?, ?)",
                        (2, "context rollback"),
                    )
                    self.assertEqual(cursor.rowcount, 1)
                    raise ValueError("context rollback")
            self.assertTrue(connection.closed)
            self.assertEqual(rows(), [(1, "context commit")])

    @for_each_connection
    def test_l4_transaction_isolation_round_trip(self):
        with self.connect() as connection:
            original = connection.get_transaction_isolation()
            self.assertIn(original, (1, 2, 4, 8))
            requested = (8 if self.database == "oracle" else 4) if original == 2 else 2
            try:
                connection.set_transaction_isolation(requested)
                self.assertEqual(connection.get_transaction_isolation(), requested)
            finally:
                connection.set_transaction_isolation(original)
            self.assertEqual(connection.get_transaction_isolation(), original)

    @for_each_connection
    def test_l4_unnamed_savepoint_rolls_back_later_work(self):
        with self.table() as table, self.connect() as connection, self.connect(autocommit=True) as observer:
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "before"))
                self.assertEqual(cursor.rowcount, 1)
                savepoint = connection.savepoint()
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (2, "after"))
                self.assertEqual(cursor.rowcount, 1)
                connection.rollback_to(savepoint)

                cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchall(), [(1, "before")])
                connection.commit()

            with observer.cursor() as read:
                read.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(read.fetchall(), [(1, "before")])

    @for_each_connection
    def test_l4_savepoint_can_start_the_first_transaction_operation(self):
        with self.table() as table, self.connect() as connection, self.connect(autocommit=True) as observer:
            savepoint = connection.savepoint("python_first_operation")
            self.assertTrue(connection._session.transactionInfo.transactionUUID)
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "rolled back"))
                self.assertEqual(cursor.rowcount, 1)
                connection.rollback_to(savepoint)
                connection.commit()
                with observer.cursor() as read:
                    read.execute(f"SELECT id, label FROM {table}")
                    self.assertEqual(read.fetchall(), [])

                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (2, "committed"))
                self.assertEqual(cursor.rowcount, 1)
                connection.commit()

            with observer.cursor() as read:
                read.execute(f"SELECT id, label FROM {table}")
                self.assertEqual(read.fetchall(), [(2, "committed")])

    @for_each_connection
    def test_l4_nested_savepoints_partially_rollback_and_release(self):
        with self.table() as table, self.connect() as connection:
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "before"))
                self.assertEqual(cursor.rowcount, 1)
                first = connection.savepoint("python_first")

                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (2, "middle"))
                self.assertEqual(cursor.rowcount, 1)
                second = connection.savepoint("python_second")

                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (3, "after"))
                self.assertEqual(cursor.rowcount, 1)
                cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchall(), [
                    (1, "before"), (2, "middle"), (3, "after"),
                ])

                connection.rollback_to(second)
                cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchall(), [
                    (1, "before"), (2, "middle"),
                ], "rollback to the later savepoint must preserve earlier work")

                connection.rollback_to(first)
                cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchall(), [
                    (1, "before"),
                ], "rollback to the earlier savepoint must undo all later work")

                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (4, "release"))
                self.assertEqual(cursor.rowcount, 1)
                releasable = connection.savepoint("python_release")
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (5, "released"))
                self.assertEqual(cursor.rowcount, 1)

                if self.database in {"oracle", "sqlserver"}:
                    with self.assertRaises(ojp.DatabaseError):
                        connection.release_savepoint(releasable)
                    connection.rollback_to(releasable)
                    cursor.execute(f"SELECT id FROM {table} ORDER BY id")
                    self.assertEqual(cursor.fetchall(), [(1,), (4,)])
                else:
                    connection.release_savepoint(releasable)
                    with self.assertRaises(ojp.ProgrammingError):
                        connection.rollback_to(releasable)
                    cursor.execute(f"SELECT id FROM {table} ORDER BY id")
                    self.assertEqual(cursor.fetchall(), [(1,), (4,), (5,)])
                connection.commit()

    @for_each_connection
    def test_l4_savepoint_is_invalid_after_commit(self):
        with self.table() as table, self.connect() as connection, self.connect(autocommit=True) as observer:
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "committed"))
                self.assertEqual(cursor.rowcount, 1)
                savepoint = connection.savepoint("python_commit")
                connection.commit()
                with self.assertRaises(ojp.ProgrammingError):
                    connection.rollback_to(savepoint)

            with observer.cursor() as read:
                read.execute(f"SELECT id, label FROM {table}")
                self.assertEqual(read.fetchall(), [(1, "committed")])

    @for_each_connection
    def test_l4_savepoint_is_invalid_after_rollback(self):
        with self.table() as table, self.connect() as connection, self.connect(autocommit=True) as observer:
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "rolled back"))
                self.assertEqual(cursor.rowcount, 1)
                savepoint = connection.savepoint("python_rollback")
                connection.rollback()
                with self.assertRaises(ojp.ProgrammingError):
                    connection.rollback_to(savepoint)

            with observer.cursor() as read:
                read.execute(f"SELECT id, label FROM {table}")
                self.assertEqual(read.fetchall(), [])

    @for_each_connection
    def test_l4_savepoints_reject_handles_from_another_connection(self):
        with self.table() as table, self.connect() as connection, self.connect() as other:
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "first"))
                self.assertEqual(cursor.rowcount, 1)
                savepoint = connection.savepoint("python_owner")
                with self.assertRaises(ojp.ProgrammingError):
                    other.rollback_to(savepoint)
                connection.rollback()

    @for_each_connection
    def test_l3_streamed_result_pagination_metadata_and_cleanup(self):
        recorder = RPCRecorder()
        original_insecure_channel = grpc.insecure_channel
        original_secure_channel = grpc.secure_channel

        def insecure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_insecure_channel(*args, **kwargs), recorder)

        def secure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_secure_channel(*args, **kwargs), recorder)

        with self.table() as table:
            with patch("ojp.dbapi.grpc.insecure_channel", side_effect=insecure_channel_factory), patch(
                "ojp.dbapi.grpc.secure_channel", side_effect=secure_channel_factory,
            ):
                with self.connect(autocommit=True) as connection:
                    with connection.cursor() as cursor:
                        cursor.executemany(
                            f"INSERT INTO {table} (id, label) VALUES (?, ?)",
                            [(index, str(index)) for index in range(1, 206)],
                        )
                        self.assertEqual(cursor.rowcount, 205)

                        cursor.execute(f"SELECT id, label FROM {table} WHERE id < 0")
                        self.assertEqual(cursor.rowcount, 0)
                        self.assertEqual(
                            tuple(column[0].upper() for column in cursor.description),
                            ("ID", "LABEL"),
                        )
                        self.assertTrue(all(len(column) == 7 for column in cursor.description))
                        self.assertIsNone(cursor.fetchone())
                        self.assertEqual(cursor.fetchmany(), [])
                        self.assertEqual(cursor.fetchall(), [])

                        cursor.execute(f"SELECT id, label FROM {table} WHERE id=205")
                        self.assertEqual(cursor.rowcount, 1)
                        self.assertEqual(cursor.fetchone(), (205, "205"))
                        self.assertIsNone(cursor.fetchone())

                        cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                        self.assertEqual(cursor.rowcount, 205)
                        self.assertEqual(cursor.fetchone(), (1, "1"))
                        self.assertEqual(
                            cursor.fetchmany(100),
                            [(index, str(index)) for index in range(2, 102)],
                        )
                        self.assertEqual(
                            cursor.fetchall(),
                            [(index, str(index)) for index in range(102, 206)],
                        )
                        self.assertIsNone(cursor.fetchone())
                        self.assertEqual(cursor.fetchmany(), [])

                        early = connection.cursor()
                        early.execute(f"SELECT id FROM {table} ORDER BY id")
                        self.assertEqual(early.fetchone(), (1,))
                        early.close()
                        with self.assertRaises(ojp.InterfaceError):
                            early.fetchone()

                        cursor.execute(
                            f"WITH selected_rows AS (SELECT id, label FROM {table}) "
                            "SELECT id, label FROM selected_rows ORDER BY id",
                        )
                        self.assertEqual(cursor.rowcount, 205)
                        self.assertEqual(
                            cursor.fetchmany(100),
                            [(index, str(index)) for index in range(1, 101)],
                        )
                        self.assertEqual(
                            cursor.fetchall(),
                            [(index, str(index)) for index in range(101, 206)],
                        )
                        self.assertIsNone(cursor.fetchone())

            self.assertIn("executeQuery", recorder.methods)
            self.assertIn("fetchNextRows", recorder.methods)
            self.assertTrue(
                any(resource_type == pb.RES_RESULT_SET for resource_type, _ in recorder.closed_resources),
                "completed and early-closed query results must be closed on the server",
            )

    @for_each_connection
    def test_large_binary_and_unicode_text_values(self):
        if self.database not in {"postgres", "cockroachdb"}:
            self.skipTest("large BYTEA/TEXT test is PostgreSQL-compatible")
        table = "PY_DBAPI_LOB_" + uuid.uuid4().hex.upper()
        binary = bytes(range(256)) * 4096
        text = "λ🙂" * 250_000
        with self.connect(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute(f"CREATE TABLE {table} (id INTEGER PRIMARY KEY, payload BYTEA, body TEXT)")
                try:
                    cursor.execute(
                        f"INSERT INTO {table} VALUES (?, ?, ?)", (1, binary, text),
                    )
                    cursor.executemany(
                        f"INSERT INTO {table} VALUES (?, ?, ?)",
                        [(2, None, None), (3, b"", "")],
                    )
                    cursor.execute(f"SELECT payload, body FROM {table} WHERE id=1")
                    self.assertEqual(cursor.fetchone(), (binary, text))
                    cursor.execute(f"SELECT payload, body FROM {table} WHERE id=2")
                    self.assertEqual(cursor.fetchone(), (None, None))
                    cursor.execute(f"SELECT payload, body FROM {table} WHERE id=3")
                    self.assertEqual(cursor.fetchone(), (b"", ""))
                finally:
                    cursor.execute(f"DROP TABLE {table}")

    @for_each_connection
    def test_l5_binary_stream_round_trip_large_empty_null_and_chunking(self):
        size = {
            "db2": 512 * 1024,
            "oracle": 1024 * 1024 + 128,
            "sqlserver": 1024 * 1024 + 128,
            "cockroachdb": 3 * 1024 * 1024,
        }.get(self.database, 512 * 1024)
        binary = bytes(range(256)) * (size // 256) + bytes(range(size % 256))
        recorder = RPCRecorder()
        original_insecure_channel = grpc.insecure_channel
        original_secure_channel = grpc.secure_channel

        def insecure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_insecure_channel(*args, **kwargs), recorder)

        def secure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_secure_channel(*args, **kwargs), recorder)

        with self.l5_lob_table() as table, patch(
            "ojp.dbapi.grpc.insecure_channel", side_effect=insecure_channel_factory,
        ), patch("ojp.dbapi.grpc.secure_channel", side_effect=secure_channel_factory):
            with self.connect() as connection, connection.cursor() as cursor:
                for identifier, payload in ((1, binary), (2, b""), (3, None)):
                    cursor.execute(
                        f"INSERT INTO {table} (id, binary_payload) VALUES (?, ?)",
                        (identifier, io.BytesIO(payload) if payload is not None else None),
                    )
                    self.assertEqual(cursor.rowcount, 1)
                connection.commit()

                cursor.execute(f"SELECT id, binary_payload FROM {table} ORDER BY id")
                empty_binary = None if self.database == "oracle" else b""
                self.assertEqual(cursor.fetchall(), [(1, binary), (2, empty_binary), (3, None)])
                if self.database == "oracle":
                    cursor.execute(f"SELECT id FROM {table} WHERE binary_payload IS NULL ORDER BY id")
                    self.assertEqual(cursor.fetchall(), [(2,), (3,)])

        self.assertIn(pb.PT_BINARY_STREAM, recorder.parameter_types)
        if self.database in {"sqlserver", "db2"}:
            self.assertGreaterEqual(len(recorder.fetch_sizes), 2)
            self.assertEqual(set(recorder.fetch_sizes), {1})

    @for_each_connection
    def test_l5_character_stream_round_trip_unicode_empty_null_and_read_rpc(self):
        text = "λ🙂漢字\n" * 50_000
        recorder = RPCRecorder()
        original_insecure_channel = grpc.insecure_channel
        original_secure_channel = grpc.secure_channel

        def insecure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_insecure_channel(*args, **kwargs), recorder)

        def secure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_secure_channel(*args, **kwargs), recorder)

        with self.l5_lob_table() as table, patch(
            "ojp.dbapi.grpc.insecure_channel", side_effect=insecure_channel_factory,
        ), patch("ojp.dbapi.grpc.secure_channel", side_effect=secure_channel_factory):
            with self.connect() as connection, connection.cursor() as cursor:
                for identifier, payload in ((1, text), (2, ""), (3, None)):
                    cursor.execute(
                        f"INSERT INTO {table} (id, text_payload) VALUES (?, ?)",
                        (identifier, io.StringIO(payload) if payload is not None else None),
                    )
                    self.assertEqual(cursor.rowcount, 1)
                connection.commit()

                cursor.execute(f"SELECT id, text_payload FROM {table} ORDER BY id")
                empty_text = None if self.database == "oracle" else ""
                self.assertEqual(cursor.fetchall(), [(1, text), (2, empty_text), (3, None)])
                if self.database == "oracle":
                    cursor.execute(f"SELECT id FROM {table} WHERE text_payload IS NULL ORDER BY id")
                    self.assertEqual(cursor.fetchall(), [(2,), (3,)])

        self.assertIn(pb.PT_CHARACTER_READER, recorder.parameter_types)
        if self.database in {"h2", "mysql", "mariadb", "oracle", "db2"}:
            self.assertIn("readLob", recorder.methods)
            self.assertTrue(
                all(request.lobReference.lobType == pb.LT_CLOB for request in recorder.lob_reads),
                "hydrated CLOB results must use the CLOB read protocol",
            )

    @for_each_connection
    def test_l5_executemany_rebinds_distinct_lob_streams(self):
        with self.l5_lob_table() as table, self.connect() as connection, connection.cursor() as cursor:
            cursor.executemany(
                f"INSERT INTO {table} (id, binary_payload, text_payload) VALUES (?, ?, ?)",
                [
                    (1, io.BytesIO(b"\x00first\xff"), io.StringIO("first λ🙂")),
                    (2, io.BytesIO(b"\x00second\xff"), io.StringIO("second 漢字")),
                ],
            )
            self.assertEqual(cursor.rowcount, 2)
            connection.commit()

            cursor.execute(
                f"SELECT id, binary_payload, text_payload FROM {table} ORDER BY id",
            )
            self.assertEqual(cursor.fetchall(), [
                (1, b"\x00first\xff", "first λ🙂"),
                (2, b"\x00second\xff", "second 漢字"),
            ])

    @for_each_connection
    def test_l6_multinode_health_selection_and_session_affinity(self):
        endpoints = tuple(self.endpoint.split(","))
        if len(endpoints) < 2:
            self.skipTest("configure at least two OJP endpoints")
        expected = tuple(os.environ.get(
            "OJP_TEST_DATABASE_EXPECTED_HEALTHY", ",".join(endpoints),
        ).split(","))
        if not set(expected) <= set(endpoints):
            raise ValueError("expected healthy endpoints must be in the configured endpoint list")

        selected = set()
        with self.endpoint_recorders() as recorders:
            sessions = []
            for _ in range(len(expected) * 2):
                with self.connect(autocommit=True) as connection:
                    self.assertEqual(set(connection._healthy_endpoints), set(expected))
                    with connection.cursor() as cursor, self.l6_temporary_table(cursor) as table:
                        cursor.execute(f"INSERT INTO {table} VALUES (42, 'affinity')")
                        endpoint = connection._route_endpoint(connection._session)
                        session_uuid = connection._session.sessionUUID
                        self.assertTrue(session_uuid)
                        cursor.execute(f"SELECT id, label FROM {table}")
                        self.assertEqual(cursor.fetchall(), [(42, "affinity")])
                        self.assertEqual(connection._route_endpoint(connection._session), endpoint)
                        self.assertEqual(connection._session.sessionUUID, session_uuid)
                        selected.add(endpoint)
                        sessions.append((session_uuid, endpoint))
        self.assertEqual(selected, set(expected))
        for session_uuid, endpoint in sessions:
            self.assert_endpoint_routing(recorders, session_uuid, endpoint)

    @for_each_connection
    def test_l6_temporary_session_state_survives_commit_and_rollback(self):
        endpoints = tuple(self.endpoint.split(","))
        if len(endpoints) < 2:
            self.skipTest("configure at least two OJP endpoints")
        with self.endpoint_recorders() as recorders:
            with self.connect() as connection, connection.cursor() as cursor:
                with self.l6_temporary_table(cursor) as table:
                    target = connection._route_endpoint(connection._session)
                    session_uuid = connection._session.sessionUUID
                    self.assertTrue(session_uuid)
                    cursor.execute(f"INSERT INTO {table} VALUES (?, ?)", (1, "committed"))
                    self.assertEqual(cursor.rowcount, 1)
                    connection.commit()

                    cursor.execute(f"UPDATE {table} SET label=? WHERE id=?", ("rolled back", 1))
                    self.assertEqual(cursor.rowcount, 1)
                    connection.rollback()

                    cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                    self.assertEqual(cursor.fetchall(), [(1, "committed")])
                    self.assertEqual(connection._session.sessionUUID, session_uuid)
                    self.assertEqual(connection._route_endpoint(connection._session), target)
            self.assertTrue(connection.closed)
        self.assert_endpoint_routing(recorders, session_uuid, target)

    @for_each_connection
    def test_l6_unavailable_bound_server_is_not_retried_on_another_endpoint(self):
        endpoints = tuple(self.endpoint.split(","))
        if len(endpoints) < 2:
            self.skipTest("configure at least two OJP endpoints")
        with self.endpoint_recorders() as recorders:
            connection = self.connect(autocommit=True)
            target = None
            original_stub = None
            try:
                with connection.cursor() as cursor:
                    cursor.execute(self.scalar_query())
                    self.assertEqual(cursor.fetchone(), (1,))
                    target = connection._route_endpoint(connection._session)
                    alternate_healthy = set(connection._healthy_endpoints) - {target}
                    if not alternate_healthy:
                        self.skipTest("configure two healthy OJP endpoints")
                    session_uuid = connection._session.sessionUUID
                    original_stub = connection._stubs[target]
                    connection._stubs[target] = UnavailableQueryStub(original_stub)
                    with self.assertRaises(ojp.OperationalError):
                        cursor.execute(self.scalar_query())
                self.assertEqual(connection._route_endpoint(connection._session), target)
                for endpoint in alternate_healthy:
                    self.assertFalse(
                        any(call[0] == "executeQuery" for call in recorders[endpoint].calls),
                        "an unavailable sticky session must not execute on another OJP server",
                    )
            finally:
                if original_stub is not None:
                    connection._stubs[target] = original_stub
                connection.close()
            self.assertTrue(connection.closed)
        self.assert_endpoint_routing(recorders, session_uuid, target)

    @for_each_connection
    def test_l7_health_balancing_cluster_propagation_and_conn_hash_cache(self):
        configured = tuple(self.endpoint.split(","))
        if len(configured) < 2:
            self.skipTest("configure at least two OJP endpoints")
        expected_healthy = tuple(os.environ.get(
            "OJP_TEST_DATABASE_EXPECTED_HEALTHY", ",".join(configured),
        ).split(","))
        if not expected_healthy or not set(expected_healthy) <= set(configured):
            raise ValueError("configure at least one expected healthy OJP endpoint")

        unavailable = "127.0.0.1:1"
        if unavailable in configured:
            raise ValueError("the health-probe endpoint must not duplicate a configured endpoint")
        endpoints = (unavailable, *configured)
        expected_health = ";".join(
            f"{endpoint}({'UP' if endpoint in expected_healthy else 'DOWN'})"
            for endpoint in endpoints
        )
        key = self.connection_cache_key()
        original_endpoint = self.endpoint
        self.endpoint = ",".join(endpoints)
        connections = []
        sessions = []
        with dbapi_module._CONNECTION_CACHE_LOCK:
            dbapi_module._CONNECTION_CACHE.pop(key, None)
            dbapi_module._CONNECTION_HEALTH.pop(key, None)
        try:
            with self.endpoint_recorders() as recorders:
                for _ in range(len(expected_healthy) * 2):
                    connection = self.connect(autocommit=True)
                    connections.append(connection)
                    self.assertEqual(set(connection._healthy_endpoints), set(expected_healthy))
                    self.assertEqual(connection._session.connHash, connections[0]._session.connHash)
                    with connection.cursor() as cursor:
                        cursor.execute(self.scalar_query())
                        self.assertEqual(cursor.fetchall(), [(1,)])
                    target = connection._route_endpoint(connection._session)
                    session_uuid = connection._session.sessionUUID
                    self.assertTrue(session_uuid)
                    self.assertEqual(connection._session.targetServer, target)
                    self.assertIn(target, expected_healthy)
                    sessions.append((session_uuid, target))

                self.assertEqual(
                    {connection._endpoint for connection in connections},
                    set(expected_healthy),
                    "least-active selection with round-robin ties must use each healthy node",
                )
                selections = {
                    endpoint: sum(connection._endpoint == endpoint for connection in connections)
                    for endpoint in expected_healthy
                }
                self.assertLessEqual(
                    max(selections.values()) - min(selections.values()), 1,
                    f"balanced connection counts should differ by at most one: {selections}",
                )
                for endpoint in expected_healthy:
                    self.assertEqual(
                        len(recorders[endpoint].connect_requests), 1,
                        "the first cache miss must initialize each healthy server pool",
                    )
                    for cluster_health, server_endpoints in recorders[endpoint].connect_requests:
                        self.assertEqual(server_endpoints, endpoints)
                        self.assertEqual(cluster_health, expected_health)
                self.assertEqual(recorders[unavailable].connect_requests, [])
                for connection in connections:
                    connection.close()
                for session_uuid, target in sessions:
                    self.assert_endpoint_routing(recorders, session_uuid, target)
        finally:
            try:
                for connection in connections:
                    connection.close()
            finally:
                self.endpoint = original_endpoint
                with dbapi_module._CONNECTION_CACHE_LOCK:
                    dbapi_module._CONNECTION_CACHE.pop(key, None)
                    dbapi_module._CONNECTION_HEALTH.pop(key, None)

    @for_each_connection
    def test_l7_stateless_not_found_reconnects_and_retries_once(self):
        endpoints = tuple(self.endpoint.split(","))
        if len(endpoints) < 2:
            self.skipTest("configure at least two OJP endpoints")
        key = self.connection_cache_key()
        with dbapi_module._CONNECTION_CACHE_LOCK:
            dbapi_module._CONNECTION_CACHE.pop(key, None)
            dbapi_module._CONNECTION_HEALTH.pop(key, None)

        with self.endpoint_recorders() as recorders:
            connection = self.connect(autocommit=True)
            target = connection._endpoint
            original_stub = connection._stubs[target]
            retry_stub = NotFoundOnceCallResourceStub(original_stub)
            connection._stubs[target] = retry_stub
            try:
                with connection.cursor() as cursor:
                    cursor.execute(self.scalar_query())
                    self.assertEqual(cursor.fetchall(), [(1,)])
                    self.assertEqual(cursor.rowcount, 1)
                self.assertEqual(retry_stub.retries, 1)
                self.assertEqual(connection._route_endpoint(connection._session), target)
                self.assertTrue(connection._session.sessionUUID)
                cached = dbapi_module._cached_connection(key)
                self.assertIsNotNone(cached, "recovery must restore the shared pool cache")
                self.assertEqual(
                    cached[0], connection._session.connHash,
                    "the refreshed pool identity must replace the stale cache entry",
                )
                self.assertEqual(
                    len(recorders[target].connect_requests), 2,
                    "a stale pool must be reconnected once before retrying the operation",
                )
                session_uuid = connection._session.sessionUUID
                connection.close()
                self.assert_endpoint_routing(
                    recorders, session_uuid, target,
                )
            finally:
                try:
                    connection._stubs[target] = original_stub
                    connection.close()
                finally:
                    with dbapi_module._CONNECTION_CACHE_LOCK:
                        dbapi_module._CONNECTION_CACHE.pop(key, None)
                        dbapi_module._CONNECTION_HEALTH.pop(key, None)

    def l8_cluster(self):
        endpoints = tuple(self.endpoint.split(","))
        if len(endpoints) < 2 or set(endpoints) != set(os.environ.get(
            "OJP_TEST_DATABASE_EXPECTED_HEALTHY", self.endpoint,
        ).split(",")):
            self.skipTest("configure two healthy OJP endpoints")
        return endpoints

    def assert_scalar(self, connection):
        with connection.cursor() as cursor:
            cursor.execute(self.scalar_query())
            self.assertEqual(cursor.fetchall(), [(1,)])
            self.assertEqual(cursor.rowcount, 1)

    def wait_for(self, predicate, message, timeout=12):
        deadline = clock.monotonic() + timeout
        while clock.monotonic() < deadline:
            if predicate():
                return
            clock.sleep(0.025)
        self.fail(message)

    @for_each_connection
    def test_l8_stateless_failover_once_then_consistent_queries(self):
        self.l8_cluster()
        with self.endpoint_recorders() as recorders, closing(self.connect(
            autocommit=True, retry_attempts=1, retry_delay=0,
        )) as connection:
            failed = connection._endpoint
            primary = recorders[failed]
            primary.faults["callResource"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            primary.faults["Check"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            self.assert_scalar(connection)
            survivor = connection._endpoint
            self.assertNotEqual(survivor, failed)
            self.assertEqual([call[0] for call in primary.calls].count("callResource"), 1)
            self.assertFalse(any(call[0] == "executeQuery" for call in primary.calls))
            for _ in range(4):
                self.assert_scalar(connection)
            self.assertNotIn(failed, connection._healthy_endpoints)
            self.assertIn(survivor, connection._healthy_endpoints)
            self.wait_for(
                lambda: any(f"{failed}(DOWN)" in health for health, _ in recorders[survivor].connect_requests),
                "surviving OJP server did not receive the DOWN transition",
            )

    @for_each_connection
    def test_l8_retry_zero_does_not_send_operation_to_another_server(self):
        self.l8_cluster()
        with self.endpoint_recorders() as recorders, closing(self.connect(
            autocommit=True, retry_attempts=0, retry_delay=0,
        )) as connection:
            failed = connection._endpoint
            recorders[failed].faults["callResource"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            recorders[failed].faults["Check"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            with connection.cursor() as cursor, self.assertRaises(ojp.OperationalError) as error:
                cursor.execute(self.scalar_query())
            self.assertEqual(error.exception.grpc_status, grpc.StatusCode.UNAVAILABLE)
            for endpoint, recorder in recorders.items():
                calls = [call for call in recorder.calls if call[0] == "callResource"]
                self.assertEqual(len(calls), int(endpoint == failed))
            self.assertNotIn(failed, connection._healthy_endpoints)
            self.assert_scalar(connection)  # A new operation can select the survivor.

    @for_each_connection
    def test_l8_transaction_can_start_on_survivor_and_commit(self):
        self.l8_cluster()
        with self.table() as table, self.endpoint_recorders() as recorders, closing(self.connect(
            retry_attempts=1, retry_delay=0,
        )) as connection:
            failed = connection._endpoint
            recorders[failed].faults["startTransaction"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            recorders[failed].faults["Check"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "committed"))
                self.assertEqual(cursor.rowcount, 1)
                connection.commit()
                cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchall(), [(1, "committed")])
            self.assertNotEqual(connection._endpoint, failed)
            self.assertFalse(any(
                method == "executeUpdate" or method == "commitTransaction"
                for method, _, _ in recorders[failed].calls
            ))

    @for_each_connection
    def test_l8_active_transaction_is_not_replayed_after_transport_error(self):
        endpoints = self.l8_cluster()
        with self.table() as table, self.endpoint_recorders() as recorders, closing(self.connect(
            retry_delay=0, health_check_interval=0.1,
        )) as connection:
            with connection.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (1, "rolled back"))
                failed = connection._endpoint
                session_uuid = connection._session.sessionUUID
                self.assertTrue(session_uuid)
                primary = recorders[failed]
                primary.faults["executeUpdate"] = fail_with(grpc.StatusCode.UNAVAILABLE)
                primary.faults["Check"] = fail_with(grpc.StatusCode.UNAVAILABLE)
                try:
                    with self.assertRaises(ojp.OperationalError) as error:
                        cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (2, "never sent"))
                    self.assertEqual(error.exception.grpc_status, grpc.StatusCode.UNAVAILABLE)
                    with self.assertRaisesRegex(ojp.OperationalError, "bound to unavailable"):
                        connection.commit()
                    self.assertEqual(connection._endpoint, failed)
                    for endpoint in set(endpoints) - {failed}:
                        self.assertFalse(any(call[1] == session_uuid for call in recorders[endpoint].calls))
                finally:
                    primary.faults.clear()
                    self.wait_for(lambda: failed in connection._healthy_endpoints, "endpoint did not recover")
                    connection.rollback()
                cursor.execute(f"SELECT id, label FROM {table}")
                self.assertEqual(cursor.fetchall(), [])

    @for_each_connection
    def test_l8_sql_error_does_not_remove_healthy_endpoint(self):
        endpoints = self.l8_cluster()
        with self.endpoint_recorders() as recorders, closing(self.connect(autocommit=True)) as connection:
            target = connection._endpoint
            with connection.cursor() as cursor, self.assertRaises(ojp.DatabaseError) as error:
                cursor.execute("THIS IS NOT VALID SQL")
            self.assertEqual(error.exception.grpc_status, grpc.StatusCode.INTERNAL)
            self.assertEqual(set(connection._healthy_endpoints), set(endpoints))
            self.assert_scalar(connection)
            self.assertEqual(connection._endpoint, target)
            self.assertFalse(any(
                method in ("callResource", "executeQuery", "executeUpdate")
                for endpoint, recorder in recorders.items() if endpoint != target
                for method, _, _ in recorder.calls
            ))

    @for_each_connection
    def test_l8_exhaustion_and_cancellation_are_not_failover_signals(self):
        endpoints = self.l8_cluster()
        for status in (grpc.StatusCode.RESOURCE_EXHAUSTED, grpc.StatusCode.CANCELLED):
            with self.subTest(status=status), self.endpoint_recorders() as recorders, closing(
                self.connect(autocommit=True, retry_delay=0, throttle_mode="off"),
            ) as connection:
                target = connection._endpoint
                recorder = recorders[target]
                recorder.faults["callResource"] = fail_with(status)
                with connection.cursor() as cursor, self.assertRaises(ojp.OperationalError) as error:
                    cursor.execute(self.scalar_query())
                self.assertEqual(error.exception.grpc_status, status)
                self.assertEqual(connection._endpoint, target)
                self.assertEqual(set(connection._healthy_endpoints), set(endpoints))
                self.assertEqual([call[0] for call in recorder.calls].count("callResource"), 1)
                self.assertFalse(any(
                    method == "callResource"
                    for endpoint in set(endpoints) - {target}
                    for method, _, _ in recorders[endpoint].calls
                ))
                recorder.faults.clear()
                self.assert_scalar(connection)

    @for_each_connection
    def test_l8_real_pool_exhaustion_stays_on_target_and_recovers_after_close(self):
        endpoints = self.l8_cluster()
        options = {
            "load_balancing": "round-robin", "retry_delay": 0, "timeout": 10,
            "throttle_mode": "off",
            "connection_properties": {
                "ojp.datasource.name": f"python_l8_admission_{uuid.uuid4().hex[:8]}",
                "ojp.connection.pool.maximumPoolSize": str(len(endpoints)),
                "ojp.connection.pool.minimumIdle": "0",
                "ojp.connection.pool.connectionTimeout": "700",
            },
        }
        with self.endpoint_recorders() as recorders, closing(self.connect(
            autocommit=True, **options,
        )) as client:
            target = client._endpoint
            with ExitStack() as resources:
                holders = [
                    resources.enter_context(closing(self.connect(**options)))
                    for _ in endpoints
                ]
                self.assertEqual({holder._endpoint for holder in holders}, set(endpoints))
                for holder in holders:
                    self.assert_scalar(holder)
                    self.assertTrue(holder._session.transactionInfo.transactionUUID)
                before = {endpoint: len(recorder.calls) for endpoint, recorder in recorders.items()}
                with client.cursor() as cursor, self.assertRaisesRegex(
                    ojp.OperationalError, r"(?i)admission.*timeout|pool.*exhausted",
                ):
                    cursor.execute(self.scalar_query())
                self.assertEqual(client._endpoint, target)
                self.assertEqual(set(client._healthy_endpoints), set(endpoints))
                self.assertEqual(
                    [call[0] for call in recorders[target].calls[before[target]:]],
                    ["callResource"],
                )
                for endpoint in set(endpoints) - {target}:
                    self.assertEqual(len(recorders[endpoint].calls), before[endpoint])
            self.assert_scalar(client)
            self.assertEqual(client._endpoint, target)

    @for_each_connection
    def test_l8_query_stream_retries_before_first_block_only(self):
        endpoints = self.l8_cluster()
        with self.endpoint_recorders() as recorders, closing(self.connect(
            autocommit=True, retry_delay=0,
        )) as connection:
            failed = connection._endpoint
            recorders[failed].faults["Check"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            recorders[failed].faults["executeQuery"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            request = pb.StatementRequest(session=connection._session, sql=self.scalar_query())
            blocks = []

            def receive(stream, endpoint):
                for block in stream:
                    connection._apply_response(block, endpoint)
                    blocks.append(block)
                    raise InjectedRPCError(grpc.StatusCode.UNAVAILABLE)

            with self.assertRaises(ojp.OperationalError) as error:
                connection._query(request, receive, lambda: bool(blocks))
            self.assertEqual(error.exception.grpc_status, grpc.StatusCode.UNAVAILABLE)
            self.assertEqual(len(blocks), 1)
            self.assertTrue(blocks[0].query_result.resultSetUUID)
            self.assertEqual(len(blocks[0].query_result.rows), 1)
            self.assertNotEqual(connection._endpoint, failed)
            for endpoint in endpoints:
                self.assertEqual([call[0] for call in recorders[endpoint].calls].count("executeQuery"), 1)

    @for_each_connection
    def test_l8_stateless_update_retries_once_and_persists_one_row(self):
        endpoints = self.l8_cluster()
        with self.table() as table:
            with self.endpoint_recorders() as recorders, closing(self.connect(
                autocommit=True, retry_delay=0,
            )) as client:
                failed = client._endpoint
                recorders[failed].faults["Check"] = fail_with(grpc.StatusCode.UNAVAILABLE)
                recorders[failed].faults["executeUpdate"] = fail_with(grpc.StatusCode.UNAVAILABLE)
                response = client._invoke("executeUpdate", pb.StatementRequest(
                    session=client._session, sql=f"INSERT INTO {table} (id, label) VALUES (1, 'once')",
                ))
                self.assertEqual(response.WhichOneof("result"), "int_value")
                self.assertEqual(response.int_value, 1)
                self.assertNotEqual(client._endpoint, failed)
                for endpoint in endpoints:
                    self.assertEqual([call[0] for call in recorders[endpoint].calls].count("executeUpdate"), 1)

            for endpoint in endpoints:
                with closing(self.connect(endpoint=endpoint, autocommit=True)) as reader, reader.cursor() as cursor:
                    cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                    self.assertEqual(cursor.fetchall(), [(1, "once")])

    @for_each_connection
    def test_l8_client_admission_rejects_before_checkout_without_affecting_transactions(self):
        endpoints = self.l8_cluster()
        options = {
            "load_balancing": "round-robin",
            "connection_properties": {
                "ojp.datasource.name": f"python_l8_throttle_{uuid.uuid4().hex[:8]}",
                "ojp.connection.pool.maximumPoolSize": str(len(endpoints)),
                "ojp.connection.pool.minimumIdle": "0",
            },
        }
        with self.endpoint_recorders() as recorders, closing(self.connect(
            autocommit=True, **options,
        )) as client, closing(self.connect(**options)) as transaction:
            self.assertEqual(client._session.connHash, transaction._session.connHash)
            self.assertEqual(client._session.maxAdmission, 1)
            target = client._endpoint
            with _admission.admit(client._session.connHash, "reactive", False):
                with client.cursor() as cursor, self.assertRaisesRegex(ojp.OperationalError, "admission limit"):
                    cursor.execute(self.scalar_query())
                self.assertFalse(client._session.sessionUUID)
                self.assertFalse(any(method == "callResource" for method, _, _ in recorders[target].calls))
                self.assert_scalar(transaction)
            self.assert_scalar(client)
            self.assertEqual(set(client._healthy_endpoints), set(endpoints))

    @for_each_connection
    def test_l8_recovered_server_pool_is_warmed_before_reuse_and_redistribution(self):
        endpoints = self.l8_cluster()
        with self.endpoint_recorders() as recorders, closing(self.connect(
            autocommit=True, health_check_interval=0.1, retry_delay=0,
        )) as connection:
            failed = connection._endpoint
            primary = recorders[failed]
            primary.faults["Check"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            self.wait_for(lambda: failed not in connection._healthy_endpoints, "probe missed outage")
            primary.faults["connect"] = fail_with(grpc.StatusCode.RESOURCE_EXHAUSTED)
            primary.faults.pop("Check")
            calls_before = len(primary.connect_requests)
            self.wait_for(
                lambda: len(primary.connect_requests) > calls_before,
                "probe did not attempt pool initialization",
            )
            self.assertNotIn(failed, connection._healthy_endpoints)
            after_failed_warmup = {
                endpoint: len(recorder.connect_requests) for endpoint, recorder in recorders.items()
            }
            primary.faults.pop("connect")
            self.wait_for(lambda: failed in connection._healthy_endpoints, "recovered pool never became ready")
            self.wait_for(
                lambda: all(any(health.count("(UP)") == len(endpoints)
                                for health, _ in r.connect_requests[after_failed_warmup[endpoint]:])
                            for endpoint, r in recorders.items()),
                "not all nodes received an UP topology",
            )
            self.assertTrue(any(
                f"{failed}(DOWN)" in health
                for health, _ in primary.connect_requests[after_failed_warmup[failed]:]
            ), "the recovering node must be initialized before it is advertised as UP")
            self.assert_scalar(connection)

        with ExitStack() as clients:
            selected = []
            for _ in range(len(endpoints) * 3):
                client = clients.enter_context(closing(self.connect(
                    autocommit=True, load_balancing="round-robin",
                )))
                self.assert_scalar(client)
                selected.append(client._endpoint)
            self.assertEqual(set(selected), set(endpoints))
            self.assertEqual(selected[:len(endpoints)] * 3, selected)

    @for_each_connection
    def test_l8_repeated_batches_queries_and_transactions_after_recovery(self):
        self.l8_cluster()
        with self.table() as table, self.endpoint_recorders() as recorders, closing(self.connect(
            health_check_interval=0.1, retry_delay=0,
        )) as connection:
            target = connection._endpoint
            primary = recorders[target]
            primary.faults["Check"] = fail_with(grpc.StatusCode.UNAVAILABLE)
            self.wait_for(lambda: target not in connection._healthy_endpoints, "probe missed outage")
            primary.faults.clear()
            self.wait_for(lambda: target in connection._healthy_endpoints, "probe missed recovery")
            rows = [(i, f"row {i}") for i in range(1, 6)]
            with connection.cursor() as cursor:
                cursor.executemany(f"INSERT INTO {table} (id, label) VALUES (?, ?)", rows)
                self.assertEqual(cursor.rowcount, len(rows))
                connection.commit()
                cursor.execute(f"INSERT INTO {table} (id, label) VALUES (?, ?)", (99, "rolled back"))
                self.assertEqual(cursor.rowcount, 1)
                connection.rollback()
                start = clock.monotonic()
                for _ in range(10):
                    cursor.execute(f"SELECT id, label FROM {table} ORDER BY id")
                    self.assertEqual(cursor.fetchall(), rows)
                self.assertLess((clock.monotonic() - start) / 10, 1.0)

    @for_each_connection
    def test_l8_real_server_restart_and_sticky_session_loss(self):
        jar = os.environ.get("OJP_TEST_DATABASE_L8_SERVER_JAR")
        drivers = os.environ.get("OJP_TEST_DATABASE_L8_SERVER_LIBS")
        if not jar or not drivers:
            self.skipTest("configure the OJP JAR and JDBC driver directory for process restart")
        options = {"autocommit": True, "load_balancing": "round-robin", "retry_delay": 0,
                   "health_check_interval": 0.5, "timeout": 5}
        tls_cert_dir = os.environ.get("OJP_TEST_DATABASE_L8_SERVER_TLS_CERT_DIR")
        with Server(jar, drivers, tls_cert_dir) as first, Server(
            jar, drivers, tls_cert_dir,
        ) as second, self.endpoint_recorders() as recorders:
            options["endpoint"] = f"{first.endpoint},{second.endpoint}"
            with closing(self.connect(**options)) as stateless:
                with closing(self.connect(**options)) as alternate:
                    self.assertNotEqual(stateless._endpoint, alternate._endpoint)
                sticky = self.connect(**options)
                try:
                    self.assert_scalar(sticky)
                    failed = stateless._endpoint
                    self.assertEqual(sticky._endpoint, failed)
                    session_uuid = sticky._session.sessionUUID
                    self.assertTrue(session_uuid)
                    node = first if failed == first.endpoint else second
                    primary = recorders[failed]
                    primary.faults["callResource"] = node.stop
                    self.assert_scalar(stateless)
                    survivor = stateless._endpoint
                    self.assertNotEqual(survivor, failed)
                    self.assertEqual(set(stateless._healthy_endpoints), {survivor})
                    self.assertTrue(any(method == "callResource" and not session
                                        for method, session, _ in primary.calls))
                    with sticky.cursor() as cursor, self.assertRaises(ojp.OperationalError) as error:
                        cursor.execute(self.scalar_query())
                    self.assertEqual(error.exception.grpc_status, grpc.StatusCode.UNAVAILABLE)
                    self.assertFalse(any(call[1] == session_uuid for call in recorders[survivor].calls))
                    with self.assertRaises(ojp.OperationalError):
                        sticky.close()
                    self.assertTrue(sticky.closed)
                    node.start()
                    primary.faults.clear()
                    self.wait_for(lambda: failed in stateless._healthy_endpoints, "restarted node did not recover")
                    self.assert_scalar(stateless)
                    self.assertEqual(stateless._endpoint, survivor, "recovery must not move a sticky session")
                    selected = set()
                    for _ in range(4):
                        with closing(self.connect(**options)) as fresh:
                            self.assert_scalar(fresh)
                            selected.add(fresh._endpoint)
                    self.assertEqual(selected, {failed, survivor})
                finally:
                    sticky.close()

    @for_each_connection
    def test_dml_returning_rows(self):
        if self.database not in {"h2", "postgres", "mariadb", "cockroachdb", "sqlserver", "db2"}:
            self.skipTest("result-set DML is configured for H2, PostgreSQL, MariaDB, CockroachDB, SQL Server and DB2")
        recorder = RPCRecorder()
        original_insecure_channel = grpc.insecure_channel
        original_secure_channel = grpc.secure_channel

        def insecure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_insecure_channel(*args, **kwargs), recorder)

        def secure_channel_factory(*args, **kwargs):
            return grpc.intercept_channel(original_secure_channel(*args, **kwargs), recorder)

        with patch("ojp.dbapi.grpc.insecure_channel", side_effect=insecure_channel_factory), patch(
            "ojp.dbapi.grpc.secure_channel", side_effect=secure_channel_factory,
        ):
            with self.table() as table, self.connect(autocommit=True) as connection:
                with connection.cursor() as cursor:
                    values = "(1, 'returned', 12.34000, CAST('2026-01-02' AS DATE))"
                    if self.database in {"postgres", "mariadb", "cockroachdb"}:
                        direct_sql = f"INSERT INTO {table} VALUES {values} RETURNING id"
                        prepared_sql = f"INSERT INTO {table} VALUES (?, ?, ?, ?) RETURNING id"
                    elif self.database == "sqlserver":
                        direct_sql = (
                            f"INSERT INTO {table} (id, label, amount, created) "
                            f"OUTPUT INSERTED.id VALUES {values}"
                        )
                        prepared_sql = (
                            f"INSERT INTO {table} (id, label, amount, created) "
                            "OUTPUT INSERTED.id VALUES (?, ?, ?, ?)"
                        )
                    else:
                        direct_sql = f"SELECT id FROM FINAL TABLE (INSERT INTO {table} VALUES {values})"
                        prepared_sql = (
                            f"SELECT id FROM FINAL TABLE (INSERT INTO {table} VALUES (?, ?, ?, ?))"
                        )
                    cursor.execute(direct_sql)
                    self.assertEqual(cursor.fetchall(), [(1,)])
                    self.assertEqual(cursor.rowcount, 1)

                    cursor.execute(
                        prepared_sql,
                        (2, "prepared-returned", Decimal("13.45000"), date(2026, 1, 3)),
                    )
                    self.assertEqual(cursor.fetchall(), [(2,)])
                    self.assertEqual(cursor.rowcount, 1)
                    cursor.execute(f"SELECT label FROM {table} WHERE id=2")
                    self.assertEqual(cursor.fetchone(), ("prepared-returned",))

        self.assertIn("executeUpdate", recorder.methods)
        self.assertIn("fetchNextRows", recorder.methods)

    def assert_xa_enabled(self):
        if os.environ.get("OJP_TEST_DATABASE_XA", "").lower() != "true":
            self.skipTest("set OJP_TEST_DATABASE_XA=true to run XA integration tests")
        if self.database == "cockroachdb":
            self.skipTest("CockroachDB does not support XA")

    @staticmethod
    def xa_xid(label):
        return ojp.Xid(11, f"python-{label}-{uuid.uuid4().hex}".encode(), b"branch")

    def xa_insert(self, connection, table, row_id, label):
        with connection.cursor() as cursor:
            cursor.execute(
                f"INSERT INTO {table} (id, label) VALUES (?, ?)",
                (row_id, label),
            )
            self.assertEqual(cursor.rowcount, 1, "XA insert must affect exactly one row")

    def xa_row_count(self, table, row_id):
        with self.connect(autocommit=True) as observer, observer.cursor() as cursor:
            cursor.execute(f"SELECT COUNT(*) FROM {table} WHERE id=?", (row_id,))
            return cursor.fetchone()[0]

    def xa_recovery_connection(self, target_server):
        with ExitStack() as other_connections:
            for _ in self.endpoint.split(","):
                connection = self.connect(xa=True)
                if connection._session.targetServer == target_server:
                    return connection
                other_connections.callback(connection.close)
        self.fail("could not connect the recovery session to the XA session's server")

    @for_each_connection
    def test_l9_xa_connection_and_resource_manager_identity(self):
        self.assert_xa_enabled()
        connection = self.connect(xa=True)
        other_connection = None
        try:
            self.assertTrue(connection.is_xa)
            self.assertFalse(connection.autocommit, "XA connections must use manual transaction control")
            self.assertTrue(connection.xa_is_same_rm(connection))

            other_connection = self.connect(xa=True, endpoint=connection._session.targetServer)
            same_rm = connection.xa_is_same_rm(other_connection)
            self.assertIsInstance(same_rm, bool)
            if self.database == "h2":
                self.assertFalse(same_rm, "independent H2 XA sessions have distinct resource identities")
            elif self.database == "db2":
                self.assertTrue(same_rm, "DB2 XA sessions for the same database share a resource manager")
        finally:
            connection.close()
            if other_connection is not None:
                other_connection.close()

    @for_each_connection
    def test_l9_xa_two_phase_commit_recovery_and_session_affinity(self):
        self.assert_xa_enabled()
        with self.table() as table, self.endpoint_recorders() as recorders:
            xid = self.xa_xid("two-phase")
            connection = self.connect(xa=True)
            session_uuid = connection._session.sessionUUID
            target_server = connection._session.targetServer
            recovery_connection = None
            prepared = False
            resolved = False
            try:
                connection.xa_start(xid)
                self.xa_insert(connection, table, 1, "two-phase-commit")
                connection.xa_end(xid, 0x04000000)
                self.assertEqual(connection.xa_prepare(xid), 0, "a write transaction must prepare")
                prepared = True

                recovery = connection
                if self.database == "db2":
                    recovery_connection = self.xa_recovery_connection(target_server)
                    recovery = recovery_connection
                recovered = recovery.xa_recover(0x01000000)
                self.assertIn(xid, recovered, "a prepared XID must appear in the recovery scan")
                recovery.xa_recover(0x00800000)
                connection.xa_commit(xid)
                resolved = True
                self.assertEqual(self.xa_row_count(table, 1), 1, "two-phase commit must persist the row")
                self.assertNotIn(
                    xid, recovery.xa_recover(0x01000000),
                    "a committed XID must no longer appear in recovery",
                )
                recovery.xa_recover(0x00800000)
            finally:
                if prepared and not resolved:
                    connection.xa_rollback(xid)
                connection.close()
                if recovery_connection is not None:
                    recovery_connection.close()

            self.assert_endpoint_routing(recorders, session_uuid, target_server)
            xa_calls = [
                call[0]
                for recorder in recorders.values()
                for call in recorder.calls
                if call[1] == session_uuid
            ]
            for method in ("xaStart", "xaEnd", "xaPrepare", "xaCommit"):
                self.assertIn(method, xa_calls, f"{method} must use the bound XA session")
            recovery_session = (
                connection._session if recovery_connection is None else recovery_connection._session
            )
            recovery_calls = [
                call[0]
                for recorder in recorders.values()
                for call in recorder.calls
                if call[1] == recovery_session.sessionUUID
            ]
            self.assertIn("xaRecover", recovery_calls, "recovery scans must use the bound XA session")
            if recovery_connection is not None:
                self.assert_endpoint_routing(
                    recorders, recovery_session.sessionUUID, recovery_session.targetServer,
                )

    @for_each_connection
    def test_l9_xa_rollback_discards_writes(self):
        self.assert_xa_enabled()
        with self.table() as table:
            xid = self.xa_xid("rollback")
            connection = self.connect(xa=True)
            try:
                connection.xa_start(xid)
                self.xa_insert(connection, table, 2, "rolled-back")
                connection.xa_end(xid, 0x04000000)
                connection.xa_rollback(xid)
            finally:
                connection.close()
            self.assertEqual(self.xa_row_count(table, 2), 0, "XA rollback must discard its writes")

    @for_each_connection
    def test_l9_xa_one_phase_commit_persists_writes(self):
        self.assert_xa_enabled()
        with self.table() as table:
            xid = self.xa_xid("one-phase")
            connection = self.connect(xa=True)
            try:
                connection.xa_start(xid)
                self.xa_insert(connection, table, 3, "one-phase-commit")
                connection.xa_end(xid, 0x04000000)
                connection.xa_commit(xid, one_phase=True)
            finally:
                connection.close()
            self.assertEqual(self.xa_row_count(table, 3), 1, "one-phase commit must persist the row")

    @for_each_connection
    def test_l9_xa_sequential_transactions_reuse_session(self):
        self.assert_xa_enabled()
        with self.table() as table:
            connection = self.connect(xa=True)
            try:
                committed_xid = self.xa_xid("sequential-commit")
                connection.xa_start(committed_xid)
                self.xa_insert(connection, table, 4, "sequential-commit")
                connection.xa_end(committed_xid, 0x04000000)
                connection.xa_commit(committed_xid, one_phase=True)

                rolled_back_xid = self.xa_xid("sequential-rollback")
                connection.xa_start(rolled_back_xid)
                self.xa_insert(connection, table, 5, "sequential-rollback")
                connection.xa_end(rolled_back_xid, 0x04000000)
                connection.xa_rollback(rolled_back_xid)
            finally:
                connection.close()

            self.assertEqual(self.xa_row_count(table, 4), 1, "the first XA branch must remain committed")
            self.assertEqual(self.xa_row_count(table, 5), 0, "the second XA branch must remain rolled back")

    @for_each_connection
    def test_l9_xa_transaction_timeout_contract(self):
        self.assert_xa_enabled()
        connection = self.connect(xa=True)
        try:
            accepted = connection.xa_set_transaction_timeout(120)
            timeout = connection.xa_get_transaction_timeout()
            self.assertGreaterEqual(timeout, 0, "XA timeout must be non-negative")
            if accepted:
                self.assertEqual(timeout, 120, "an accepted timeout must be reported by the resource")

            reset = connection.xa_set_transaction_timeout(0)
            if reset:
                self.assertEqual(connection.xa_get_transaction_timeout(), 0)
        finally:
            connection.close()

    @for_each_connection
    def test_l9_xa_transport_failure_is_not_replayed(self):
        self.assert_xa_enabled()
        with self.endpoint_recorders() as recorders:
            connection = self.connect(xa=True)
            try:
                session_uuid = connection._session.sessionUUID
                endpoint = connection._session.targetServer
                recorders[endpoint].faults["xaStart"] = fail_with(grpc.StatusCode.UNAVAILABLE)
                with self.assertRaises(ojp.OperationalError):
                    connection.xa_start(self.xa_xid("transport-failure"))
                self.assertEqual(
                    sum(
                        call[0] == "xaStart" and call[1] == session_uuid
                        for recorder in recorders.values()
                        for call in recorder.calls
                    ),
                    1,
                    "a failed XA start must not be replayed on this or another OJP endpoint",
                )
            finally:
                connection.close()


if __name__ == "__main__":
    unittest.main()
