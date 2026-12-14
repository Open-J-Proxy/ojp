#!/usr/bin/env python3
import subprocess
import sys
import tarfile
import tempfile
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


if __name__ == "__main__":
    unittest.main()
