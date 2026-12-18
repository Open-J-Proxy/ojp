#!/usr/bin/env bash
set -euo pipefail

database=${1:?Missing database selection}
googleapis=${2:?Missing Google APIs proto directory}
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"

case "$database" in
    all) databases=(h2 postgresql mariadb sqlserver oracle db2 cockroachdb) ;;
    h2|postgresql|mariadb|sqlserver|oracle|db2|cockroachdb) databases=("$database") ;;
    mysql) databases=(mariadb) ;;
    *) echo "Unsupported ODBC database: $database" >&2; exit 2 ;;
esac

results="$root/ojp-odbc-integration/target/odbc-results"
libs="$root/ojp-odbc-integration/target/ojp-libs/$database"
mkdir -p "$results"
for db in "${databases[@]}"; do
    rm -f "$results/$db-l1-l7.xml" "$results/$db-l8.xml" "$results/$db-l9-l10.xml" \
        "$results/$db-server-1.log" "$results/$db-server-2.log"
done
jar=$(find "$root/ojp-server/target" -maxdepth 1 -name 'ojp-server-*.jar' \
    ! -name '*-sources.jar' ! -name '*-javadoc.jar' -print -quit)
if [[ -z "$jar" || ! -d "$libs" ]]; then
    echo "Missing OJP server JAR or selected JDBC drivers" >&2
    exit 1
fi

pyodbc=OFF
case "$database" in all|h2|postgresql|mariadb|mysql|sqlserver) pyodbc=ON ;; esac
cmake -S ojp-client-cpp-odbc -B ojp-client-cpp-odbc/build \
    "-DGOOGLEAPIS_PROTO_DIR=$googleapis" -DCMAKE_BUILD_TYPE=Release \
    "-DOJP_ODBC_TEST_PYODBC=$pyodbc"
cmake --build ojp-client-cpp-odbc/build --parallel "${OJP_ODBC_BUILD_JOBS:-2}"

run_database() (
    set -euo pipefail
    local db=$1 backend flag first_pattern first_count last_pattern last_count
    local work server1= watchdog= old_pid child container name
    local -a containers=() tls_args=()
    work=$(mktemp -d "${TMPDIR:-/tmp}/ojp-odbc.XXXXXXXX")

    cleanup() {
        local status=$? cleanup_failed=0
        trap - EXIT INT TERM
        if [[ -n "$watchdog" ]]; then
            kill "$watchdog" 2>/dev/null || true
            wait "$watchdog" 2>/dev/null || true
        fi
        if [[ -n "$server1" ]]; then
            kill "$server1" 2>/dev/null || true
            wait "$server1" 2>/dev/null || true
        fi
        for container in "${containers[@]}"; do
            if ! docker rm -f "$container" >/dev/null; then
                echo "Failed to remove test container $container" >&2
                cleanup_failed=1
            fi
        done
        rm -r "$work" || cleanup_failed=1
        if (( status == 0 && cleanup_failed != 0 )); then status=1; fi
        exit "$status"
    }
    trap cleanup EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM

    start_container() {
        local id
        id=$(docker create "$@")
        containers+=("$id")
        docker start "$id" >/dev/null
    }

    if [[ "$db" != h2 ]]; then
        docker info >/dev/null
        bash scripts/generate-jdbc-mtls-test-certificates.sh "$work/certs"
        tls_args=(-Dojp.server.tls.enabled=true
            "-Dojp.server.tls.keystore.path=$work/certs/server-keystore.p12"
            -Dojp.server.tls.keystore.password=ojp-test-only
            -Dojp.server.tls.keystore.type=PKCS12
            "-Dojp.server.tls.truststore.path=$work/certs/server-truststore.p12"
            -Dojp.server.tls.truststore.password=ojp-test-only
            -Dojp.server.tls.truststore.type=PKCS12
            -Dojp.server.tls.clientAuthRequired=true)
        export OJP_CLIENT_TLS_ENABLED=true
        export OJP_CLIENT_TLS_ROOTCERT="$work/certs/server-cert.pem"
        export OJP_CLIENT_TLS_CERT="$work/certs/client-cert.pem"
        export OJP_CLIENT_TLS_KEY="$work/certs/client-key.pem"
        export OJP_TEST_TLS_UNTRUSTED_CERT="$work/certs/untrusted-client-cert.pem"
        export OJP_TEST_TLS_UNTRUSTED_KEY="$work/certs/untrusted-client-key.pem"
    fi

    name="ojp-odbc-$db-$$-$RANDOM"
    case "$db" in
        h2)
            backend=H2; flag=H2
            first_pattern='^OjpOdbc(Parameters|Tls|Cancel|Batch|SqlRouting|ProcedureMetadata|TablesMetadata|DriverApi|Autocommit|H2L[1-7]Integration|H2(Pyodbc)?Autocommit(Single|Multinode)Integration)$'
            first_count=20; last_pattern='^OjpOdbcH2L9Integration$'; last_count=1 ;;
        postgresql)
            backend=PostgreSql; flag=POSTGRESQL
            first_pattern='^OjpOdbcPostgreSql(L[1-7]|(Pyodbc)?Autocommit(Single|Multinode))Integration$'
            first_count=11; last_pattern='^OjpOdbcPostgreSqlL(9|10)Integration$'; last_count=2
            start_container --name "$name" -p 5432:5432 -e POSTGRES_USER=testuser \
                -e POSTGRES_PASSWORD=testpassword -e POSTGRES_DB=defaultdb \
                postgres:17 -c max_prepared_transactions=100
            timeout 90 bash -c 'until docker exec "$1" pg_isready -U testuser -d defaultdb >/dev/null 2>&1; do sleep 2; done' _ "$name" ;;
        mariadb)
            backend=MariaDB; flag=MARIADB
            first_pattern='^OjpOdbcMariaDB(L[1-7]|(Pyodbc)?Autocommit(Single|Multinode))Integration$'
            first_count=11; last_pattern='^OjpOdbcMariaDBL(9|10)Integration$'; last_count=2
            start_container --name "$name-mariadb" -p 3307:3306 \
                -e MYSQL_DATABASE=defaultdb -e MYSQL_USER=testuser \
                -e MYSQL_PASSWORD=testpassword -e MYSQL_ROOT_PASSWORD=rootpassword mariadb:10.11
            start_container --name "$name-mysql" -p 3306:3306 \
                -e MYSQL_DATABASE=defaultdb -e MYSQL_USER=testuser \
                -e MYSQL_PASSWORD=testpassword -e MYSQL_ROOT_PASSWORD=rootpassword mysql:8.4
            for container in "${containers[@]}"; do
                timeout 180 bash -c 'until docker exec "$1" mysqladmin ping -h 127.0.0.1 -u root -prootpassword >/dev/null 2>&1; do sleep 2; done' _ "$container"
            done
            if ! timeout 90 bash -c 'until docker exec "$1" mysql -h 127.0.0.1 -uroot -prootpassword -e "GRANT XA_RECOVER_ADMIN ON *.* TO '\''testuser'\''@'\''%'\'';" >/dev/null 2>&1; do sleep 1; done' _ "$name-mysql"; then
                echo "Timed out granting MySQL XA recovery permission" >&2
                exit 1
            fi ;;
        sqlserver)
            backend=SqlServer; flag=SQLSERVER
            first_pattern='^OjpOdbcSqlServer(L[1-7]|DataTypes|(Pyodbc)?Autocommit(Single|Multinode))Integration$'
            first_count=12; last_pattern='^OjpOdbcSqlServerL(9|10)Integration$'; last_count=2
            start_container --name "$name" -p 1433:1433 -e ACCEPT_EULA=Y \
                -e 'MSSQL_SA_PASSWORD=TestPassword123!' mcr.microsoft.com/mssql/server:2022-latest
            timeout 180 bash -c 'until docker exec "$1" /opt/mssql-tools18/bin/sqlcmd -S localhost -U sa -P "TestPassword123!" -C -b -Q "SELECT 1" >/dev/null 2>&1; do sleep 2; done' _ "$name"
            sqlcmd() { docker exec "$name" /opt/mssql-tools18/bin/sqlcmd -S localhost -U sa -P 'TestPassword123!' -C -b "$@"; }
            sqlcmd -Q "IF DB_ID('defaultdb') IS NULL CREATE DATABASE defaultdb;"
            sqlcmd -Q "ALTER DATABASE defaultdb SET READ_COMMITTED_SNAPSHOT ON;"
            sqlcmd -Q "IF NOT EXISTS (SELECT * FROM sys.sql_logins WHERE name = 'testuser') CREATE LOGIN testuser WITH PASSWORD = 'TestPassword123!';"
            sqlcmd -d defaultdb -Q "IF NOT EXISTS (SELECT * FROM sys.database_principals WHERE name = 'testuser') BEGIN CREATE USER testuser FOR LOGIN testuser; ALTER ROLE db_owner ADD MEMBER testuser; END"
            sqlcmd -d master -Q "EXEC sp_sqljdbc_xa_install;"
            sqlcmd -d master -Q "IF NOT EXISTS (SELECT * FROM sys.database_principals WHERE name = 'testuser') CREATE USER testuser FOR LOGIN testuser; GRANT EXECUTE ON xp_sqljdbc_xa_init TO testuser; GRANT EXECUTE ON xp_sqljdbc_xa_start TO testuser; GRANT EXECUTE ON xp_sqljdbc_xa_end TO testuser; GRANT EXECUTE ON xp_sqljdbc_xa_prepare TO testuser; GRANT EXECUTE ON xp_sqljdbc_xa_commit TO testuser; GRANT EXECUTE ON xp_sqljdbc_xa_rollback TO testuser; GRANT EXECUTE ON xp_sqljdbc_xa_recover TO testuser; GRANT EXECUTE ON xp_sqljdbc_xa_forget TO testuser; IF NOT EXISTS (SELECT * FROM sys.database_principals WHERE name = 'SqlJDBCXAUser' AND type = 'R') CREATE ROLE [SqlJDBCXAUser]; ALTER ROLE [SqlJDBCXAUser] ADD MEMBER testuser;" ;;
        oracle)
            backend=Oracle; flag=ORACLE; first_count=7; last_count=2
            first_pattern='^OjpOdbcOracleL[1-7]Integration$'; last_pattern='^OjpOdbcOracleL(9|10)Integration$'
            start_container --name "$name" -p 1521:1521 -e ORACLE_PASSWORD=testpassword \
                -e APP_USER=testuser -e APP_USER_PASSWORD=testpassword gvenzl/oracle-xe:21-full
            timeout 600 bash -c 'until docker logs "$1" 2>&1 | grep -qF "DATABASE IS READY TO USE!" && docker exec "$1" healthcheck.sh >/dev/null 2>&1; do sleep 5; done' _ "$name"
            docker exec -i "$name" sqlplus -s 'sys/testpassword@localhost/XEPDB1 as sysdba' <<'SQL'
WHENEVER SQLERROR EXIT SQL.SQLCODE
GRANT SELECT ON sys.dba_pending_transactions TO testuser;
GRANT SELECT ON sys.pending_trans$ TO testuser;
GRANT SELECT ON sys.dba_2pc_pending TO testuser;
GRANT SELECT ON sys.dba_2pc_neighbors TO testuser;
GRANT EXECUTE ON sys.dbms_xa TO testuser;
GRANT EXECUTE ON sys.dbms_system TO testuser;
GRANT EXECUTE ON sys.dbms_lock TO testuser;
GRANT FORCE ANY TRANSACTION TO testuser;
EXIT;
SQL
            ;;
        db2)
            backend=DB2; flag=DB2; first_count=7; last_count=2
            first_pattern='^OjpOdbcDB2L[1-7]Integration$'; last_pattern='^OjpOdbcDB2L(9|10)Integration$'
            start_container --name "$name" --privileged -p 50000:50000 \
                -e LICENSE=accept -e DB2INSTANCE=db2inst1 -e DB2INST1_PASSWORD=testpass \
                -e DBNAME=testdb -e AUTOCONFIG=false -e ARCHIVE_LOGS=false ibmcom/db2:11.5.8.0
            timeout 1200 bash -c 'until docker logs "$1" 2>&1 | grep -q "Setup has completed"; do sleep 15; done' _ "$name"
            timeout 300 bash -c 'until docker exec "$1" su - db2inst1 -c "db2 connect to testdb user db2inst1 using testpass" 2>&1 | grep -q "Database Connection Information"; do sleep 5; done' _ "$name"
            docker exec "$name" su - db2inst1 -c \
                "db2 connect to testdb && db2 'CREATE USER TEMPORARY TABLESPACE OJP_USR_TEMP PAGESIZE 4K MANAGED BY AUTOMATIC STORAGE' && db2 terminate" ;;
        cockroachdb)
            backend=CockroachDB; flag=COCKROACHDB; first_count=7; last_count=0
            first_pattern='^OjpOdbcCockroachDBL[1-7]Integration$'; last_pattern=
            start_container --name "$name" -p 26257:26257 -p 8080:8080 \
                cockroachdb/cockroach:v24.3.4 start-single-node --insecure
            timeout 90 bash -c 'until curl -fsS "http://localhost:8080/health?ready=1" >/dev/null; do sleep 2; done' ;;
    esac

    : > "$results/$db-server-2.log"
    java -Duser.timezone=UTC "-Dojp.libs.path=$libs" "${tls_args[@]}" -jar "$jar" \
        > "$results/$db-server-1.log" 2>&1 &
    server1=$!
    echo 0 > "$work/concurrency"
    (
        child=
        trap 'if [[ -n "$child" ]]; then kill "$child" 2>/dev/null || true; wait "$child" 2>/dev/null || true; fi; exit 0' TERM INT
        while true; do
            java -Duser.timezone=UTC "-Dojp.libs.path=$libs" "${tls_args[@]}" \
                -Dojp.server.port=1060 -Dojp.prometheus.port=9160 \
                "-Dojp.server.maxConcurrentRequests=$(cat "$work/concurrency")" \
                -jar "$jar" >> "$results/$db-server-2.log" 2>&1 &
            child=$!
            echo "$child" > "$work/server-2.pid"
            wait "$child" || true
            sleep 1
        done
    ) &
    watchdog=$!
    for index in 1 2; do
        timeout 90 bash -c 'until grep -q "OJP gRPC Server started" "$1" 2>/dev/null; do sleep 1; done' _ "$results/$db-server-$index.log"
    done
    export "OJP_TEST_${flag}=true" "OJP_TEST_${flag}_ADDR=localhost:1059"
    export "OJP_TEST_${flag}_L6=true" "OJP_TEST_${flag}_L6_ADDRS=localhost:1059,localhost:1060"
    export "OJP_TEST_${flag}_L7=true" "OJP_TEST_${flag}_L7_ADDRS=localhost:1059,localhost:1060"
    bash scripts/run-odbc-ci-tests.sh "$first_pattern" "$first_count" "$results/$db-l1-l7.xml"

    restart_second() {
        echo "$1" > "$work/concurrency"
        old_pid=$(cat "$work/server-2.pid")
        kill "$old_pid"
        timeout 90 bash -c 'until [ "$(cat "$1")" != "$2" ] && kill -0 "$(cat "$1")" 2>/dev/null && (echo > /dev/tcp/localhost/1060) 2>/dev/null; do sleep 1; done' _ "$work/server-2.pid" "$old_pid"
    }
    restart_second 1
    export "OJP_TEST_${flag}_L8=true" "OJP_TEST_${flag}_L8_ADDRS=localhost:1060,localhost:1059"
    export "OJP_TEST_${flag}_L8_FIRST_SERVER_PID_FILE=$work/server-2.pid"
    bash scripts/run-odbc-ci-tests.sh "^OjpOdbc${backend}L8Integration$" 1 "$results/$db-l8.xml"
    if (( last_count > 0 )); then
        restart_second 0
        for level in 9 10; do
            export "OJP_TEST_${flag}_L${level}=true"
            export "OJP_TEST_${flag}_L${level}_ADDRS=localhost:1060,localhost:1059"
            export "OJP_TEST_${flag}_L${level}_TARGET_PID_FILE=$work/server-2.pid"
        done
        if [[ "$db" == h2 ]]; then export OJP_TEST_H2_L9_ADDRS=localhost:1059,localhost:1060; fi
        bash scripts/run-odbc-ci-tests.sh "$last_pattern" "$last_count" "$results/$db-l9-l10.xml"
    fi
)

for db in "${databases[@]}"; do
    echo "Running ODBC integration tests: $db"
    run_database "$db"
done
