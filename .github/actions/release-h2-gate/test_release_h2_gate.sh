#!/usr/bin/env bash
set -euo pipefail

action_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd "$action_dir/../../.." && pwd)
runner="$action_dir/run_release_h2_gate.sh"

if output=$(env -u OJP_RELEASE_GATE_CLIENTS -u OJP_RELEASE_GATE_SERVER_JAR \
    -u OJP_RELEASE_GATE_STANDARD_IMAGE -u OJP_RELEASE_GATE_FULL_IMAGE \
    -u OJP_RELEASE_GATE_SLIM_IMAGE -u OJP_RELEASE_GATE_H2_DRIVER_DIR \
    GITHUB_ACTION_PATH="$action_dir" GITHUB_WORKSPACE="$repo_root" \
    bash "$runner" 2>&1); then
    echo "Expected missing inputs to fail." >&2
    exit 1
fi
[[ "$output" == *"Required release H2 gate input 'clients' is empty."* ]]

if output=$(env GITHUB_ACTION_PATH="$action_dir" GITHUB_WORKSPACE="$repo_root" \
    OJP_RELEASE_GATE_CLIENTS='jdbc; touch unexpected' \
    OJP_RELEASE_GATE_SERVER_JAR=missing.jar \
    OJP_RELEASE_GATE_STANDARD_IMAGE=invalid \
    OJP_RELEASE_GATE_FULL_IMAGE=invalid \
    OJP_RELEASE_GATE_SLIM_IMAGE=invalid \
    OJP_RELEASE_GATE_H2_DRIVER_DIR=missing \
    bash "$runner" 2>&1); then
    echo "Expected unsupported client input to fail." >&2
    exit 1
fi
[[ "$output" == *"Unsupported clients 'jdbc; touch unexpected'"* ]]

PYTHONDONTWRITEBYTECODE=1 python3 "$action_dir/validate_h2_fixtures.py" --root "$repo_root" --clients all
PYTHONDONTWRITEBYTECODE=1 PYTHONPATH="$action_dir" python3 -m unittest -v \
    test_validate_h2_fixtures test_verify_dotnet_trx test_verify_dart_report test_run_go_h2_test

echo "Release H2 gate input validation tests passed."
