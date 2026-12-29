#!/usr/bin/env python3
"""Exercise the release tag and post-publication Git steps locally."""

import itertools
import os
import re
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
WORKFLOW = (ROOT / ".github/workflows/release.yml").read_text()


def step_script(name):
    match = re.search(
        rf"      - name: {re.escape(name)}\n.*?        run: \|\n(.*?)(?=\n      (?:- (?:name|uses):|#)|\n  [a-z]|\Z)",
        WORKFLOW,
        re.DOTALL,
    )
    if not match:
        raise AssertionError(f"Step not found: {name}")
    return textwrap.dedent(match.group(1)).replace(
        "${{ steps.versions.outputs.release }}", "2.0.0"
    )


class ReleaseApprovalTest(unittest.TestCase):
    def test_composite_dart_setup_disables_problem_matcher(self):
        action = (ROOT / ".github/actions/release-h2-gate/action.yml").read_text()
        dart = action.split("uses: dart-lang/setup-dart@v1.8.1\n", 1)[1].split("\n    - ", 1)[0]
        self.assertIn("problem-matcher: false", dart)

    def test_h2_gate_precedes_publication_and_selects_clients(self):
        release = WORKFLOW.split("\n  release:\n", 1)[1].split("\n  release-node:", 1)[0]
        gate = release.index("- name: Test release clients against every server target")
        for publication in ("- name: Deploy to Maven Central", "- name: Push tested Docker image",
                            "- name: Create GitHub Release"):
            self.assertLess(gate, release.index(publication))
        self.assertIn(
            "inputs.include_node || inputs.include_odbc || inputs.include_python || inputs.release_docker_hub",
            release,
        )
        self.assertIn("&& 'all' || 'jdbc'", release)
        self.assertIn("-Prelease,verify-tested-server", release)
        self.assertIn("-Dojp.shade.skip=true", release)
        self.assertIn("-Dojp.tested.server.path=", release)
        self.assertIn("-Dojp.tested.server.checksum=", release)
        self.assertLess(release.index("- name: Record tested server artifact"), gate)
        self.assertLess(gate, release.index("- name: Verify tested server artifact remains unchanged"))

        node = (ROOT / ".github/workflows/release-node.yml").read_text()
        self.assertLess(node.index("- name: Test Node against every server target"),
                        node.index("- name: Publish contract if this version is new"))
        self.assertLess(node.index("- name: Verify published contract compatibility"),
                        node.index("name: node-release-packages"))
        self.assertIn("needs.authorize.outputs.environment != 'release-publish'", node)
        self.assertIn("clients: node", node)

        odbc = (ROOT / ".github/workflows/release-odbc.yml").read_text()
        gate_job = odbc.split("\n  h2-gate:\n", 1)[1].split("\n  publish:", 1)[0]
        publish = odbc.split("\n  publish:\n", 1)[1].split("\n  next-development:", 1)[0]
        self.assertIn("clients: odbc", gate_job)
        self.assertIn("h2-gate", publish.split("\n    if:", 1)[0])
        self.assertIn("needs.h2-gate.result == 'success'", publish)

        docker = (ROOT / ".github/workflows/docker-build.yml").read_text()
        self.assertLess(docker.index("- name: Test clients against every server target"),
                        docker.index("- name: Push tested images"))
        self.assertIn("clients: all", docker)

    def test_external_releases_are_opt_in(self):
        inputs = WORKFLOW.split("    inputs:\n", 1)[1].split("\njobs:", 1)[0]
        for key, label in (
            ("release_maven_central", "Release JDBC to Maven Central"),
            ("release_docker_hub", "Release images to Docker Hub"),
            ("include_odbc", "Release ODBC to ojp-odbc-releases"),
            ("include_node", "Release OJP node client to NPM"),
            ("include_python", "Also publish the Python distribution version from pyproject.toml to PyPI"),
        ):
            with self.subTest(key=key):
                block = re.split(r"\n      (?=\S)", inputs.split(f"      {key}:\n", 1)[1], maxsplit=1)[0]
                self.assertIn(f"description: '{label}'", block)
                self.assertIn("default: 'false'", block)
                self.assertIn("type: boolean", block)

        for step, condition in (
            ("Deploy to Maven Central", "inputs.release_maven_central"),
            ("Validate Docker Hub credentials", "inputs.release_docker_hub"),
            ("Log in to Docker Hub", "inputs.release_docker_hub"),
            ("Push tested Docker image (${{ steps.versions.outputs.release }})", "inputs.release_docker_hub"),
        ):
            with self.subTest(step=step):
                block = WORKFLOW.split(f"      - name: {step}\n", 1)[1].split("\n      - name:", 1)[0]
                self.assertIn(f"if: ${{{{ inputs.dry_run == false && {condition} == true }}}}", block)
        for job, condition in (
            ("release-node", "include_node"),
            ("release-odbc", "include_odbc"),
            ("build-python", "include_python"),
        ):
            block = re.split(r"\n  (?=\S)", WORKFLOW.split(f"\n  {job}:\n", 1)[1], maxsplit=1)[0]
            expected = f"if: ${{{{ inputs.{condition} == true && inputs.dry_run == false }}}}"
            if job == "build-python":
                expected = "if: ${{ inputs.include_python }}"
            self.assertIn(expected, block)
        self.assertIn("inputs.dry_run == false && inputs.release_maven_central && secrets.GPG_PRIVATE_KEY", WORKFLOW)
        self.assertIn("if (${{ inputs.release_maven_central }})", WORKFLOW)
        self.assertIn("if (${{ inputs.release_docker_hub }})", WORKFLOW)

    def test_only_selected_destinations_require_credentials(self):
        script = step_script("Validate required secrets")
        secrets = {
            "SONATYPE_USERNAME": "value", "SONATYPE_PASSWORD": "value",
            "GPG_PRIVATE_KEY": "value", "GPG_PASSPHRASE": "value",
            "DOCKERHUB_USER": "value", "DOCKERHUB_TOKEN": "value",
        }
        cases = (
            (False, False, {}, True),
            (True, False, {k: v for k, v in secrets.items() if not k.startswith("DOCKER")}, True),
            (False, True, {k: v for k, v in secrets.items() if k.startswith("DOCKER")}, True),
            (True, True, secrets, True),
            (True, False, {}, False),
            (False, True, {}, False),
            (True, True, {"DOCKERHUB_USER": "value", "DOCKERHUB_TOKEN": "value"}, False),
        )
        for maven, docker, supplied, succeeds in cases:
            with self.subTest(maven=maven, docker=docker, supplied=supplied):
                env = os.environ | {key: "" for key in secrets} | supplied | {
                    "RELEASE_MAVEN": str(maven).lower(), "RELEASE_DOCKER": str(docker).lower(),
                }
                result = subprocess.run(["bash", "-e", "-c", script], env=env, capture_output=True, text=True)
                self.assertEqual(result.returncode == 0, succeeds, result.stderr)

    def test_node_reuses_only_the_main_release_approval(self):
        workflow = (ROOT / ".github/workflows/release-node.yml").read_text()
        script = textwrap.dedent(workflow.split("        id: caller\n        run: |\n", 1)[1]
                                 .split("\n      - name:", 1)[0])
        cases = (
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release.yml", "refs/heads/main", "release-publish"),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release.yml", "refs/heads/lts/1.0", "release-publish"),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release-node.yml", "refs/heads/main", "release"),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release-node.yml", "refs/heads/lts/1.0", "release"),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/other.yml", "refs/heads/main", "release"),
            ("workflow_dispatch", "other/ojp/.github/workflows/release.yml", "refs/heads/main", "release"),
            ("push", "Open-J-Proxy/ojp/.github/workflows/release.yml", "refs/heads/main", "release"),
        )
        for event, caller, ref, environment in cases:
            with self.subTest(event=event, caller=caller, ref=ref), tempfile.TemporaryDirectory() as directory:
                output = Path(directory) / "output"
                env = os.environ | {
                    "GITHUB_EVENT_NAME": event, "GITHUB_WORKFLOW_REF": f"{caller}@{ref}",
                    "GITHUB_REF": ref, "GITHUB_OUTPUT": str(output),
                }
                subprocess.run(["bash", "-e", "-c", script], env=env, check=True)
                self.assertEqual(output.read_text(), f"environment={environment}\n")

        self.assertIn("environment: ${{ steps.caller.outputs.environment }}", workflow)
        build = workflow.split("\n  build:\n", 1)[1].split("\n  publish:", 1)[0]
        self.assertIn("needs: authorize", build)
        self.assertIn("environment: ${{ needs.authorize.outputs.environment }}", build)
        publish = workflow.split("\n  publish:\n", 1)[1].split("\n  advance-versions:", 1)[0]
        self.assertIn("id-token: write", publish)

    def test_children_wait_for_the_approved_parent(self):
        parent = WORKFLOW.split("\n  release:\n", 1)[1].split("\n  release-node:", 1)[0]
        self.assertIn("environment: release", parent)
        self.assertIn("- name: Deploy to Maven Central", parent)
        self.assertIn("- name: Push tested Docker image", parent)
        node = WORKFLOW.split("\n  release-node:\n", 1)[1].split("\n  release-odbc:", 1)[0]
        self.assertIn("needs: release", node)
        odbc = WORKFLOW.split("\n  release-odbc:\n", 1)[1].split("\n  advance-development:", 1)[0]
        self.assertIn("needs: [plan-odbc, release]", odbc)
        python = WORKFLOW.split("\n  publish-python:\n", 1)[1].split("\n  advance-development:", 1)[0]
        self.assertIn("needs: [build-python, release]", python)
        self.assertIn("if: ${{ inputs.include_python && !inputs.dry_run }}", python)
        self.assertIn("name: pypi-publish", python)
        workflow = (ROOT / ".github/workflows/release-odbc.yml").read_text()
        approval = workflow.split("\n  approval:\n", 1)[1].split("\n  plan:", 1)[0]
        self.assertIn("needs.authorize.outputs.trusted_caller != 'true'", approval)
        self.assertIn("environment: release", approval)

    def test_selected_package_checks_gate_every_publication(self):
        release = WORKFLOW.split("\n  release:\n", 1)[1].split("\n  release-node:", 1)[0]
        self.assertIn("needs: [plan-odbc, verify-node, verify-odbc, build-python]", release)
        self.assertIn("needs.build-python.result == 'success'", release)
        self.assertIn("inputs.include_python == false && needs.build-python.result == 'skipped'", release)
        for client in ("node", "odbc"):
            verification = re.split(r"\n  (?=\S)", WORKFLOW.split(f"\n  verify-{client}:\n", 1)[1], maxsplit=1)[0]
            self.assertIn(f"inputs.include_{client} == true", verification)
            self.assertIn("dry_run: true", verification)
            self.assertIn(f"inputs.include_{client} == false || needs.verify-{client}.result == 'success'", release)
            publication = re.split(r"\n  (?=\S)", WORKFLOW.split(f"\n  release-{client}:\n", 1)[1], maxsplit=1)[0]
            self.assertIn("publish_only: true", publication)
            self.assertIn("inputs.dry_run == false", publication)

    def test_release_gate_only_allows_successful_selected_checks(self):
        release = WORKFLOW.split("\n  release:\n", 1)[1].split("\n  release-node:", 1)[0]
        expression = re.search(r"(?s)    if: >-\n\s+\$\{\{ (.*?) \}\}", release).group(1)
        statuses = ("success", "failure", "skipped", "cancelled")
        for node, odbc, python, node_result, odbc_result, python_result, plan_result, cancelled in itertools.product(
            (False, True), (False, True), (False, True), statuses, statuses, statuses, statuses, (False, True)
        ):
            values = {
                "!cancelled()": not cancelled,
                "needs.plan-odbc.result": plan_result,
                "inputs.include_node": node,
                "inputs.include_odbc": odbc,
                "inputs.include_python": python,
                "needs.verify-node.result": node_result,
                "needs.verify-odbc.result": odbc_result,
                "needs.build-python.result": python_result,
            }
            condition = expression
            for name, value in values.items():
                condition = condition.replace(name, repr(value))
            condition = condition.replace("false", "False").replace("true", "True")
            condition = condition.replace("&&", " and ").replace("||", " or ")
            actual = eval(f"({condition})", {"__builtins__": {}}, {})
            expected = (not cancelled and plan_result == "success"
                        and (not node or node_result == "success")
                        and (not odbc or odbc_result == "success")
                        and (python_result == "success" or (not python and python_result == "skipped")))
            self.assertEqual(actual, expected, values)

    def test_publish_only_reuses_verified_artifacts_and_requires_trusted_caller(self):
        for client, artifact in (("node", "node-release-packages"), ("odbc", "odbc-release-verified")):
            with self.subTest(client=client):
                workflow = (ROOT / f".github/workflows/release-{client}.yml").read_text()
                self.assertIn("Only the main release workflow can publish previously verified", workflow)
                self.assertIn(f"name: {artifact}", workflow)
                build = re.split(r"\n  (?=\S)", workflow.split("\n  build:\n", 1)[1], maxsplit=1)[0]
                self.assertIn("inputs.publish_only != true", build)
                publish = re.split(r"\n  (?=\S)", workflow.split("\n  publish:\n", 1)[1], maxsplit=1)[0]
                self.assertIn("inputs.publish_only == true", publish)
                self.assertIn("needs.", publish)
                self.assertIn(f"name: {artifact}", publish)
                self.assertIn("inputs.dry_run == false", publish)


class ReleaseWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.remote = self.root / "remote.git"
        self.work = self.root / "work"
        self.git("init", "--bare", str(self.remote), cwd=self.root)
        self.git("clone", str(self.remote), str(self.work), cwd=self.root)
        self.git("checkout", "-b", "main")
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.com")
        (self.work / "pom.xml").write_text("1.2.0\n")
        mvnw = self.work / "mvnw"
        mvnw.write_text("#!/bin/sh\nprintf '%s\\n' \"$NEXT_VERSION\" > pom.xml\n")
        mvnw.chmod(0o755)
        self.git("add", ".")
        self.git("commit", "-m", "source")
        self.base = self.git("rev-parse", "HEAD")
        self.git("push", "origin", "HEAD:refs/heads/main")
        self.git("checkout", "--detach")

    def git(self, *args, cwd=None):
        return subprocess.run(
            ["git", *args], cwd=cwd or self.work, check=True, capture_output=True, text=True
        ).stdout.strip()

    def run_step(self, script, **env):
        return subprocess.run(
            ["bash", "-e", "-c", script], cwd=self.work,
            env=os.environ | env, capture_output=True, text=True,
        )

    def test_manual_tag_does_not_commit_override(self):
        (self.work / "pom.xml").write_text("2.0.0\n")
        result = self.run_step(
            step_script("Commit release pom changes and create tag"),
            RELEASE_OVERRIDE="2.0.0", GITHUB_OUTPUT=str(self.root / "output"),
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.git("rev-parse", "v2.0.0^{}"), self.base)
        self.assertEqual(self.git("show", "v2.0.0:pom.xml"), "1.2.0")

    def test_automatic_tag_handles_changed_and_unchanged_sources(self):
        for contents in ("2.0.0\n", "1.2.0\n"):
            with self.subTest(contents=contents):
                (self.work / "pom.xml").write_text(contents)
                result = self.run_step(
                    step_script("Commit release pom changes and create tag"),
                    RELEASE_OVERRIDE="", GITHUB_OUTPUT=str(self.root / "output"),
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(self.git("show", "v2.0.0:pom.xml"), contents.strip())
                self.assertEqual(self.git("rev-parse", "refs/heads/main"), self.base)
                self.git("tag", "-d", "v2.0.0")
                self.git("checkout", "--detach", self.base)

    def test_finalization_requires_all_selected_releases_and_unmoved_branch(self):
        job = WORKFLOW.split("  advance-development:\n", 1)[1]
        for condition in (
            "inputs.dry_run == false", "inputs.release_version == ''",
            "needs.release.result == 'success'",
            "inputs.include_node == false || needs.release-node.result == 'success'",
            "inputs.include_odbc == false || needs.release-odbc.result == 'success'",
            "inputs.include_python == false || needs.publish-python.result == 'success'",
        ):
            self.assertIn(condition, job)
        verify = step_script("Verify release branch has not advanced")
        env = {"BASE_SHA": self.base, "GITHUB_REF_NAME": "main"}
        self.assertEqual(self.run_step(verify, **env).returncode, 0)
        self.git("checkout", "main")
        (self.work / "pom.xml").write_text("changed by another commit\n")
        self.git("commit", "-am", "concurrent change")
        self.git("push", "origin", "main")
        self.git("checkout", "--detach", self.base)
        result = self.run_step(verify, **env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Release branch changed", result.stdout)

    def test_finalization_pushes_next_version_after_tag(self):
        (self.work / "pom.xml").write_text("2.0.0\n")
        result = self.run_step(
            step_script("Commit release pom changes and create tag"),
            RELEASE_OVERRIDE="", GITHUB_OUTPUT=str(self.root / "output"),
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.git("--git-dir", str(self.remote), "rev-parse", "refs/heads/main"), self.base)
        env = {"NEXT_VERSION": "2.1.0-SNAPSHOT", "GITHUB_REF_NAME": "main", "BASE_SHA": self.base}
        result = self.run_step(step_script("Verify release branch has not advanced"), **env)
        self.assertEqual(result.returncode, 0, result.stderr)
        result = self.run_step(step_script("Set next Maven development version"), **env)
        self.assertEqual(result.returncode, 0, result.stderr)
        result = self.run_step(step_script("Commit and push development versions"), **env)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.git("--git-dir", str(self.remote), "show", "main:pom.xml"), "2.1.0-SNAPSHOT")
        self.assertEqual(self.git("show", "v2.0.0:pom.xml"), "2.0.0")


if __name__ == "__main__":
    unittest.main()
