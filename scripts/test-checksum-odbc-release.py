#!/usr/bin/env python3
import hashlib
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("checksum-odbc-release.py")
NAMES = [
    "ojp-odbc-2.0.0-linux-x86_64.tar.gz",
    "ojp-odbc-2.0.0-linux-aarch64.tar.gz",
    "ojp-odbc-2.0.0-macos-x86_64.tar.gz",
    "ojp-odbc-2.0.0-macos-arm64.tar.gz",
    "ojp-odbc-2.0.0-windows-x64.zip",
    "ojp-odbc-2.0.0-windows-x86.zip",
]


class ChecksumTest(unittest.TestCase):
    def test_requires_exact_set_and_hashes_each_archive(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            command = [sys.executable, str(SCRIPT), "--version", "2.0.0",
                       "--directory", str(directory)]
            for name in NAMES[:-1]:
                (directory / name).write_bytes(name.encode())
            self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)
            (directory / NAMES[-1]).write_bytes(NAMES[-1].encode())
            subprocess.run(command, check=True)
            lines = (directory / "SHA256SUMS").read_text().splitlines()
            self.assertEqual(lines, [
                f"{hashlib.sha256(name.encode()).hexdigest()}  {name}"
                for name in sorted(NAMES)
            ])


if __name__ == "__main__":
    unittest.main()
