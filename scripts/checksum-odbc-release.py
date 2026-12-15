#!/usr/bin/env python3
"""Verify the expected ODBC archives and generate SHA-256 checksums."""

import argparse
import hashlib
import re
from pathlib import Path

PLATFORMS = {
    "linux-x86_64": "tar.gz",
    "linux-aarch64": "tar.gz",
    "macos-x86_64": "tar.gz",
    "macos-arm64": "tar.gz",
    "windows-x64": "zip",
    "windows-x86": "zip",
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--directory", required=True, type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z][A-Za-z0-9]*)?", args.version):
        parser.error("invalid release version")
    names = [f"ojp-odbc-{args.version}-{platform}.{extension}"
             for platform, extension in PLATFORMS.items()]
    found = {path.name for path in args.directory.iterdir() if path.is_file()}
    if found != set(names):
        parser.error(f"unexpected archive set; missing: {sorted(set(names) - found)}, "
                     f"extra: {sorted(found - set(names))}")
    lines = []
    for name in sorted(names):
        with (args.directory / name).open("rb") as file:
            digest = hashlib.file_digest(file, "sha256").hexdigest()
        lines.append(f"{digest}  {name}\n")
    (args.directory / "SHA256SUMS").write_text("".join(lines), encoding="utf-8")


if __name__ == "__main__":
    main()
