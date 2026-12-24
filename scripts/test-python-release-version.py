import contextlib
import io
import os
from pathlib import Path
import textwrap
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
BUILD = (ROOT / ".github/workflows/python-release-build.yml").read_text()
MAIN = (ROOT / ".github/workflows/release.yml").read_text()


def validate(version, expected):
    snippet = BUILD.split("          python - <<'PY' >> \"$GITHUB_OUTPUT\"\n", 1)[1].split(
        "\n          PY", 1
    )[0]
    pyproject = io.BytesIO(f'[project]\nversion = "{version}"\n'.encode())
    output = io.StringIO()
    with patch.dict(os.environ, {"RELEASE_VERSION": expected}), patch(
        "builtins.open", return_value=pyproject
    ), contextlib.redirect_stdout(output):
        exec(textwrap.dedent(snippet), {})
    return output.getvalue()


class PythonReleaseVersionTests(unittest.TestCase):
    def test_integrated_release_reads_python_version_independently(self):
        job = MAIN.split("\n  build-python:\n", 1)[1].split("\n  publish-python:\n", 1)[0]
        release_job = MAIN.split("\n  release:\n", 1)[1].split("\n  release-odbc:\n", 1)[0]
        self.assertNotIn("version:", job)
        self.assertRegex(release_job, r"needs:.*\bbuild-python\b")
        self.assertIn("needs.build-python.result == 'success'", release_job)
        self.assertIn("RELEASE_VERSION: ${{ steps.version.outputs.version }}", BUILD)
        self.assertEqual(validate("0.1.0", ""), "version=0.1.0\n")
        self.assertEqual(validate("2.3.4", ""), "version=2.3.4\n")

    def test_standalone_expected_version_must_match(self):
        self.assertEqual(validate("0.1.0", "0.1.0"), "version=0.1.0\n")
        with self.assertRaises(SystemExit):
            validate("0.1.0", "0.2.0")

    def test_noncanonical_python_version_is_rejected(self):
        with self.assertRaises(SystemExit):
            validate("0.1.0-RC1", "")


if __name__ == "__main__":
    unittest.main()
