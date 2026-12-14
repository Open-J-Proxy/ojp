#!/usr/bin/env python3
"""Package a native ODBC driver build and its dependency notices."""

import argparse
import re
import shutil
import tarfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--platform", required=True, choices=(
        "linux-x86_64", "linux-aarch64", "macos-x86_64", "macos-arm64",
        "windows-x64", "windows-x86"))
    parser.add_argument("--build", required=True, type=Path)
    parser.add_argument("--vcpkg-installed", required=True, type=Path)
    parser.add_argument("--googleapis", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z][A-Za-z0-9]*)?", args.version):
        parser.error("invalid release version")

    name = f"ojp-odbc-{args.version}-{args.platform}"
    args.output.mkdir(parents=True, exist_ok=True)
    stage = args.output / name
    stage.mkdir()
    driver = ("ojp_odbc.dll" if args.platform.startswith("windows") else
              "libojp_odbc.dylib" if args.platform.startswith("macos") else
              "libojp_odbc.so")
    shutil.copy2(args.build / driver, stage / driver)
    if args.platform.startswith("windows"):
        shutil.copy2(args.build / "ojp_odbc_setup.dll", stage / "ojp_odbc_setup.dll")
        for script in ("install.ps1", "uninstall.ps1"):
            shutil.copy2(ROOT / "ojp-client-cpp-odbc" / "installer" / "windows" / script, stage / script)
    shutil.copy2(ROOT / "ojp-client-cpp-odbc" / "include" / "ojp_odbc_xa.h", stage)
    shutil.copy2(ROOT / "LICENSE", stage / "LICENSE")
    (stage / "licenses" / "googleapis").mkdir(parents=True)
    shutil.copy2(args.googleapis / "LICENSE", stage / "licenses" / "googleapis" / "LICENSE")
    notices = list((args.vcpkg_installed / "share").glob("*/copyright"))
    if not notices:
        raise RuntimeError("No vcpkg dependency licenses found")
    for notice in notices:
        destination = stage / "licenses" / notice.parent.name
        destination.mkdir(parents=True)
        shutil.copy2(notice, destination / "copyright")
        shutil.copy2(notice.parent / "vcpkg.spdx.json", destination / "vcpkg.spdx.json")
    shutil.copy2(args.build / "vcpkg-dependencies.txt", stage)
    (stage / "README.txt").write_text(
        f"OJP ODBC {args.version} ({args.platform})\n\n"
        "This is an unsigned preview archive. Match the driver architecture to your application.\n"
        "See https://github.com/Open-J-Proxy/ojp/blob/main/ojp-client-cpp-odbc/README.md\n"
        "for Driver Manager requirements, registration and connection examples.\n"
        "Windows: run install.ps1 as Administrator with -SourceDir64 or -SourceDir86\n"
        "pointing to the extracted folder. Linux/macOS: register the library with unixODBC.\n",
        encoding="utf-8",
    )
    if args.platform.startswith("windows"):
        archive = args.output / f"{name}.zip"
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as out:
            for path in sorted(stage.rglob("*")):
                if path.is_file():
                    out.write(path, path.relative_to(args.output))
    else:
        archive = args.output / f"{name}.tar.gz"
        with tarfile.open(archive, "w:gz") as out:
            out.add(stage, arcname=name)
    print(archive)


if __name__ == "__main__":
    main()
