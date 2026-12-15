#!/usr/bin/env python3
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import textwrap
import unittest
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).with_name("package-odbc-release.py")


class PackageTest(unittest.TestCase):
    def test_platform_archives_contain_driver_and_licenses(self):
        for platform, driver in (("linux-x86_64", "libojp_odbc.so"),
                                 ("macos-arm64", "libojp_odbc.dylib"),
                                 ("windows-x86", "ojp_odbc.dll")):
            with self.subTest(platform=platform), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                build, share, output = root / "build", root / "installed" / "share", root / "dist"
                build.mkdir()
                (share / "grpc").mkdir(parents=True)
                (share / "grpc" / "copyright").write_text("license")
                (share / "grpc" / "vcpkg.spdx.json").write_text("{}")
                (root / "googleapis").mkdir()
                (root / "googleapis" / "LICENSE").write_text("googleapis license")
                (build / driver).write_text("driver")
                (build / "vcpkg-dependencies.txt").write_text("grpc")
                if platform.startswith("windows"):
                    (build / "ojp_odbc_setup.dll").write_text("setup")
                subprocess.run([sys.executable, str(SCRIPT), "--version", "1.2.0-RC1",
                                "--platform", platform, "--build", str(build),
                                "--vcpkg-installed", str(root / "installed"),
                                "--googleapis", str(root / "googleapis"),
                                "--output", str(output)], check=True, capture_output=True)
                name = f"ojp-odbc-1.2.0-RC1-{platform}"
                if platform.startswith("windows"):
                    with zipfile.ZipFile(output / f"{name}.zip") as archive:
                        names = set(archive.namelist())
                    self.assertIn(f"{name}/ojp_odbc_setup.dll", names)
                    self.assertIn(f"{name}/install.ps1", names)
                else:
                    with tarfile.open(output / f"{name}.tar.gz") as archive:
                        names = set(archive.getnames())
                for file in (driver, "README.txt", "LICENSE", "ojp_odbc_xa.h",
                             "vcpkg-dependencies.txt", "licenses/grpc/copyright",
                             "licenses/grpc/vcpkg.spdx.json", "licenses/googleapis/LICENSE"):
                    self.assertIn(f"{name}/{file}", names)

    @unittest.skipUnless(shutil.which("pwsh"), "PowerShell is required")
    def test_windows_workflow_ignores_msvc_platform(self):
        workflow = (SCRIPT.parent.parent / ".github/workflows/odbc-release-build.yml").read_text()
        self.assertIn("OJP_RELEASE_PLATFORM: ${{ matrix.platform }}", workflow)
        package = re.search(
            r"(?m)^      - name: Package\n        shell: pwsh\n        run: \|\n"
            r"((?:          .*\n)+)", workflow)
        smoke = re.search(
            r"(?m)^      - name: Test packaged driver\n        shell: pwsh\n        run: \|\n"
            r"(          \$name = .*\n)", workflow)
        self.assertIsNotNone(package)
        self.assertIsNotNone(smoke)
        script = textwrap.dedent(package.group(1)).replace(
            "scripts/package-odbc-release.py", f'"{SCRIPT}"')
        script += textwrap.dedent(smoke.group(1)) + 'Write-Output $name\n'

        for arch in ("x64", "x86"):
            with self.subTest(arch=arch), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                build = root / "odbc-release-build"
                share = root / ".release-deps/vcpkg/installed" / f"{arch}-windows-static/share/grpc"
                googleapis = root / ".release-deps/googleapis"
                build.mkdir()
                share.mkdir(parents=True)
                googleapis.mkdir(parents=True)
                for file in ("ojp_odbc.dll", "ojp_odbc_setup.dll", "vcpkg-dependencies.txt"):
                    (build / file).write_text("test")
                for file in ("copyright", "vcpkg.spdx.json"):
                    (share / file).write_text("test")
                (googleapis / "LICENSE").write_text("test")
                env = os.environ | {
                    "OJP_RELEASE_VERSION": "1.2.0-RC1",
                    "OJP_RELEASE_PLATFORM": f"windows-{arch}",
                    "PLATFORM": arch,
                    "TRIPLET": f"{arch}-windows-static",
                }
                result = subprocess.run(["pwsh", "-NoProfile", "-Command", script],
                                        cwd=root, env=env, check=True, capture_output=True, text=True)
                name = f"ojp-odbc-1.2.0-RC1-windows-{arch}"
                self.assertEqual(result.stdout.strip().splitlines()[-1], name)
                self.assertTrue((root / "dist" / f"{name}.zip").is_file())


if __name__ == "__main__":
    unittest.main()
