import importlib.util
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest


SCRIPT = Path(__file__).with_name("select-ci-suites.py").resolve()
SPEC = importlib.util.spec_from_file_location("select_ci_suites", SCRIPT)
selector = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(selector)


class SuiteSelectionTest(unittest.TestCase):
    def assert_full(self, result):
        self.assertEqual(",".join(selector.JAVA_MODULES), result["java_modules"])
        self.assertTrue(all(value is True for key, value in result.items() if key != "java_modules"))

    def test_shared_maven_inputs_select_every_suite(self):
        for path in (
            "pom.xml", "mvnw", "mvnw.cmd", ".mvn/wrapper/maven-wrapper.properties",
            ".mvn/maven.config", ".mvn/extensions.xml",
            "ojp-grpc-contract/proto/StatementService.proto",
            "ojp-extension-api/src/Extension.java", "ojp-plugin-example/src/Example.java",
            "ojp-plugin-sql-enhancer/src/Enhancer.java",
            "ojp-server/pom.xml", "ojp-odbc-integration/pom.xml",
            "scripts/odbc-jdbc-drivers/pom.xml", "spring-boot-starter-ojp/pom.xml",
            "scripts/mvn-with-rate-limit-retry.sh", "ojp-server/download-drivers.sh",
            ".github/actions/restore-jdbc-build/action.yml",
            "scripts/package-jdbc-build.py", "scripts/restore-jdbc-build.sh",
            "scripts/provision-ci-server-drivers.sh",
            ".github/actions/setup-maven-mirror/setup_maven_mirror.py",
            ".github/workflows/ci-test-selection.yml", "scripts/select-ci-suites.py",
        ):
            with self.subTest(path=path):
                self.assert_full(selector.select([path]))
        for module in ("ojp-extension-api", "ojp-plugin-example", "ojp-plugin-sql-enhancer"):
            self.assertIn(module, selector.select([], full=True)["java_modules"].split(","))

    def test_scoped_suites_and_documentation(self):
        self.assertFalse(any(selector.select(["README.md", "documents/guides/example.txt"]).values()))
        jdbc = selector.select(["ojp-jdbc-driver/src/main/java/Driver.java"])
        self.assertTrue(jdbc["java"])
        self.assertTrue(jdbc["framework"])
        self.assertEqual("ojp-jdbc-driver", jdbc["java_modules"])
        self.assertFalse(jdbc["node"])
        starter = selector.select(["spring-boot-starter-ojp/src/Starter.java"])
        self.assertTrue(starter["java_build"])
        self.assertFalse(starter["java"])
        self.assertTrue(starter["framework"])
        python = selector.select(["ojp-client-python-dbapi/tests/test_database.py"])
        self.assertTrue(python["python"])
        self.assertFalse(python["java"])
        self.assertFalse(python["java_build"])
        cpp = selector.select(["scripts/run-odbc-maven-tests.sh"])
        self.assertTrue(cpp["cpp"])
        self.assertFalse(cpp["java"])
        node = selector.select([".github/workflows/node-client-integration.yml"])
        self.assertTrue(node["node"])
        self.assertTrue(node["node_typeorm"])
        self.assertFalse(node["java"])

    def test_diff_keeps_both_sides_of_rename_and_ignores_base_only_changes(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)

            def git(*args):
                return subprocess.check_output(
                    ["git", "-c", "user.name=CI Test", "-c", "user.email=ci@example.org", *args],
                    cwd=root, stderr=subprocess.PIPE, text=True,
                ).strip()

            git("init", "-q")
            before = root / "ojp-node-driver" / "file with spaces.js"
            before.parent.mkdir()
            before.write_text("content\n")
            git("add", ".")
            git("commit", "-qm", "base")
            git("branch", "base")
            after = root / "ojp-client-go-database-sql" / before.name
            after.parent.mkdir()
            git("mv", str(before), str(after))
            git("commit", "-qm", "rename")
            head = git("rev-parse", "HEAD")
            git("switch", "base")
            (root / "pom.xml").write_text("<project/>")
            git("add", ".")
            git("commit", "-qm", "base-only change")
            # Exercise the same diff and output path as the reusable workflow.
            result = self.run_selector(root, base="base", head=head)
            self.assertEqual(("true", "true", "false"), (result["node"], result["go"], result["full"]))

    def run_selector(self, root, *, event="pull_request", forced="false", checkout="success",
                     base="invalid", head="HEAD"):
        output = root / "output"
        output.write_text("")
        subprocess.run(
            [sys.executable, str(SCRIPT), "--event", event, "--force-full", forced,
             "--checkout-outcome", checkout], check=True, cwd=root, capture_output=True,
            env={**os.environ, "BASE_SHA": base, "HEAD_SHA": head,
                 "GITHUB_OUTPUT": str(output), "GITHUB_STEP_SUMMARY": str(root / "summary")},
        )
        return dict(line.split("=", 1) for line in output.read_text().splitlines())

    def test_uncertain_detection_and_explicit_full_runs_fail_open(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            for options in ({}, {"checkout": "failure"}, {"event": "push"},
                            {"event": "workflow_dispatch"}, {"forced": "true"}):
                with self.subTest(options=options):
                    result = self.run_selector(root, **options)
                    self.assert_full({key: value == "true" if key != "java_modules" else value
                                      for key, value in result.items()})


if __name__ == "__main__":
    unittest.main()
