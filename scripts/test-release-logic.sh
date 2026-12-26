#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

check() {
  local expected=$1
  shift
  local actual
  actual=$(bash scripts/release-version.sh "$@")
  if [[ "$actual" != "$expected" ]]; then
    echo "Expected $expected, got $actual for $*" >&2
    exit 1
  fi
}

check '1.2.0|1.3.0-SNAPSHOT|false|false' main 1.2.0 ''
check '1.2.0|1.3.0-SNAPSHOT|false|false' main 1.2.0-SNAPSHOT ''
check '1.2.1|1.2.2-SNAPSHOT|false|false' main 1.2.1 ''
check '1.2.0-M2|1.3.0-SNAPSHOT|true|false' main 1.2.0-M2 ''
check '1.2.0|1.2.1-SNAPSHOT|false|true' lts/1.2 1.2.0 ''
check '2.0.0|1.2.0-SNAPSHOT|false|false' main 1.2.0-SNAPSHOT 2.0.0
check '1.2.0-RC1|1.2.0-SNAPSHOT|true|false' main 1.2.0-SNAPSHOT 1.2.0-RC1
if bash scripts/release-version.sh lts/1.2 1.2.0 1.3.0 >/dev/null 2>&1 ||
   bash scripts/release-version.sh main 1.2.0 '1.2.0;echo bad' >/dev/null 2>&1; then
  echo "Invalid version or LTS release was accepted" >&2
  exit 1
fi
echo "Release version tests passed"
