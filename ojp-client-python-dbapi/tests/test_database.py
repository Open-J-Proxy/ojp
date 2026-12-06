"""Real-server tests for H2, PostgreSQL, MySQL, MariaDB, Oracle, SQL Server, DB2 and CockroachDB."""

from contextlib import contextmanager
import csv
from datetime import date, datetime, time
from decimal import Decimal
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import uuid

import grpc
import ojp
from tests.database_fixtures import for_each_connection, load_connections


class DatabaseFixtureTests(unittest.TestCase):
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


class RPCRecorder(grpc.UnaryUnaryClientInterceptor, grpc.UnaryStreamClientInterceptor):
    def __init__(self):
        self.methods = set()
        self.terminated_sessions = []

    def intercept_unary_unary(self, continuation, details, request):
        method = details.method.rsplit("/", 1)[-1]
        self.methods.add(method)
        if method == "terminateSession":
            self.terminated_sessions.append(request.sessionUUID)
        return continuation(details, request)

    def intercept_unary_stream(self, continuation, details, request):
        self.methods.add(details.method.rsplit("/", 1)[-1])
        return continuation(details, request)


@unittest.skipUnless(os.environ.get("OJP_TEST_DATABASE_CSV"), "set OJP_TEST_DATABASE_CSV to run integration tests")
class DatabaseIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cases = load_connections(os.environ["OJP_TEST_DATABASE_CSV"])
        cls.endpoint = os.environ.get("OJP_TEST_DATABASE_ENDPOINT", "localhost:1059")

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
            self.url, self.user, self.password, endpoint=self.endpoint, **tls, **kwargs,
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
    def test_l2_typed_parameters_rebinding_metadata_and_generated_keys(self):
        table_name = "PY_L2_TYPES_" + uuid.uuid4().hex[:10].upper()
        bool_type = "NUMBER(1)" if self.database == "oracle" else (
            "BIT" if self.database == "sqlserver" else "BOOLEAN"
        )
        binary_type = {
            "postgres": "BYTEA",
            "cockroachdb": "BYTES",
            "oracle": "RAW(16)",
        }.get(self.database, "VARBINARY(16)")
        columns = (
            f"id INTEGER PRIMARY KEY, flag {bool_type}, small_value SMALLINT, "
            f"long_value BIGINT, double_value DOUBLE PRECISION, amount DECIMAL(20,5), "
            f"text_value VARCHAR(100), binary_value {binary_type}, day_value DATE, "
            "time_value TIME, timestamp_value TIMESTAMP"
        )
        if self.database == "oracle":
            columns = columns.replace(", time_value TIME", "")
        with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            cursor.execute(f"CREATE TABLE {table_name} ({columns})")
            try:
                values = (
                    1, True, -32768, 2**40, 1.25, Decimal("123456789012.34000"),
                    "λ🙂", b"\x00\xff", date(2026, 1, 2), time(3, 4, 5),
                    datetime(2026, 1, 2, 3, 4, 5, 123000),
                )
                if self.database == "oracle":
                    values = values[:9] + values[10:]
                placeholders = ", ".join("?" for _ in values)
                cursor.execute(
                    f"INSERT INTO {table_name} VALUES ({placeholders})",
                    values,
                )
                self.assertEqual(cursor.rowcount, 1)

                selected_columns = (
                    "id, flag, small_value, long_value, double_value, amount, "
                    "text_value, binary_value, day_value"
                    + ("" if self.database == "oracle" else ", time_value")
                    + ", timestamp_value"
                )
                cursor.execute(f"SELECT {selected_columns} FROM {table_name} WHERE id=?", (1,))
                row = cursor.fetchone()
                self.assertEqual(row[0], 1)
                self.assertTrue(bool(row[1]))
                self.assertEqual(row[2:5], (-32768, 2**40, 1.25))
                self.assertEqual(row[5], Decimal("123456789012.34000"))
                self.assertEqual(row[6:9], ("λ🙂", b"\x00\xff", date(2026, 1, 2)))
                if self.database != "oracle":
                    self.assertEqual(row[9], time(3, 4, 5))
                    self.assertEqual(row[10], datetime(2026, 1, 2, 3, 4, 5, 123000))
                else:
                    self.assertEqual(row[9], datetime(2026, 1, 2, 3, 4, 5, 123000))

                cursor.execute("SELECT ?", (42,))
                self.assertEqual(cursor.fetchone(), (42,))
                self.assertEqual(len(cursor.description), 1)
                self.assertEqual(len(cursor.description[0]), 7)
                cursor.execute("SELECT ?", (-17,))
                self.assertEqual(cursor.fetchone(), (-17,))

                cursor.executemany(
                    f"INSERT INTO {table_name} (id, text_value) VALUES (?, ?)",
                    [(2, "second"), (3, "third")],
                )
                self.assertEqual(cursor.rowcount, 2)

                with self.generated_key_table() as generated_table:
                    cursor.execute(
                        f"INSERT INTO {generated_table} (label) VALUES (?)",
                        ("generated",),
                        return_generated_keys=True,
                    )
                    self.assertEqual(cursor.rowcount, 1)
                    self.assertIsNotNone(cursor.lastrowid)
                    self.assertEqual(cursor.generated_keys[0][0], cursor.lastrowid)
                    cursor.execute(f"SELECT label FROM {generated_table} WHERE id=?", (cursor.lastrowid,))
                    self.assertEqual(cursor.fetchone(), ("generated",))
            finally:
                cursor.execute(f"DROP TABLE {table_name}")

    @for_each_connection
    def test_typed_parameters_transactions_and_savepoints(self):
        with self.table() as table:
            with self.connect() as writer, self.connect(autocommit=True) as observer:
                writer.set_transaction_isolation(2)
                self.assertEqual(writer.get_transaction_isolation(), 2)
                with writer.cursor() as cursor:
                    cursor.execute(
                        f"INSERT INTO {table} VALUES (?, ?, ?, ?)",
                        (1, "typed", Decimal("123456789012.34000"), date(2026, 1, 2)),
                    )
                    self.assertEqual(cursor.rowcount, 1)
                    with observer.cursor() as read:
                        read.execute(f"SELECT COUNT(*) FROM {table}")
                        self.assertEqual(read.fetchone(), (0,))
                    writer.commit()
                    cursor.execute(f"SELECT COUNT(*) FROM {table}")
                    savepoint = writer.savepoint("python_savepoint")
                    cursor.execute(
                        f"INSERT INTO {table} VALUES (?, ?, ?, ?)",
                        (2, "rolled back", Decimal("1.00000"), date(2026, 1, 3)),
                    )
                    writer.rollback_to(savepoint)
                    writer.release_savepoint(savepoint)
                    cursor.execute(f"SELECT id, label, amount, created FROM {table}")
                    self.assertEqual(cursor.fetchall(), [
                        (1, "typed", Decimal("123456789012.34000"), date(2026, 1, 2)),
                    ])
                writer.rollback()

    @for_each_connection
    def test_pagination_empty_metadata_and_early_cursor_close(self):
        with self.table() as table, self.connect(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.executemany(
                    f"INSERT INTO {table} (id, label) VALUES (?, ?)",
                    [(index, str(index)) for index in range(1, 206)],
                )
                self.assertEqual(cursor.rowcount, 205)
                cursor.execute(f"SELECT id FROM {table} WHERE id < 0")
                self.assertEqual(cursor.rowcount, 0)
                self.assertEqual(len(cursor.description), 1)
                self.assertEqual(cursor.fetchall(), [])
                cursor.execute(f"SELECT id FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchone(), (1,))
                cursor.close()
            with connection.cursor() as cursor:
                cursor.execute(f"SELECT id FROM {table} ORDER BY id")
                self.assertEqual(cursor.fetchall(), [(index,) for index in range(1, 206)])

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
    def test_multinode_health_selection_and_session_affinity(self):
        endpoints = tuple(self.endpoint.split(","))
        if len(endpoints) < 2:
            self.skipTest("configure at least two OJP endpoints")
        expected = tuple(os.environ.get(
            "OJP_TEST_DATABASE_EXPECTED_HEALTHY", ",".join(endpoints),
        ).split(","))
        if not set(expected) <= set(endpoints):
            raise ValueError("expected healthy endpoints must be in the configured endpoint list")
        if self.database not in {"postgres", "cockroachdb"}:
            self.skipTest("temporary-table affinity case is defined for PostgreSQL-compatible backends")

        selected = set()
        for _ in range(len(expected) * 2):
            with self.connect(autocommit=True) as connection:
                self.assertEqual(set(connection._healthy_endpoints), set(expected))
                with connection.cursor() as cursor:
                    table = "py_dbapi_affinity_" + uuid.uuid4().hex
                    cursor.execute(f"CREATE TEMPORARY TABLE {table} (item INTEGER)")
                    cursor.execute(f"INSERT INTO {table} VALUES (42)")
                    endpoint = connection._endpoint
                    cursor.execute(f"SELECT item FROM {table}")
                    self.assertEqual(cursor.fetchall(), [(42,)])
                    self.assertEqual(connection._endpoint, endpoint)
                    selected.add(endpoint)
        self.assertEqual(selected, set(expected))

    @for_each_connection
    def test_dml_returning_rows(self):
        if self.database not in {"h2", "postgres", "mariadb", "cockroachdb", "sqlserver", "db2"}:
            self.skipTest("result-set DML is configured for H2, PostgreSQL, MariaDB, CockroachDB, SQL Server and DB2")
        with self.table() as table, self.connect(autocommit=True) as connection:
            with connection.cursor() as cursor:
                values = "(1, 'returned', 12.34000, CAST('2026-01-02' AS DATE))"
                if self.database in {"postgres", "mariadb", "cockroachdb"}:
                    sql = f"INSERT INTO {table} VALUES {values} RETURNING id"
                elif self.database == "sqlserver":
                    sql = (
                        f"INSERT INTO {table} (id, label, amount, created) "
                        f"OUTPUT INSERTED.id VALUES {values}"
                    )
                else:
                    sql = f"SELECT id FROM FINAL TABLE (INSERT INTO {table} VALUES {values})"
                cursor.execute(sql)
                self.assertEqual(cursor.fetchall(), [(1,)])

    @unittest.skipUnless(
        os.environ.get("OJP_TEST_DATABASE_XA", "").lower() == "true",
        "set OJP_TEST_DATABASE_XA=true when the backend supports XA",
    )
    @for_each_connection
    def test_xa_commit_recovery_and_resource_manager(self):
        with self.table() as table:
            xid = ojp.Xid(11, b"python-database-" + uuid.uuid4().bytes[:8], b"branch")
            with self.connect(xa=True) as connection:
                self.assertTrue(connection.xa_is_same_rm(connection))
                connection.xa_start(xid)
                with connection.cursor() as cursor:
                    cursor.execute(
                        f"INSERT INTO {table} VALUES (?, ?, ?, ?)",
                        (1, "xa", Decimal("9.99000"), date(2026, 1, 4)),
                    )
                connection.xa_end(xid, 0x04000000)
                result = connection.xa_prepare(xid)
                self.assertIn(result, (0, 3))
                recovered = connection.xa_recover(0x01000000)
                self.assertIn(xid, recovered)
                connection.xa_recover(0x00800000)
                if result == 0:
                    connection.xa_commit(xid)
            with self.connect(autocommit=True) as observer, observer.cursor() as cursor:
                cursor.execute(f"SELECT COUNT(*) FROM {table} WHERE id=1")
                self.assertEqual(cursor.fetchone(), (1,))


if __name__ == "__main__":
    unittest.main()
