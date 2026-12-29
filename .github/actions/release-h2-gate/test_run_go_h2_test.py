import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("run_go_h2_test.sh")
TEST_NAME = "TestH2DatabaseShouldSupportL1CRUDAndLifecycle"


class GoH2GateTest(unittest.TestCase):
    def run_gate(self, events, diagnostics="", exit_code=0):
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            (root / "ojp-client-go-database-sql").mkdir()
            fake_go = root / "go"
            fake_go.write_text(
                '#!/usr/bin/env bash\n'
                'printf "%s" "$FAKE_GO_EVENTS"\n'
                'printf "%s" "$FAKE_GO_DIAGNOSTICS" >&2\n'
                'exit "$FAKE_GO_EXIT"\n',
                encoding="utf-8",
            )
            fake_go.chmod(0o755)
            report = root / "report.jsonl"
            env = os.environ | {
                "PATH": f"{root}{os.pathsep}{os.environ['PATH']}",
                "FAKE_GO_EVENTS": events,
                "FAKE_GO_DIAGNOSTICS": diagnostics,
                "FAKE_GO_EXIT": str(exit_code),
            }
            result = subprocess.run(
                ["bash", str(SCRIPT), str(root), str(report)],
                env=env, capture_output=True, text=True, check=False,
            )
            return result, report.read_text(encoding="utf-8")

    def test_dependency_diagnostics_do_not_corrupt_json_events(self):
        events = json.dumps({"Test": TEST_NAME, "Action": "pass"}) + "\n"
        result, report = self.run_gate(events, "go: downloading example.com/dependency v1.0.0\n")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(report, events)
        self.assertIn("go: downloading", result.stderr)

    def test_missing_skipped_failed_or_malformed_events_are_rejected(self):
        for events in (
            "",
            json.dumps({"Test": TEST_NAME, "Action": "skip"}) + "\n",
            json.dumps({"Test": TEST_NAME, "Action": "pass"}) + "\n"
            + json.dumps({"Test": TEST_NAME + "/subtest", "Action": "fail"}) + "\n",
            "not JSON\n",
        ):
            with self.subTest(events=events):
                result, _ = self.run_gate(events)
                self.assertNotEqual(result.returncode, 0)

    def test_go_command_failure_is_rejected(self):
        events = json.dumps({"Test": TEST_NAME, "Action": "pass"}) + "\n"
        result, _ = self.run_gate(events, "go test failed\n", exit_code=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("go test failed", result.stderr)


if __name__ == "__main__":
    unittest.main()
