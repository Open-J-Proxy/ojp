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
    def test_skipped_approval_does_not_skip_build_or_publication(self):
        workflow = (ROOT / ".github/workflows/release-odbc.yml").read_text()
        jobs = dict(re.findall(
            r"(?ms)^  ([a-z][a-z-]*):\n(.*?)(?=^  [a-z][a-z-]*:|\Z)", workflow,
        ))
        dependencies = {
            "build": ("plan",),
            "verify": ("plan", "build"),
            "publish": ("plan", "verify"),
            "next-development": ("authorize", "plan", "build", "verify", "publish"),
        }
        for name, required in dependencies.items():
            with self.subTest(job=name):
                condition = re.search(r"(?ms)^    if: (.*?)(?=^    [a-z][a-z-]*:)", jobs[name])
                self.assertIsNotNone(condition)
                condition = condition.group(1)
                # A status function prevents GitHub adding implicit success(),
                # which otherwise treats the skipped approval ancestor as a skip.
                self.assertIn("!cancelled()", condition)
                for dependency in required:
                    self.assertIn(f"needs.{dependency}.result == 'success'", condition)
        self.assertIn("inputs.dry_run == false", jobs["publish"])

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
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release.yml@refs/heads/main", True, False),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release.yml@refs/heads/lts/1.0", True, False),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/release-odbc.yml@refs/heads/main", False, True),
            ("workflow_dispatch", "Open-J-Proxy/ojp/.github/workflows/Release.yml@refs/heads/main", False, False),
            ("workflow_dispatch", "other/ojp/.github/workflows/release.yml@refs/heads/main", False, False),
            ("push", "Open-J-Proxy/ojp/.github/workflows/release.yml@refs/heads/main", False, False),
        )
        for event, ref, trusted, standalone in cases:
            with self.subTest(event=event, ref=ref), tempfile.TemporaryDirectory() as directory:
                output = Path(directory) / "output"
                env = os.environ | {
                    "GITHUB_EVENT_NAME": event,
                    "GITHUB_WORKFLOW_REF": ref,
                    "GITHUB_REPOSITORY": "Open-J-Proxy/ojp",
                    "GITHUB_REF": "refs/heads/main",
                    "GITHUB_OUTPUT": str(output),
                }
                subprocess.run(["bash", "-e", "-c", script], env=env, check=True)
                self.assertEqual(output.read_text(), f"trusted_caller={str(trusted).lower()}\n"
                                 f"standalone={str(standalone).lower()}\n")

    def test_next_development_is_gated_and_rejects_branch_changes(self):
        workflow = (ROOT / ".github/workflows/release-odbc.yml").read_text()
        job = workflow.split("  next-development:\n", 1)[1].split("\n  summary:", 1)[0]
        self.assertIn("needs: [authorize, plan, build, verify, publish]", job)
        for condition in ("standalone == 'true'", "inputs.version == ''",
                          "inputs.dry_run == false", "needs.publish.result == 'success'"):
            self.assertIn(condition, job)
        script = textwrap.dedent(job.split("        run: |\n", 1)[1])

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            remote, work = root / "remote.git", root / "work"

            def git(*args, cwd=root):
                return subprocess.run(["git", *args], cwd=cwd, check=True,
                                      capture_output=True, text=True).stdout.strip()

            git("init", "--bare", str(remote))
            git("clone", str(remote), str(work))
            git("checkout", "-b", "main", cwd=work)
            git("config", "user.name", "Test", cwd=work)
            git("config", "user.email", "test@example.com", cwd=work)
            (work / "pom.xml").write_text("1.2.0-SNAPSHOT\n")
            mvnw = work / "mvnw"
            mvnw.write_text("#!/bin/sh\nprintf '%s\\n' 1.3.0-SNAPSHOT > pom.xml\n")
            mvnw.chmod(0o755)
            git("add", ".", cwd=work)
            git("commit", "-m", "initial", cwd=work)
            sha = git("rev-parse", "HEAD", cwd=work)
            git("push", "origin", "HEAD:refs/heads/main", cwd=work)
            env = os.environ | {"GITHUB_REF_NAME": "main", "GITHUB_REF_TYPE": "branch",
                                "GITHUB_SHA": sha, "NEXT_VERSION": "1.3.0-SNAPSHOT"}
            subprocess.run(["bash", "-e", "-c", script], cwd=work, env=env, check=True,
                           capture_output=True, text=True)
            self.assertEqual(git("show", "HEAD:pom.xml", cwd=work), "1.3.0-SNAPSHOT")
            self.assertEqual(git("rev-parse", "HEAD", cwd=work),
                             git("--git-dir", str(remote), "rev-parse", "refs/heads/main"))

            git("checkout", "--detach", sha, cwd=work)
            result = subprocess.run(["bash", "-e", "-c", script], cwd=work, env=env,
                                    capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Branch changed", result.stdout)
            self.assertEqual((work / "pom.xml").read_text(), "1.2.0-SNAPSHOT\n")


if __name__ == "__main__":
    unittest.main()
