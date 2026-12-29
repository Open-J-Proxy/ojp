#!/usr/bin/env bash
set -euo pipefail

repo_root=$1
report=$2

cd "$repo_root/ojp-client-go-database-sql"
OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 \
    go test -count=1 -json ./client -run '^TestH2DatabaseShouldSupportL1CRUDAndLifecycle$' >"$report"

python3 - "$report" <<'PY'
import json
import sys

events = [json.loads(line) for line in open(sys.argv[1], encoding="utf-8") if line.strip()]
test = "TestH2DatabaseShouldSupportL1CRUDAndLifecycle"
if not any(event.get("Test") == test and event.get("Action") == "pass" for event in events):
    raise SystemExit("Go H2 L1 test did not report a pass event")
if any(event.get("Test", "").startswith(test) and event.get("Action") in {"skip", "fail"} for event in events):
    raise SystemExit("Go H2 L1 test was skipped or failed")
PY
