#!/usr/bin/env python3
"""Determine the version and whether to build ODBC for a release."""

import argparse
import json
import re
import xml.etree.ElementTree as ET
from pathlib import Path

VERSION = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z][A-Za-z0-9]*)?$")


def plan(current, override, skip):
    if override:
        version = override
    else:
        version = current.removesuffix("-SNAPSHOT")
    if not VERSION.fullmatch(version):
        raise ValueError(f"Invalid release version: {version!r}")
    major, minor, patch = (int(part) for part in version.split("-", 1)[0].split("."))
    enabled = not skip and patch == 0
    if enabled and (major > 99 or minor > 99):
        raise ValueError("ODBC SQL_DRIVER_VER requires major and minor versions <= 99; skip ODBC")
    return {"version": version, "enabled": enabled}


def next_version(version, branch):
    if not VERSION.fullmatch(version) or not branch:
        raise ValueError("A valid release version and branch are required")
    major, minor, patch = (int(part) for part in version.split("-", 1)[0].split("."))
    if branch == "main" and patch == 0:
        return f"{major}.{minor + 1}.0-SNAPSHOT"
    return f"{major}.{minor}.{patch + 1}-SNAPSHOT"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pom", type=Path, default=Path("pom.xml"))
    parser.add_argument("--version", default="")
    parser.add_argument("--skip", action="store_true")
    parser.add_argument("--branch", default="")
    args = parser.parse_args()
    root = ET.parse(args.pom).getroot()
    current = root.findtext("{http://maven.apache.org/POM/4.0.0}version")
    if not current:
        parser.error("root POM has no version")
    try:
        result = plan(current, args.version, args.skip)
        if args.branch:
            result["next_version"] = next_version(result["version"], args.branch)
        print(json.dumps(result))
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
