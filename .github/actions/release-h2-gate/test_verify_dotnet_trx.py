import tempfile
import unittest
from pathlib import Path

from verify_dotnet_trx import verify


class DotnetReportTests(unittest.TestCase):
    def test_requires_exactly_one_passing_test(self):
        cases = (
            ('total="1" executed="1" passed="1" failed="0" notExecuted="0"', True),
            ('total="1" executed="0" passed="0" failed="0" notExecuted="1"', False),
            ('total="0" executed="0" passed="0" failed="0" notExecuted="0"', False),
            ('total="1" executed="1" passed="0" failed="1" notExecuted="0"', False),
        )
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "results.trx"
            for counters, succeeds in cases:
                with self.subTest(counters=counters):
                    path.write_text(f'<TestRun xmlns="urn:trx"><ResultSummary><Counters {counters}/>'
                                    '</ResultSummary></TestRun>', encoding="utf-8")
                    if succeeds:
                        verify(path)
                    else:
                        with self.assertRaises(ValueError):
                            verify(path)


if __name__ == "__main__":
    unittest.main()
