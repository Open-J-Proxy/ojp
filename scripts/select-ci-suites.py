#!/usr/bin/env python3
"""Select CI suites from a PR's merge-base diff."""

import argparse
import os
from pathlib import Path, PurePosixPath
import subprocess


JAVA_MODULES = (
    "ojp-grpc-commons", "ojp-jdbc-driver", "ojp-server", "ojp-extension-api",
    "ojp-plugin-example", "ojp-plugin-sql-enhancer", "ojp-datasource-api",
    "ojp-datasource-hikari", "ojp-datasource-dbcp", "ojp-xa-pool-commons",
    "ojp-testcontainers", "spring-boot-starter-ojp",
)
CLIENTS = {
    "ojp-client-dotnet-ado-net": "dotnet",
    "ojp-client-ruby-dbi": "ruby",
    "ojp-client-python-dbapi": "python",
    "ojp-client-cpp-odbc": "cpp",
    "ojp-odbc-integration": "cpp",
    "ojp-client-dart-drift": "dart",
    "ojp-client-go-database-sql": "go",
    "ojp-client-php-pdo": "php",
    "ojp-node-driver": "node",
    "ojp-node-typeorm-adapter": "node_typeorm",
}
SCOPED_FILES = {
    ".github/workflows/cpp-odbc-database-integration.yml": "cpp",
    "scripts/run-odbc-ci-tests.sh": "cpp",
    "scripts/run-odbc-maven-tests.sh": "cpp",
    ".github/workflows/node-client-integration.yml": "node_workflow",
    ".github/workflows/node-oracle-integration.yml": "node",
    ".github/workflows/node-db2-integration.yml": "node",
    ".github/workflows/node-cockroachdb-integration.yml": "node",
}


def select(paths, full=False):
    affected = set()
    for path in paths:
        file = PurePosixPath(path)
        root = file.parts[0]
        if file.suffix == ".md" or root == "documents":
            continue
        if len(file.parts) == 1 and file.name.split(".")[0] in {"LICENSE", "NOTICE"}:
            continue
        if file.name == "pom.xml":
            full = True
        elif path in SCOPED_FILES:
            affected.add(SCOPED_FILES[path])
        elif root in CLIENTS:
            affected.add(CLIENTS[root])
        elif root in {"ojp-jdbc-driver", "ojp-testcontainers", "spring-boot-starter-ojp"}:
            affected.add(root)
        else:
            full = True

    java = full or bool(affected & {"ojp-jdbc-driver", "ojp-testcontainers"})
    framework = java or "spring-boot-starter-ojp" in affected
    modules = (JAVA_MODULES if full or "ojp-testcontainers" in affected else
               [module for module in JAVA_MODULES if module in affected])
    return {
        "full": full, "java": java, "java_build": framework,
        "java_modules": ",".join(modules), "framework": framework,
        **{suite: full or suite in affected for suite in set(CLIENTS.values())},
        "node": full or bool(affected & {"node", "node_workflow"}),
        "node_typeorm": full or bool(affected & {"node_typeorm", "node_workflow"}),
    }


def changed_paths(base, head):
    merge_base = subprocess.check_output(["git", "merge-base", base, head]).strip()
    # Treat renames as delete + add so both sides select their suites.
    diff = subprocess.check_output([
        "git", "diff", "--name-only", "--no-renames", "-z", merge_base, head, "--",
    ])
    return [os.fsdecode(path) for path in diff.split(b"\0") if path]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--event", required=True)
    parser.add_argument("--force-full", choices=("true", "false"), required=True)
    parser.add_argument("--checkout-outcome", required=True)
    args = parser.parse_args()
    full = args.event != "pull_request" or args.force_full == "true"
    reason = "Push, manual dispatch, or full-suite override." if full else "PR merge-base diff."
    paths = []
    if not full:
        try:
            if args.checkout_outcome != "success":
                raise ValueError("PR checkout unavailable")
            paths = changed_paths(os.environ["BASE_SHA"], os.environ["HEAD_SHA"])
        except (KeyError, OSError, ValueError, subprocess.CalledProcessError) as error:
            full = True
            reason = f"Change detection unavailable ({error}); selecting all suites."
    selected = select(paths, full)
    if selected["full"] and not full:
        reason = "Shared build input or unclassified path changed; selecting all suites."
    values = {key: str(value).lower() if isinstance(value, bool) else value
              for key, value in sorted(selected.items())}
    with Path(os.environ["GITHUB_OUTPUT"]).open("a") as output:
        output.writelines(f"{key}={value}\n" for key, value in values.items())
    with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a") as summary:
        summary.write(f"### CI suite selection\n{reason}\n\n| Suite | Selected |\n| --- | --- |\n")
        summary.writelines(f"| {key} | {value} |\n" for key, value in values.items())


if __name__ == "__main__":
    main()
