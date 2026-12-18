#!/usr/bin/env python3
"""Verify that a Linux ODBC release library exports only its public API."""

import argparse
import subprocess
from pathlib import Path


def exported_symbols(nm_output):
    symbols = []
    for line in nm_output.splitlines():
        fields = line.split()
        if fields:
            symbols.append(fields[-1])
    return symbols


def validate_exports(nm_output):
    symbols = exported_symbols(nm_output)
    if not symbols:
        raise ValueError("No dynamic symbols found")

    unexpected = [symbol for symbol in symbols
                  if not symbol.startswith(("SQL", "OjpXA"))]
    missing = [prefix for prefix in ("SQL", "OjpXA")
               if not any(symbol.startswith(prefix) for symbol in symbols)]
    if unexpected or missing:
        details = []
        if missing:
            details.append("missing public exports: " + ", ".join(missing))
        if unexpected:
            details.append("unexpected exports: " + ", ".join(unexpected))
        raise ValueError("; ".join(details))
    return symbols


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("library", type=Path)
    args = parser.parse_args()
    result = subprocess.run(
        ["nm", "-D", "--defined-only", str(args.library)],
        check=True, capture_output=True, text=True)
    symbols = validate_exports(result.stdout)
    print(f"Verified {len(symbols)} public ODBC/XA exports")


if __name__ == "__main__":
    main()
