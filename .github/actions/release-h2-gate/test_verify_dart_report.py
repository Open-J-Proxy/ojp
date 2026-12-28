import json
import tempfile
import unittest
from pathlib import Path

from verify_dart_report import verify


class DartReportTests(unittest.TestCase):
    def test_requires_an_executed_passing_integration_test(self):
        start = {"type": "testStart", "test": {"id": 5, "name": "H2 supports Dart L1 connectivity"}}
        passed = {"type": "testDone", "testID": 5, "result": "success", "skipped": False}
        skipped = {"type": "testDone", "testID": 5, "result": "success", "skipped": True}
        done = {"type": "done", "success": True}
        for events, succeeds in (([start, passed, done], True), ([start, skipped, done], False),
                                 ([done], False), ([start, passed], False)):
            with self.subTest(events=events), tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / "report.json"
                path.write_text("".join(json.dumps(event) + "\n" for event in events), encoding="utf-8")
                if succeeds:
                    verify(path)
                else:
                    with self.assertRaises(ValueError):
                        verify(path)


if __name__ == "__main__":
    unittest.main()
