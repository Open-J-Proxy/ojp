#!/usr/bin/env bash
# Runs Maven, retrying only when Maven Central rejects a download with HTTP 429.
set -uo pipefail

max_attempts="${MVN_RATE_LIMIT_ATTEMPTS:-3}"
delay_seconds="${MVN_RATE_LIMIT_DELAY_SECONDS:-60}"
log_file=$(mktemp "${RUNNER_TEMP:-/tmp}/maven-build.XXXXXX")
trap 'rm -f "$log_file"' EXIT

retry_options=()
for ((attempt = 1; attempt <= max_attempts; attempt++)); do
    if mvn "$@" "${retry_options[@]}" 2>&1 | tee "$log_file"; then
        exit 0
    fi
    if ! grep -Eq 'Could not transfer artifact .*status code: 429' "$log_file" || [ "$attempt" -eq "$max_attempts" ]; then
        exit 1
    fi
    delay=$((attempt * delay_seconds))
    echo "Maven download was rate-limited; retrying in ${delay}s." >&2
    sleep "$delay"
    retry_options=(-U)
done
