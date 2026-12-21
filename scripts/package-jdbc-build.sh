#!/usr/bin/env bash
set -euo pipefail

repository=$1
archive=$2
test "$(basename "$repository")" = repository
test -d "$repository/org/openjproxy"
test -d ojp-jdbc-driver/target/classes
test -d ojp-jdbc-driver/target/test-classes
# Keep the archive layout stable even when Maven uses a custom repository.
tar -czf "$archive" -C "$(dirname "$repository")" repository/org/openjproxy \
  -C "$PWD" ojp-jdbc-driver/target
