#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
test_dir="$(mktemp -d)"
trap 'rm -rf "$test_dir"' EXIT

cat > "$test_dir/mvn" <<'EOF'
#!/usr/bin/env bash
count=0
[[ ! -f "$COUNT_FILE" ]] || count=$(cat "$COUNT_FILE")
count=$((count + 1))
echo "$count" > "$COUNT_FILE"
printf '%s\n' "$*" >> "$ARGS_FILE"
if ((count <= FAILURES)); then
    echo "$ERROR_MESSAGE"
    exit 1
fi
echo "BUILD SUCCESS"
EOF
chmod +x "$test_dir/mvn"

export MVN_COMMAND="$test_dir/mvn"
export MVN_RATE_LIMIT_DELAY_SECONDS=0
export COUNT_FILE="$test_dir/count" ARGS_FILE="$test_dir/args"
export ERROR_MESSAGE='[ERROR] Could not transfer artifact org.apache.maven.plugins:maven-surefire-plugin:pom:3.2.5 from/to central: status code: 429, reason phrase: Too Many Requests (429)'

export FAILURES=10
bash "$repo_root/scripts/mvn-with-rate-limit-retry.sh" surefire:test > "$test_dir/output" 2>&1
[[ $(cat "$COUNT_FILE") == 11 ]]
[[ $(grep -c -- '-U' "$ARGS_FILE") == 10 ]]
grep -q 'BUILD SUCCESS' "$test_dir/output"

rm "$COUNT_FILE" "$ARGS_FILE"
export FAILURES=11
if bash "$repo_root/scripts/mvn-with-rate-limit-retry.sh" test > "$test_dir/output" 2>&1; then
    echo "Expected persistent 429 to fail" >&2
    exit 1
fi
[[ $(cat "$COUNT_FILE") == 11 ]]

rm "$COUNT_FILE" "$ARGS_FILE"
export ERROR_MESSAGE='[ERROR] There are test failures.'
if bash "$repo_root/scripts/mvn-with-rate-limit-retry.sh" test > "$test_dir/output" 2>&1; then
    echo "Expected test failure to fail" >&2
    exit 1
fi
[[ $(cat "$COUNT_FILE") == 1 ]]

ln -s "$test_dir/mvn" "$test_dir/protoc-gen-dart"
export PATH="$test_dir:$PATH" FAILURES=1
for module in ojp-client-dart-drift ojp-client-go-database-sql ojp-client-php-pdo ojp-client-ruby-dbi; do
    rm "$COUNT_FILE" "$ARGS_FILE"
    if bash "$repo_root/$module/generate-proto.sh" --check > "$test_dir/output" 2>&1; then
        echo "Expected $module generation to report Maven failure" >&2
        exit 1
    fi
    [[ $(cat "$COUNT_FILE") == 1 ]]
    grep -Fq -- "-f $repo_root/pom.xml -pl ojp-grpc-commons generate-sources" "$ARGS_FILE"
done

if MVN_RATE_LIMIT_ATTEMPTS=0 bash "$repo_root/scripts/mvn-with-rate-limit-retry.sh" test > "$test_dir/output" 2>&1; then
    echo "Expected invalid attempt count to fail" >&2
    exit 1
fi

cat > "$test_dir/long-mvn" <<'EOF'
#!/usr/bin/env bash
echo "$$" > "$COUNT_FILE"
exec sleep 30
EOF
chmod +x "$test_dir/long-mvn"
rm "$COUNT_FILE"
MVN_COMMAND="$test_dir/long-mvn" bash "$repo_root/scripts/mvn-with-rate-limit-retry.sh" test > "$test_dir/output" 2>&1 &
wrapper_pid=$!
for ((i = 0; i < 100; i++)); do
    [[ ! -f "$COUNT_FILE" ]] || break
    sleep 0.1
done
[[ -f "$COUNT_FILE" ]]
maven_pid=$(cat "$COUNT_FILE")
kill "$wrapper_pid"
if wait "$wrapper_pid"; then
    echo "Expected terminated wrapper to fail" >&2
    exit 1
fi
for ((i = 0; i < 100; i++)); do
    if ! kill -0 "$maven_pid" 2>/dev/null; then break; fi
    sleep 0.1
done
if kill -0 "$maven_pid" 2>/dev/null; then
    echo "Maven process survived wrapper termination" >&2
    kill "$maven_pid"
    exit 1
fi

echo "Maven rate-limit retry tests passed."
