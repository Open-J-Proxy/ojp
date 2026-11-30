"""Opt-in database integration tests shared by non-H2 backend jobs."""

from contextlib import contextmanager
from datetime import date
from decimal import Decimal
import os
from pathlib import Path
import unittest
import uuid

import ojp


_DATABASE = os.environ.get("OJP_TEST_DATABASE", "").lower()


@unittest.skipUnless(_DATABASE, "set OJP_TEST_DATABASE to run backend integration tests")
class DatabaseIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.url = os.environ.get("OJP_TEST_DATABASE_URL")
        if not cls.url:
            raise ValueError("OJP_TEST_DATABASE_URL is required when OJP_TEST_DATABASE is set")
        cls.user = os.environ.get("OJP_TEST_DATABASE_USER", "")
        cls.password = os.environ.get("OJP_TEST_DATABASE_PASSWORD", "")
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

    @contextmanager
    def table(self):
        name = "PY_DBAPI_" + uuid.uuid4().hex.upper()
        with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
            cursor.execute(
                f"CREATE TABLE {name} (id INTEGER PRIMARY KEY, label VARCHAR(100), "
                "amount DECIMAL(20,5), created DATE)",
            )
        try:
            yield name
        finally:
            with self.connect(autocommit=True) as connection, connection.cursor() as cursor:
                cursor.execute(f"DROP TABLE {name}")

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

    @unittest.skipUnless(
        _DATABASE in {"postgres", "postgresql", "cockroach", "cockroachdb"},
        "large BYTEA/TEXT test is PostgreSQL-compatible",
    )
    def test_large_binary_and_unicode_text_values(self):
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

    def test_multinode_health_selection_and_session_affinity(self):
        endpoints = tuple(self.endpoint.split(","))
        if len(endpoints) < 2:
            self.skipTest("configure at least two OJP endpoints")
        expected = tuple(os.environ.get(
            "OJP_TEST_DATABASE_EXPECTED_HEALTHY", ",".join(endpoints),
        ).split(","))
        if not set(expected) <= set(endpoints):
            raise ValueError("expected healthy endpoints must be in the configured endpoint list")
        if _DATABASE not in {"postgres", "postgresql", "cockroach", "cockroachdb"}:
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

    @unittest.skipUnless(
        _DATABASE in {"postgres", "postgresql", "cockroach", "cockroachdb", "sqlserver", "db2"},
        "backend has no configured result-set DML syntax in this shared suite",
    )
    def test_dml_returning_rows(self):
        with self.table() as table, self.connect(autocommit=True) as connection:
            with connection.cursor() as cursor:
                values = "(1, 'returned', 12.34000, CAST('2026-01-02' AS DATE))"
                if _DATABASE in {"postgres", "postgresql", "cockroach", "cockroachdb"}:
                    sql = f"INSERT INTO {table} VALUES {values} RETURNING id"
                elif _DATABASE == "sqlserver":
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
