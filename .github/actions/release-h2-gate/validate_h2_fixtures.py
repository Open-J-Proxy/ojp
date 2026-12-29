#!/usr/bin/env python3
"""Verify that every fixture used by the selected release-gate tests is H2 memory-only."""

import argparse
import csv
from pathlib import Path
import sys

FIXTURES = {
    "jdbc": ["ojp-jdbc-driver/src/test/resources/release_h2_gate_connection.csv"],
    "node": ["ojp-node-driver/testdata/h2_connections.csv"],
    "odbc": ["ojp-client-cpp-odbc/tests/testdata/h2_l1_connection.csv"],
    "go": ["ojp-client-go-database-sql/client/testdata/h2_l1_connection.csv"],
    "python": ["ojp-client-python-dbapi/tests/resources/h2.csv"],
    "php": ["ojp-client-php-pdo/tests/testdata/h2_l1_connection.csv"],
    "ruby": ["ojp-client-ruby-dbi/test/testdata/h2_l1_connection.csv"],
    "dart": ["ojp-client-dart-drift/testdata/h2_l1_connection.csv"],
    "dotnet": ["ojp-client-dotnet-ado-net/tests/Ojp.Client.IntegrationTests/TestData/h2_l1_connection.csv"],
}
CLIENT_FIXTURES = {
    "jdbc": ["jdbc"],
    "node": ["node"],
    "odbc": ["odbc"],
    "all": list(FIXTURES),
}


def uses_h2_memory(jdbc_url: str) -> bool:
    url = jdbc_url.strip().lower()
    if url.startswith("jdbc:ojp[") and "]_" in url:
        url = url.split("]_", 1)[1]
    return url.startswith(("jdbc:h2:mem:", "h2:mem:"))


def validate_fixtures(root: Path, clients: str) -> list[str]:
    errors = []
    for client in CLIENT_FIXTURES[clients]:
        for relative_path in FIXTURES[client]:
            path = root / relative_path
            try:
                with path.open(newline="", encoding="utf-8") as fixture:
                    rows = list(csv.reader(fixture, strict=True))
            except (OSError, csv.Error) as error:
                errors.append(f"{relative_path}: {error}")
                continue
            if not rows or any(len(row) < 1 or not uses_h2_memory(row[0]) for row in rows):
                errors.append(f"{relative_path}: every configured backend must use jdbc:h2:mem:")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--clients", choices=CLIENT_FIXTURES, required=True)
    args = parser.parse_args()
    errors = validate_fixtures(args.root, args.clients)
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print(f"Verified H2 in-memory connection fixtures for clients={args.clients}.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
