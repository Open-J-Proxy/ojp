#!/usr/bin/env bash
set -euo pipefail

drivers=$1

if [ "${2:-}" != "--check" ]; then
  for database in h2 postgresql mysql mariadb db2 oracle sqlserver; do
    group=common
    case "$database" in db2|oracle|sqlserver) group=$database ;; esac
    bash scripts/mvn-with-rate-limit-retry.sh --batch-mode --no-transfer-progress \
      -f scripts/odbc-jdbc-drivers/pom.xml "-Dodbc.database=$database" \
      "-Dodbc.drivers.directory=$drivers/$group" process-resources
  done
fi

shopt -s nullglob
for pattern in common/h2-*.jar common/postgresql-*.jar common/mysql-connector-j-*.jar \
  common/mariadb-java-client-*.jar db2/db2.jar oracle/oracle.jar sqlserver/mssql-jdbc-*.jar; do
  matches=("$drivers"/$pattern)
  if [[ -z "${matches[0]:-}" || -n "${matches[1]:-}" || ! -s "${matches[0]}" ]]; then
    echo "::error::Expected exactly one nonempty JDBC driver for $pattern."
    exit 1
  fi
  if ! unzip -p "${matches[0]}" META-INF/services/java.sql.Driver | grep '[[:graph:]]' >/dev/null; then
    echo "::error::Missing a JDBC service provider in ${matches[0]}."
    exit 1
  fi
done
