import contextlib
import io
import os
from pathlib import Path
import tempfile
import textwrap
import tomllib
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
BUILD = (ROOT / ".github/workflows/python-release-build.yml").read_text()
MAIN = (ROOT / ".github/workflows/release.yml").read_text()
STANDALONE = (ROOT / ".github/workflows/release-python.yml").read_text()


def apply_version(requested, original="0.1.0"):
    snippet = BUILD.split("          python - <<'PY' >> \"$GITHUB_OUTPUT\"\n", 1)[1].split(
        "\n          PY", 1
    )[0]
    output = io.StringIO()
    with tempfile.TemporaryDirectory() as directory:
        pyproject = Path(directory) / "pyproject.toml"
        pyproject.write_text(f'[project]\nname = "ojp-client-python-dbapi"\nversion = "{original}"\n')
        with contextlib.chdir(directory), patch.dict(os.environ, {"RELEASE_VERSION": requested}), \
                contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            exec(textwrap.dedent(snippet), {})
        project = tomllib.loads(pyproject.read_text())["project"]
        assert project["name"] == "ojp-client-python-dbapi"
        return output.getvalue(), project["version"]


class PythonReleaseVersionTests(unittest.TestCase):
    def test_integrated_release_uses_planned_ojp_version(self):
        job = MAIN.split("\n  build-python:\n", 1)[1].split("\n  publish-python:\n", 1)[0]
        release_job = MAIN.split("\n  release:\n", 1)[1].split("\n  release-odbc:\n", 1)[0]
        self.assertIn("version: ${{ needs.plan-odbc.outputs.version }}", job)
        self.assertRegex(release_job, r"needs:.*\bbuild-python\b")
        self.assertIn("needs.build-python.result == 'success'", release_job)
        self.assertIn("inputs.include_odbc || inputs.include_python", release_job)
        self.assertIn("RELEASE_VERSION: ${{ steps.version.outputs.version }}", BUILD)

    def test_standalone_applies_requested_version(self):
        self.assertIn("version: ${{ inputs.version }}", STANDALONE)
        self.assertEqual(apply_version("1.2.0"), ("version=1.2.0\n", "1.2.0"))
        self.assertEqual(apply_version("2.3.4", "1.2.0"), ("version=2.3.4\n", "2.3.4"))

    def test_milestones_and_prereleases_are_normalized(self):
        for requested, normalized in (
            ("1.2.0-M1", "1.2.0a1"),
            ("1.2.0-M2", "1.2.0a2"),
            ("1.2.0-RC1", "1.2.0rc1"),
            ("1.2.0-beta", "1.2.0b0"),
            ("1.2.0b2", "1.2.0b2"),
        ):
            with self.subTest(requested=requested):
                self.assertEqual(apply_version(requested), (f"version={normalized}\n", normalized))

    def test_invalid_or_unpublishable_versions_are_rejected(self):
        for requested in ("", "1.2.0-SNAPSHOT", "1.2.0+build", "not-a-version"):
            with self.subTest(requested=requested), self.assertRaises(SystemExit):
                apply_version(requested)

    def test_release_checks_installed_distributions_against_h2(self):
        self.assertIn("OJP_TEST_H2: 'true'", BUILD)
        self.assertIn("OJP_TEST_DATABASE_CSV: tests/resources/h2_database.csv", BUILD)
        self.assertIn("OJP_TEST_DATABASE_XA: 'true'", BUILD)
        self.assertIn('for artifact in "${wheels[0]}" "${sdists[0]}"', BUILD)
        self.assertIn('python" -m unittest discover -s tests -v', BUILD)
        self.assertIn("python-ojp-server.log", BUILD)

    def test_dry_run_skips_all_python_registry_publication(self):
        main_publish = MAIN.split("\n  publish-python:\n", 1)[1]
        self.assertIn("if: ${{ inputs.include_python && !inputs.dry_run }}", main_publish)
        for job, registry in (("publish-testpypi", "testpypi"), ("publish-pypi", "pypi")):
            with self.subTest(registry=registry):
                publish = STANDALONE.split(f"\n  {job}:\n", 1)[1].split("\n  publish-", 1)[0]
                self.assertIn(f"if: ${{{{ !inputs.dry_run && inputs.registry == '{registry}' }}}}", publish)
                self.assertIn("pypa/gh-action-pypi-publish@release/v1", publish)


if __name__ == "__main__":
    unittest.main()
