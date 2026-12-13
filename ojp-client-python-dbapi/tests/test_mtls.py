"""Opt-in mTLS acceptance and rejection tests."""

import os
from pathlib import Path
import unittest

import ojp
from tests.database_fixtures import (
    for_each_connection,
    load_connections,
    require_l10_multinode_endpoints,
)


@unittest.skipUnless(os.environ.get("OJP_TEST_MTLS", "").lower() == "true",
                     "set OJP_TEST_MTLS=true to run mTLS integration tests")
class MtlsIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        required = (
            "OJP_TEST_DATABASE_CSV",
            "OJP_TEST_MTLS_ENDPOINT",
            "OJP_TEST_MTLS_ROOT_CERT",
            "OJP_TEST_MTLS_CLIENT_CERT",
            "OJP_TEST_MTLS_CLIENT_KEY",
            "OJP_TEST_MTLS_UNTRUSTED_CERT",
            "OJP_TEST_MTLS_UNTRUSTED_KEY",
        )
        missing = [key for key in required if not os.environ.get(key)]
        if missing:
            raise ValueError(f"missing mTLS test settings: {', '.join(missing)}")
        cls.cases = load_connections(os.environ["OJP_TEST_DATABASE_CSV"])
        cls.endpoint = ",".join(
            require_l10_multinode_endpoints(os.environ["OJP_TEST_MTLS_ENDPOINT"])
        )
        cls.root = Path(os.environ["OJP_TEST_MTLS_ROOT_CERT"]).read_bytes()
        cls.client_certificate = Path(os.environ["OJP_TEST_MTLS_CLIENT_CERT"]).read_bytes()
        cls.client_key = Path(os.environ["OJP_TEST_MTLS_CLIENT_KEY"]).read_bytes()
        cls.untrusted_certificate = Path(os.environ["OJP_TEST_MTLS_UNTRUSTED_CERT"]).read_bytes()
        cls.untrusted_key = Path(os.environ["OJP_TEST_MTLS_UNTRUSTED_KEY"]).read_bytes()

    def connect(self, **tls):
        return ojp.connect(
            self.url, self.user, self.password, endpoint=self.endpoint, timeout=5,
            root_certificates=self.root, **tls,
        )

    @for_each_connection
    def test_trusted_client_certificate_is_accepted(self):
        selected = set()
        for _ in range(len(self.endpoint.split(",")) * 2):
            with self.connect(
                client_certificate=self.client_certificate, client_key=self.client_key,
            ) as connection, connection.cursor() as cursor:
                cursor.execute("SELECT 1 FROM DUAL" if self.database == "oracle"
                               else "VALUES 1" if self.database == "db2" else "SELECT 1")
                self.assertEqual(cursor.fetchone(), (1,))
                selected.add(connection._endpoint)
        self.assertEqual(selected, set(self.endpoint.split(",")))

    @for_each_connection
    def test_missing_client_certificate_is_rejected(self):
        with self.assertRaises(ojp.OperationalError):
            self.connect()

    @for_each_connection
    def test_untrusted_client_certificate_is_rejected(self):
        with self.assertRaises(ojp.OperationalError):
            self.connect(
                client_certificate=self.untrusted_certificate, client_key=self.untrusted_key,
            )


if __name__ == "__main__":
    unittest.main()
