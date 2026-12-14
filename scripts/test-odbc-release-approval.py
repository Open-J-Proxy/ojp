#!/usr/bin/env python3
import json
import os
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path


WORKFLOW = Path(__file__).resolve().parents[1] / ".github/workflows/release-odbc.yml"


class OdbcReleaseApprovalTest(unittest.TestCase):
    def run_check(self, main_release, reviews, exit_code=0):
        workflow = WORKFLOW.read_text()
        script = workflow.split("      - name: Check main release approval\n", 1)[1]
        script = script.split("        run: |\n", 1)[1].split("\n\n  approve:", 1)[0]
        script = textwrap.dedent(script)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            gh = root / "gh"
            gh.write_text(
                '#!/bin/sh\nprintf "%s\\n" "$*" > "$GH_CALLS"\n'
                'printf "%s\\n" "$GH_RESPONSE"\nexit "$GH_EXIT_CODE"\n'
            )
            gh.chmod(0o755)
            output = root / "output"
            output.touch()
            calls = root / "calls"
            env = {
                **os.environ,
                "PATH": f"{root}:{os.environ['PATH']}",
                "MAIN_RELEASE": str(main_release).lower(),
                "GITHUB_REPOSITORY": "Open-J-Proxy/ojp",
                "GITHUB_RUN_ID": "123",
                "GITHUB_OUTPUT": str(output),
                "GH_CALLS": str(calls),
                "GH_RESPONSE": json.dumps(reviews),
                "GH_EXIT_CODE": str(exit_code),
            }
            result = subprocess.run(["bash", "-c", script], env=env, capture_output=True, text=True)
            return result, output.read_text(), calls.read_text() if calls.exists() else None

    def test_standalone_requires_approval_without_querying_history(self):
        result, output, calls = self.run_check(False, [])
        self.assertEqual(result.returncode, 0)
        self.assertEqual(output, "approved=false\n")
        self.assertIsNone(calls)

    def test_only_rrobetti_approval_for_release_is_accepted(self):
        review = {"state": "approved", "user": {"login": "rrobetti"}, "environments": [{"name": "release"}]}
        cases = [
            ([], False),
            ([review], True),
            ([{**review, "state": "rejected"}], False),
            ([{**review, "user": {"login": "someone-else"}}], False),
            ([{**review, "environments": [{"name": "other"}]}], False),
        ]
        for reviews, expected in cases:
            with self.subTest(reviews=reviews):
                result, output, calls = self.run_check(True, reviews)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(output, f"approved={str(expected).lower()}\n")
                self.assertEqual(calls, "api repos/Open-J-Proxy/ojp/actions/runs/123/approvals\n")

    def test_api_failure_does_not_skip_approval(self):
        result, output, _ = self.run_check(True, [], exit_code=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(output, "")


if __name__ == "__main__":
    unittest.main()
