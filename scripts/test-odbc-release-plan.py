#!/usr/bin/env python3
import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("odbc_release_plan", Path(__file__).with_name("odbc-release-plan.py"))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class ReleasePlanTest(unittest.TestCase):
    def test_feature_and_major_releases(self):
        for version in ("1.2.0", "2.0.0", "1.2.0-RC1", "1.2.0-M2"):
            with self.subTest(version=version):
                self.assertEqual(module.plan("1.2.0-SNAPSHOT", version, False),
                                 {"version": version, "enabled": True})

    def test_patch_and_opt_out(self):
        self.assertFalse(module.plan("1.2.1-SNAPSHOT", "", False)["enabled"])
        self.assertFalse(module.plan("1.2.1-SNAPSHOT", "1.2.1-RC1", False)["enabled"])
        self.assertFalse(module.plan("1.2.0-SNAPSHOT", "", True)["enabled"])

    def test_automatic_version_and_invalid_inputs(self):
        self.assertEqual(module.plan("1.2.0-SNAPSHOT", "", False)["version"], "1.2.0")
        self.assertEqual(module.plan("1.2.0", "", False)["version"], "1.2.0")
        self.assertEqual(module.plan("1.2.0-RC1", "", False)["version"], "1.2.0-RC1")
        for current, override in (("1.2-SNAPSHOT", ""), ("1.2.0-SNAPSHOT", "1.2"),
                                  ("1.2.0-SNAPSHOT", "1.2.0;echo"),
                                  ("1.2.0-SNAPSHOT", "100.0.0"),
                                  ("1.2.0-SNAPSHOT", "1.100.0")):
            with self.subTest(current=current, override=override):
                with self.assertRaises(ValueError):
                    module.plan(current, override, False)
        self.assertFalse(module.plan("1.2.0-SNAPSHOT", "100.0.0", True)["enabled"])

    def test_next_version_from_numeric_base_and_branch(self):
        for version, branch, expected in (
            ("1.2.0", "main", "1.3.0-SNAPSHOT"),
            ("1.2.0-RC1", "main", "1.3.0-SNAPSHOT"),
            ("1.2.1-RC1", "main", "1.2.2-SNAPSHOT"),
            ("1.2.0", "lts/1.2", "1.2.1-SNAPSHOT"),
            ("1.2.0", "feature/test", "1.2.1-SNAPSHOT"),
        ):
            with self.subTest(version=version, branch=branch):
                self.assertEqual(module.next_version(version, branch), expected)
        with self.assertRaises(ValueError):
            module.next_version("invalid", "main")


if __name__ == "__main__":
    unittest.main()
