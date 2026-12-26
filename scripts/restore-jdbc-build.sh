#!/usr/bin/env bash
set -euo pipefail

restored="$RUNNER_TEMP/ojp-jdbc-build"
tar -xzf "$restored/ojp-jdbc-build.tar.gz" -C "$restored"
if [ "$(cat "$restored/commit")" != "$(git rev-parse HEAD)" ]; then
  echo "::error::The shared JDBC build was produced from a different commit."
  exit 1
fi
test -d "$restored/ojp-jdbc-driver/target/classes"
test -d "$restored/ojp-jdbc-driver/target/test-classes"
test -d "$restored/repository/org/openjproxy"
test -f "$restored/offline-settings.xml"
if [ -e "$GITHUB_WORKSPACE/ojp-jdbc-driver/target" ]; then
  echo "::error::The consumer already has a JDBC build directory."
  exit 1
fi
mv "$restored/ojp-jdbc-driver/target" "$GITHUB_WORKSPACE/ojp-jdbc-driver/"
printf '%s\n' \
  "JDBC_MAVEN_REPOSITORY=$restored/repository" \
  "JDBC_MAVEN_SETTINGS=$restored/offline-settings.xml" \
  "MAVEN_ARGS=--offline -s $restored/offline-settings.xml -gs $restored/offline-settings.xml -Dmaven.repo.local=$restored/repository" \
  >> "$GITHUB_ENV"

printf "%s\n" "Using the bundled Maven repository in offline mode for JDBC tests."
