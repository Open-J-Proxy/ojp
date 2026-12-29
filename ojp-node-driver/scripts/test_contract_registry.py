#!/usr/bin/env python3
import io
import json
import os
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path


class ContractRegistryTest(unittest.TestCase):
    def test_registry_compatibility_and_errors(self):
        script = Path(__file__).with_name("check-contract-registry.sh")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            curl = bin_dir / "curl"
            curl.write_text('#!/bin/sh\nprintf "%s" "$FAKE_STATUS"\n')
            curl.chmod(0o755)
            npm = bin_dir / "npm"
            npm.write_text('#!/bin/sh\ncp "$FAKE_REMOTE" "$5/remote.tgz"\n')
            npm.chmod(0o755)

            def archive(path, proto):
                with tarfile.open(path, "w:gz") as tar:
                    for name, value in {
                        "package/package.json": json.dumps({"version": "1.2.0"}),
                        "package/CONTRACT_HASH.json": "{}",
                        "package/proto/contract.proto": proto,
                    }.items():
                        data = value.encode()
                        entry = tarfile.TarInfo(name)
                        entry.size = len(data)
                        tar.addfile(entry, io.BytesIO(data))

            local = root / "local.tgz"
            remote = root / "remote.tgz"
            archive(local, "expected")
            output = root / "output"
            for status, contents, expected, result in (
                ("404", "expected", True, "exists=false\n"),
                ("200", "expected", True, "exists=true\n"),
                ("200", "different", False, ""),
                ("503", "expected", False, ""),
            ):
                with self.subTest(status=status, contents=contents):
                    archive(remote, contents)
                    output.write_text("")
                    env = os.environ | {
                        "PATH": f"{bin_dir}:{os.environ['PATH']}",
                        "FAKE_STATUS": status, "FAKE_REMOTE": str(remote), "GITHUB_OUTPUT": str(output),
                    }
                    run = subprocess.run(["bash", str(script), str(local)], env=env, capture_output=True, text=True)
                    self.assertEqual(run.returncode == 0, expected, run.stderr)
                    self.assertEqual(output.read_text(), result)


if __name__ == "__main__":
    unittest.main()
