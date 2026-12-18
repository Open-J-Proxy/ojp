#!/usr/bin/env python3
import os
import re
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parent.parent


class ReleaseApprovalTest(unittest.TestCase):
    def test_only_main_release_workflow_is_trusted(self):
        workflow = (ROOT / ".github/workflows/release-odbc.yml").read_text()
        match = re.search(
            r"(?m)^      - name: Identify main release workflow\n"
            r"        id: caller\n"
            r"        run: \|\n((?:          .*\n)+)",
            workflow,
        )
        self.assertIsNotNone(match)
        script = textwrap.dedent(match.group(1))

        cases = (
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release.yml@refs/heads/main", True),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release.yml@refs/heads/lts/1.0", True),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release-odbc.yml@refs/heads/main", False),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/Release.yml@refs/heads/main", False),
            ("workflow_dispatch", "other/ojp/.github/workflows/release.yml@refs/heads/main", False),
            ("push", "Open-J-Proxy/ojp/.github/workflows/release.yml@refs/heads/main", False),
        )
        for event, ref, trusted in cases:
            with self.subTest(event=event, ref=ref), tempfile.TemporaryDirectory() as directory:
                output = Path(directory) / "output"
                env = os.environ | {
                    "GITHUB_EVENT_NAME": event,
                    "GITHUB_WORKFLOW_REF": ref,
                    "GITHUB_OUTPUT": str(output),
                }
                subprocess.run(["bash", "-e", "-c", script], env=env, check=True)
                self.assertEqual(output.read_text(), f"trusted_caller={str(trusted).lower()}\n")


if __name__ == "__main__":
    unittest.main()
