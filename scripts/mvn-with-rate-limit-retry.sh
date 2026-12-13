#!/usr/bin/env bash
# Runs Maven, retrying only when Maven Central rejects a download with HTTP 429.
# Defaults to ten retries, with a five-second linear backoff.
set -uo pipefail

max_attempts="${MVN_RATE_LIMIT_ATTEMPTS:-11}"
delay_seconds="${MVN_RATE_LIMIT_DELAY_SECONDS:-5}"
maven="${MVN_COMMAND:-mvn}"

if [[ ! "$max_attempts" =~ ^[1-9][0-9]*$ || ! "$delay_seconds" =~ ^[0-9]+$ ]]; then
    echo "MVN_RATE_LIMIT_ATTEMPTS must be positive and MVN_RATE_LIMIT_DELAY_SECONDS must be nonnegative." >&2
    exit 1
fi

log_file=$(mktemp "${RUNNER_TEMP:-/tmp}/maven-build.XXXXXX")
trap 'rm -f "$log_file"' EXIT
maven_pid=
trap 'if [[ -n "$maven_pid" ]]; then kill "$maven_pid" 2>/dev/null || true; fi; exit 143' TERM

retry_options=()
for ((attempt = 1; attempt <= max_attempts; attempt++)); do
    "$maven" "$@" "${retry_options[@]}" 2>&1 | tee "$log_file" &
    pipeline_pid=$!
    maven_pid=$(jobs -p)
    if wait "$pipeline_pid"; then
        exit 0
    fi
    maven_pid=
    if ! grep -Eq 'Could not transfer artifact .*status code: 429' "$log_file" || [ "$attempt" -eq "$max_attempts" ]; then
        exit 1
    fi
    delay=$((attempt * delay_seconds))
    echo "Maven download was rate-limited; retrying in ${delay}s." >&2
    sleep "$delay"
    retry_options=(-U)
done
