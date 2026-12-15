#!/usr/bin/env python3
import unittest

from check_odbc_exports import validate_exports


class ExportTest(unittest.TestCase):
    def test_accepts_public_odbc_and_xa_exports(self):
        output = ("0000000000001000 T SQLAllocHandle\n"
                  "0000000000002000 T OjpXAStart\n")
        self.assertEqual(["SQLAllocHandle", "OjpXAStart"], validate_exports(output))

    def test_rejects_internal_generated_symbols(self):
        output = ("0000000000001000 T SQLAllocHandle\n"
                  "0000000000002000 T OjpXAStart\n"
                  "0000000000003000 T _ZN3com10openjproxy4grpc15StatementService\n")
        with self.assertRaisesRegex(ValueError, "unexpected exports"):
            validate_exports(output)

    def test_requires_both_public_api_families(self):
        with self.assertRaisesRegex(ValueError, "missing public exports: OjpXA"):
            validate_exports("0000000000001000 T SQLAllocHandle\n")


if __name__ == "__main__":
    unittest.main()
