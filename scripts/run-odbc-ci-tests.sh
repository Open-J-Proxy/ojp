#!/usr/bin/env bash
set -euo pipefail

pattern=$1
expected=$2
report=$3
ctest --test-dir ojp-client-cpp-odbc/build -R "$pattern" \
  --output-on-failure --no-tests=error --output-junit "$report"
python3 - "$report" "$expected" <<'PY'
import sys
import xml.etree.ElementTree as ET

root = ET.parse(sys.argv[1]).getroot()
tests = root.findall(".//testcase")
expected = int(sys.argv[2])
skipped = sum(test.find("skipped") is not None for test in tests)
if len(tests) != expected or skipped:
    raise SystemExit(f"Expected {expected} tests without skips, got {len(tests)} tests and {skipped} skips")
PY
