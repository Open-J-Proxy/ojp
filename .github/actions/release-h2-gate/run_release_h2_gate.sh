#!/usr/bin/env bash
set -euo pipefail
unset OJP_TEST_H2_CSV

action_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
repo_root=${GITHUB_WORKSPACE:-$(cd "$action_dir/../../.." && pwd)}
repo_root=$(cd "$repo_root" && pwd)
cd "$repo_root"

clients=${OJP_RELEASE_GATE_CLIENTS:-}
server_jar_input=${OJP_RELEASE_GATE_SERVER_JAR:-}
standard_image=${OJP_RELEASE_GATE_STANDARD_IMAGE:-}
full_image=${OJP_RELEASE_GATE_FULL_IMAGE:-}
slim_image=${OJP_RELEASE_GATE_SLIM_IMAGE:-}
h2_driver_input=${OJP_RELEASE_GATE_H2_DRIVER_DIR:-}
dependency_root=
remove_dependency_root=
if [[ "$clients" == all || "$clients" == odbc ]]; then
    dependency_root="$action_dir/.dependencies-${GITHUB_RUN_ID:-local}-${GITHUB_JOB:-local}"
    if [[ -n "${GITHUB_RUN_ID:-}" ]]; then
        remove_dependency_root=$dependency_root
    fi
fi

work_dir=
server_pid=
container_name=
container_owner=
current_target=
owner_token="${GITHUB_RUN_ID:-local}-${GITHUB_JOB:-local}-$$-$RANDOM"
cleanup() {
    local status=$?
    local actual_owner
    trap - EXIT INT TERM

    if [[ -n "$server_pid" ]]; then
        if kill -0 "$server_pid" 2>/dev/null; then
            kill -TERM "$server_pid" 2>/dev/null || true
            for _ in {1..10}; do
                kill -0 "$server_pid" 2>/dev/null || break
                sleep 1
            done
            if kill -0 "$server_pid" 2>/dev/null; then
                kill -KILL "$server_pid" 2>/dev/null || true
            fi
        fi
        wait "$server_pid" 2>/dev/null || true
        server_pid=
    fi

    if [[ -n "$container_name" ]]; then
        if docker container inspect "$container_name" >/dev/null 2>&1; then
            actual_owner=$(docker inspect --format '{{ index .Config.Labels "com.openjproxy.release-h2-gate" }}' "$container_name" 2>/dev/null || true)
            if [[ "$actual_owner" != "$container_owner" ]]; then
                echo "::error::Refusing to remove container $container_name because its ownership label does not match." >&2
                status=1
            else
                if [[ -n "$work_dir" ]]; then
                    docker logs "$container_name" >"$work_dir/$current_target-server.log" 2>&1 || true
                fi
                if ! docker rm -f "$container_name" >/dev/null; then
                    echo "::error::Failed to remove owned OJP container $container_name." >&2
                    status=1
                fi
            fi
        fi
        container_name=
        container_owner=
    fi

    if (( status != 0 )) && [[ -n "$work_dir" ]]; then
        echo "::error::Release H2 gate failed${current_target:+ during $current_target}." >&2
        for log in "$work_dir"/*-server.log "$work_dir"/*-tests.log \
            "$work_dir"/*-configure.log "$work_dir"/*-build.log \
            "$work_dir"/*-report.json "$work_dir"/*-report.xml; do
            [[ -f "$log" ]] || continue
            printf '\n===== %s =====\n' "$log" >&2
            cat "$log" >&2
        done
    fi

    if [[ -n "$work_dir" && -n "${RUNNER_TEMP:-}" ]]; then
        local results_dir="$RUNNER_TEMP/ojp-release-h2-results"
        if mkdir -p "$results_dir"; then
            for log in "$work_dir"/*-server.log "$work_dir"/*-tests.log \
                "$work_dir"/*-configure.log "$work_dir"/*-build.log \
                "$work_dir"/*-report.json "$work_dir"/*-report.xml; do
                [[ -f "$log" ]] || continue
                if ! cp -- "$log" "$results_dir/"; then
                    echo "::error::Failed to save release H2 test results." >&2
                    status=1
                fi
            done
        else
            echo "::error::Failed to create release H2 results directory." >&2
            status=1
        fi
    fi

    if [[ -n "$work_dir" ]]; then
        rm -rf -- "$work_dir"
    fi
    if [[ -n "$remove_dependency_root" ]]; then
        rm -rf -- "$remove_dependency_root"
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

for input_name in clients server-jar standard-image full-image slim-image h2-driver-dir; do
    case "$input_name" in
        clients) input_value=$clients ;;
        server-jar) input_value=$server_jar_input ;;
        standard-image) input_value=$standard_image ;;
        full-image) input_value=$full_image ;;
        slim-image) input_value=$slim_image ;;
        h2-driver-dir) input_value=$h2_driver_input ;;
    esac
    if [[ -z "$input_value" ]]; then
        echo "::error::Required release H2 gate input '$input_name' is empty." >&2
        exit 2
    fi
done

case "$clients" in
    jdbc|node|odbc|all) ;;
    *)
        echo "::error::Unsupported clients '$clients'; expected jdbc, node, odbc, or all." >&2
        exit 2
        ;;
esac

resolve_repo_path() {
    local value=$1
    if [[ "$value" = /* ]]; then
        printf '%s\n' "$value"
    else
        printf '%s\n' "$repo_root/$value"
    fi
}

server_jar=$(resolve_repo_path "$server_jar_input")
h2_driver_dir=$(resolve_repo_path "$h2_driver_input")
if [[ ! -f "$server_jar" ]]; then
    echo "::error::Server JAR does not exist: $server_jar" >&2
    exit 2
fi
if [[ ! -d "$h2_driver_dir" ]] || ! find "$h2_driver_dir" -maxdepth 1 -type f -iname 'h2*.jar' -print -quit | grep -q .; then
    echo "::error::H2 driver directory must contain an H2 JDBC JAR: $h2_driver_dir" >&2
    exit 2
fi
for image in "$standard_image" "$full_image" "$slim_image"; do
    if [[ "$image" == *[[:space:]]* ]]; then
        echo "::error::Docker image tags cannot contain whitespace." >&2
        exit 2
    fi
done

if [[ "$clients" == all || "$clients" == odbc ]]; then
    googleapis_dir="$dependency_root/googleapis"
    if [[ ! -f "$googleapis_dir/google/type/date.proto" || ! -f "$googleapis_dir/google/type/timeofday.proto" ]]; then
        echo "::error::ODBC tests require the pinned googleapis checkout at $googleapis_dir." >&2
        exit 2
    fi
fi

work_dir="$action_dir/.work-${GITHUB_RUN_ID:-local}-${GITHUB_JOB:-local}-$$-$RANDOM"
mkdir "$work_dir"

if ! docker info >/dev/null 2>&1; then
    echo "::error::Docker daemon is unavailable; this gate requires all three local image tags." >&2
    exit 1
fi
for image in "$standard_image" "$full_image" "$slim_image"; do
    if ! docker image inspect "$image" >/dev/null 2>&1; then
        echo "::error::Required local OJP image is not present: $image" >&2
        exit 1
    fi
done

python3 "$action_dir/validate_h2_fixtures.py" --root "$repo_root" --clients "$clients"

require_free_server_port() {
    if (echo >/dev/tcp/127.0.0.1/1059) >/dev/null 2>&1; then
        echo "::error::TCP port 1059 is already in use; refusing to interfere with another server." >&2
        return 1
    fi
}

wait_for_server() {
    local log_file=$1
    for _ in {1..90}; do
        if grep -qF 'OJP gRPC Server started' "$log_file" 2>/dev/null; then
            echo "OJP server ready for $current_target."
            return 0
        fi
        if [[ -n "$server_pid" ]] && ! kill -0 "$server_pid" 2>/dev/null; then
            echo "::error::OJP server process exited before readiness." >&2
            return 1
        fi
        if [[ -n "$container_name" ]] && [[ "$(docker inspect -f '{{.State.Running}}' "$container_name" 2>/dev/null || true)" != true ]]; then
            echo "::error::OJP container exited before readiness." >&2
            docker logs "$container_name" >&2 || true
            return 1
        fi
        sleep 1
    done
    echo "::error::Timed out waiting for OJP gRPC readiness." >&2
    return 1
}

start_jar_target() {
    current_target=server-jar
    require_free_server_port
    local log_file="$work_dir/$current_target-server.log"
    echo "Starting exact server JAR for $current_target."
    java -Duser.timezone=UTC "-Dojp.libs.path=$h2_driver_dir" -jar "$server_jar" >"$log_file" 2>&1 &
    server_pid=$!
    wait_for_server "$log_file"
}

start_image_target() {
    local label=$1 image=$2
    current_target=$label
    require_free_server_port
    container_name="ojp-release-h2-${owner_token}-$label"
    container_owner=$owner_token
    local log_file="$work_dir/$current_target-server.log"
    echo "Starting image '$image' as independent target '$label'."
    docker run --detach --name "$container_name" \
        --label "com.openjproxy.release-h2-gate=$container_owner" \
        --network host \
        --env JAVA_TOOL_OPTIONS=-Duser.timezone=UTC \
        "$image" >/dev/null
    : >"$log_file"
    wait_image_readiness "$log_file"
}

wait_image_readiness() {
    local log_file=$1
    for _ in {1..90}; do
        docker logs "$container_name" >"$log_file" 2>&1 || true
        if grep -qF 'OJP gRPC Server started' "$log_file"; then
            echo "OJP container ready for $current_target."
            return 0
        fi
        if [[ "$(docker inspect -f '{{.State.Running}}' "$container_name" 2>/dev/null || true)" != true ]]; then
            echo "::error::OJP container exited before readiness." >&2
            return 1
        fi
        sleep 1
    done
    echo "::error::Timed out waiting for OJP gRPC readiness." >&2
    return 1
}

run_timed() {
    local description=$1 log_file=$2
    shift 2
    echo "Running $description against $current_target."
    timeout --signal=TERM --kill-after=10s 240s "$@" >"$log_file" 2>&1
}

run_jdbc() {
    local report="$work_dir/$current_target-jdbc-report.xml"
    local log_file="$work_dir/$current_target-jdbc-tests.log"
    local surefire_report="$repo_root/ojp-jdbc-driver/target/surefire-reports/TEST-org.openjproxy.jdbc.h2.H2ReleaseGateIntegrationTest.xml"
    rm -f -- "$surefire_report"
    run_timed "JDBC H2 L1 CRUD test" "$log_file" \
        ./mvnw --batch-mode --no-transfer-progress -pl ojp-jdbc-driver -am \
        -Dtest=H2ReleaseGateIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false \
        -Duser.timezone=UTC test
    python3 - "$surefire_report" <<'PY' >"$report"
import sys
import xml.etree.ElementTree as ET

root = ET.parse(sys.argv[1]).getroot()
if root.attrib.get("tests") != "1" or any(root.attrib.get(key) != "0" for key in ("failures", "errors", "skipped")):
    raise SystemExit(f"JDBC release-gate test did not pass exactly once: {root.attrib}")
print(ET.tostring(root, encoding="unicode"))
PY
}

run_node() {
    local report="$work_dir/$current_target-node-report.json"
    local log_file="$work_dir/$current_target-node-tests.log"
    run_timed "Node H2 L1 integration test" "$log_file" bash -c \
        'cd "$1/ojp-node-driver" && OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 npx jest --runInBand test/integration.h2.l1.test.ts --json --outputFile="$2"' \
        _ "$repo_root" "$report"
    node - "$report" <<'NODE'
const fs = require('fs');
const result = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
if (!result.numTotalTests || result.numPendingTests || result.numFailedTests ||
    result.numFailedTestSuites || result.numRuntimeErrorTestSuites ||
    result.numPassedTests !== result.numTotalTests) {
  throw new Error(`Node H2 L1 tests did not all execute and pass: ${JSON.stringify(result)}`);
}
NODE
}

run_odbc() {
    local build_dir="$work_dir/odbc-build"
    local googleapis_dir="$dependency_root/googleapis"
    local log_file="$work_dir/$current_target-odbc-tests.log"
    timeout --signal=TERM --kill-after=10s 180s \
        cmake -S "$repo_root/ojp-client-cpp-odbc" -B "$build_dir" -G Ninja \
            -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=ON \
            "-DGOOGLEAPIS_PROTO_DIR=$googleapis_dir" >"$work_dir/$current_target-odbc-configure.log" 2>&1
    timeout --signal=TERM --kill-after=10s 1200s \
        cmake --build "$build_dir" --target ojp_odbc_l1_integration_test --parallel 2 \
        >"$work_dir/$current_target-odbc-build.log" 2>&1
    run_timed "C++ ODBC H2 L1 integration test" "$log_file" \
        env OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 \
        ODBCSYSINI="$build_dir/odbc" ctest --test-dir "$build_dir" \
        --output-on-failure --no-tests=error -R '^OjpOdbcH2L1Integration$'
    if ! grep -q '100% tests passed' "$log_file"; then
        echo "::error::ODBC CTest did not report a passing integration test." >&2
        return 1
    fi
    if ! grep -Eq 'OjpOdbcH2L1Integration[[:space:]]+.*Passed' "$log_file" ||
        grep -q '\*\*\*Skipped' "$log_file"; then
        echo "::error::ODBC H2 integration test did not execute and pass." >&2
        return 1
    fi
}

run_go() {
    local log_file="$work_dir/$current_target-go-tests.log"
    run_timed "Go H2 L1 integration test" "$log_file" bash -c \
        'cd "$1/ojp-client-go-database-sql" && OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 go test -count=1 -json ./client -run "^TestH2DatabaseShouldSupportL1CRUDAndLifecycle$"' \
        _ "$repo_root"
    python3 - "$log_file" <<'PY'
import json
import sys

events = [json.loads(line) for line in open(sys.argv[1], encoding="utf-8") if line.strip()]
test = "TestH2DatabaseShouldSupportL1CRUDAndLifecycle"
if not any(event.get("Test") == test and event.get("Action") == "pass" for event in events):
    raise SystemExit("Go H2 L1 test did not report a pass event")
if any(event.get("Test", "").startswith(test) and event.get("Action") in {"skip", "fail"} for event in events):
    raise SystemExit("Go H2 L1 test was skipped or failed")
PY
}

run_python() {
    local log_file="$work_dir/$current_target-python-tests.log"
    run_timed "Python DB-API H2 L1 CRUD test" "$log_file" bash -c \
        'cd "$1/ojp-client-python-dbapi/tests" && OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 python -m unittest -v test_h2.H2IntegrationTests.test_crud_exact_counts_and_fetch_methods' \
        _ "$repo_root"
    grep -Eq '^Ran 1 test in ' "$log_file"
    grep -q '^OK$' "$log_file"
    ! grep -q 'skipped=' "$log_file"
}

run_php() {
    local log_file="$work_dir/$current_target-php-tests.log"
    run_timed "PHP PDO H2 L1 CRUD test" "$log_file" bash -c \
        'cd "$1/ojp-client-php-pdo" && OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 php tests/h2_l1_integration.php' \
        _ "$repo_root"
    grep -qF 'PASS: PHP PDO-compatible OJP H2 L1 CRUD and lifecycle' "$log_file"
    ! grep -q '^SKIP:' "$log_file"
}

run_ruby() {
    local log_file="$work_dir/$current_target-ruby-tests.log"
    run_timed "Ruby DBI H2 L1 CRUD test" "$log_file" bash -c \
        'cd "$1/ojp-client-ruby-dbi" && OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 bundle exec ruby test/integration/h2_l1_test.rb --name test_h2_supports_l1_crud_and_lifecycle' \
        _ "$repo_root"
    grep -Eq '^1 runs, [0-9]+ assertions, 0 failures, 0 errors, 0 skips$' "$log_file"
}

run_dart() {
    local report="$work_dir/$current_target-dart-report.json"
    local log_file="$work_dir/$current_target-dart-tests.log"
    run_timed "Dart H2 L1 integration test" "$log_file" bash -c \
        'cd "$1/ojp-client-dart-drift" && OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 dart test test/h2_l1_integration_test.dart --reporter=json' \
        _ "$repo_root"
    python3 - "$log_file" "$report" <<'PY'
import json
import sys

events = [json.loads(line) for line in open(sys.argv[1], encoding="utf-8") if line.strip()]
started = {
    event["test"]["id"]: event["test"]["name"]
    for event in events
    if event.get("type") == "testStart" and "H2 supports Dart L1" in event.get("test", {}).get("name", "")
}
completed = {
    event.get("testID"): event
    for event in events
    if event.get("type") == "testDone"
}
if len(started) != 1:
    raise SystemExit("Dart H2 L1 integration test did not start exactly once")
result = completed.get(next(iter(started)))
if result is None or result.get("result") != "success" or result.get("skipped"):
    raise SystemExit(f"Dart H2 L1 integration test did not pass: {result}")
if not any(event.get("type") == "done" and event.get("success") for event in events):
    raise SystemExit("Dart test runner did not report successful completion")
with open(sys.argv[2], "w", encoding="utf-8") as report:
    json.dump(result, report)
PY
}

run_dotnet() {
    local log_file="$work_dir/$current_target-dotnet-tests.log"
    run_timed ".NET H2 L1 CRUD integration test" "$log_file" bash -c \
        'cd "$1/ojp-client-dotnet-ado-net" && OJP_TEST_H2=true OJP_TEST_H2_ADDR=localhost:1059 dotnet test tests/Ojp.Client.IntegrationTests/Ojp.Client.IntegrationTests.csproj --filter FullyQualifiedName~ShouldSupportL1CrudAndSessionLifecycleAgainstH2 --logger "console;verbosity=normal"' \
        _ "$repo_root"
    grep -Eq 'Passed: 1, Skipped: 0, Total: 1' "$log_file"
}

run_clients() {
    case "$clients" in
        jdbc) run_jdbc ;;
        node) run_node ;;
        odbc) run_odbc ;;
        all)
            run_jdbc
            run_odbc
            run_node
            run_go
            run_python
            run_php
            run_ruby
            run_dart
            run_dotnet
            ;;
    esac
}

run_target() {
    local kind=$1 label=$2 image=${3:-}
    if [[ "$kind" == jar ]]; then
        start_jar_target
    else
        start_image_target "$label" "$image"
    fi
    run_clients
    if [[ -n "$server_pid" ]]; then
        kill -TERM "$server_pid"
        wait "$server_pid" || true
        server_pid=
    fi
    if [[ -n "$container_name" ]]; then
        docker logs "$container_name" >"$work_dir/$current_target-server.log" 2>&1 || true
        actual_owner=$(docker inspect --format '{{ index .Config.Labels "com.openjproxy.release-h2-gate" }}' "$container_name" 2>/dev/null || true)
        if [[ "$actual_owner" != "$container_owner" ]]; then
            echo "::error::Refusing to remove container $container_name because its ownership label does not match." >&2
            return 1
        fi
        docker rm -f "$container_name" >/dev/null
        container_name=
        container_owner=
    fi
    echo "Passed selected H2 L1 client suite against $current_target."
}

run_target jar server-jar
run_target image standard-image "$standard_image"
run_target image full-image "$full_image"
run_target image slim-image "$slim_image"
