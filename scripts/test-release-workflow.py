#!/usr/bin/env python3
"""Exercise the release tag and post-publication Git steps locally."""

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
    def test_node_reuses_only_the_main_release_approval(self):
        workflow = (ROOT / ".github/workflows/release-node.yml").read_text()
        script = textwrap.dedent(workflow.split("        id: caller\n        run: |\n", 1)[1]
                                 .split("\n  build:", 1)[0])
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
        build = workflow.split("\n  build:\n", 1)[1].split("\n  advance-versions:", 1)[0]
        self.assertIn("needs: authorize", build)
        self.assertIn("environment: ${{ needs.authorize.outputs.environment }}", build)
        self.assertIn("id-token: write", build)

    def test_children_wait_for_the_approved_parent(self):
        parent = WORKFLOW.split("\n  release:\n", 1)[1].split("\n  release-node:", 1)[0]
        self.assertIn("environment: release", parent)
        self.assertIn("- name: Deploy to Maven Central", parent)
        self.assertIn("- name: Push tested Docker image", parent)
        node = WORKFLOW.split("\n  release-node:\n", 1)[1].split("\n  release-odbc:", 1)[0]
        self.assertIn("needs: release", node)
        odbc = WORKFLOW.split("\n  release-odbc:\n", 1)[1].split("\n  advance-development:", 1)[0]
        self.assertIn("needs: [plan-odbc, release]", odbc)
        workflow = (ROOT / ".github/workflows/release-odbc.yml").read_text()
        approval = workflow.split("\n  approval:\n", 1)[1].split("\n  plan:", 1)[0]
        self.assertIn("needs.authorize.outputs.trusted_caller != 'true'", approval)
        self.assertIn("environment: release", approval)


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
