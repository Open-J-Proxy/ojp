// Verifies PostgreSQL failover, pool-exhaustion handling, and server recovery through ODBC.
#include "connection_suite.h"

#include <sql.h>
#include <sqlext.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cctype>
#include <csignal>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <iterator>
#include <random>
#include <sstream>
#include <stdexcept>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include <sys/types.h>
#include <unistd.h>

namespace {

using ojp::test::DatabaseConfig;

std::string brace_value(const std::string& value) {
    std::string escaped;
    for (const char character : value) {
        escaped.push_back(character);
        if (character == '}') {
            escaped.push_back('}');
        }
    }
    return "{" + escaped + "}";
}

void require_success(SQLRETURN result, const std::string& operation,
                     SQLSMALLINT handle_type = SQL_HANDLE_ENV,
                     SQLHANDLE handle = SQL_NULL_HANDLE) {
    if (SQL_SUCCEEDED(result)) {
        return;
    }
    std::ostringstream message;
    message << operation << " failed";
    if (handle != SQL_NULL_HANDLE) {
        SQLCHAR state[6] = {};
        SQLCHAR detail[1024] = {};
        SQLINTEGER native_error = 0;
        SQLSMALLINT detail_length = 0;
        if (SQLGetDiagRec(handle_type, handle, 1, state, &native_error, detail,
                          sizeof(detail), &detail_length) == SQL_SUCCESS) {
            message << " [" << state << ", " << native_error << "] "
                    << reinterpret_cast<const char*>(detail);
        }
    }
    throw std::runtime_error(message.str());
}

std::string environment_value(const char* name) {
    const char* value = std::getenv(name);
    return value == nullptr ? std::string{} : std::string(value);
}

bool enabled(std::string value) {
    std::transform(value.begin(), value.end(), value.begin(),
                   [](unsigned char character) {
                       return static_cast<char>(std::tolower(character));
                   });
    return value == "true" || value == "1" || value == "yes";
}

std::vector<std::string> split_endpoints(const std::string& value) {
    std::vector<std::string> endpoints;
    std::size_t start = 0;
    while (start <= value.size()) {
        const auto separator = value.find(',', start);
        std::string endpoint = value.substr(
            start, separator == std::string::npos ? separator : separator - start);
        const auto first = endpoint.find_first_not_of(" \t\r\n");
        const auto last = endpoint.find_last_not_of(" \t\r\n");
        endpoint = first == std::string::npos ? "" : endpoint.substr(first, last - first + 1);
        if (endpoint.empty() ||
            std::find(endpoints.begin(), endpoints.end(), endpoint) != endpoints.end()) {
            throw std::runtime_error(
                "PostgreSQL L8 endpoint list contains an empty or duplicate endpoint");
        }
        endpoints.push_back(std::move(endpoint));
        if (separator == std::string::npos) {
            break;
        }
        start = separator + 1;
    }
    if (endpoints.size() < 2) {
        throw std::runtime_error(
            "OJP_TEST_POSTGRESQL_L8_ADDRS must contain at least two OJP servers");
    }
    return endpoints;
}

long read_process_id(const std::string& path) {
    std::ifstream input(path);
    long process_id = 0;
    if (!(input >> process_id) || process_id <= 0) {
        return 0;
    }
    return process_id;
}

std::string random_suffix() {
    std::random_device random;
    std::ostringstream suffix;
    suffix << std::hex;
    for (int index = 0; index < 6; ++index) {
        suffix << static_cast<unsigned int>(random() & 0xff);
    }
    return suffix.str();
}

SQLCHAR* sql_text(const std::string& sql) {
    return reinterpret_cast<SQLCHAR*>(const_cast<char*>(sql.c_str()));
}

void expect(bool condition, const std::string& message) {
    if (!condition) {
        throw std::runtime_error(message);
    }
}

void execute_direct(SQLHSTMT statement, const std::string& sql) {
    require_success(SQLExecDirect(statement, sql_text(sql), SQL_NTS),
                    "SQLExecDirect", SQL_HANDLE_STMT, statement);
}

SQLHDBC open_connection(SQLHENV environment, const DatabaseConfig& config,
                        const std::string& endpoints, bool load_aware = false,
                        int retry_attempts = 3) {
    SQLHDBC connection = SQL_NULL_HDBC;
    require_success(SQLAllocHandle(SQL_HANDLE_DBC, environment,
                                   reinterpret_cast<SQLHANDLE*>(&connection)),
                    "SQLAllocHandle(connection)", SQL_HANDLE_ENV, environment);
    const std::string connection_string =
        "DRIVER={OJP};SERVER=" + brace_value(endpoints) +
        ";DATABASE=" + brace_value(config.url) +
        ";UID=" + brace_value(config.user) +
        ";PWD=" + brace_value(config.password) +
        ";OJP.LOADAWARE.SELECTION.ENABLED=" + std::string(load_aware ? "true" : "false") +
        ";OJP.MULTINODE.RETRY.ATTEMPTS=" + std::to_string(retry_attempts) +
        ";OJP.MULTINODE.RETRY.DELAY=25;";
    require_success(SQLDriverConnect(connection, nullptr, sql_text(connection_string), SQL_NTS,
                                     nullptr, 0, nullptr, SQL_DRIVER_NOPROMPT),
                    "SQLDriverConnect", SQL_HANDLE_DBC, connection);
    return connection;
}

std::string read_label(SQLHSTMT statement, const std::string& table, int id) {
    execute_direct(statement, "SELECT label FROM " + table + " WHERE id = " +
                                  std::to_string(id));
    require_success(SQLFetch(statement), "SQLFetch(label)", SQL_HANDLE_STMT, statement);
    SQLCHAR label[128] = {};
    SQLLEN label_length = 0;
    require_success(SQLGetData(statement, 1, SQL_C_CHAR, label, sizeof(label), &label_length),
                    "SQLGetData(label)", SQL_HANDLE_STMT, statement);
    expect(label_length >= 0 && label_length < static_cast<SQLLEN>(sizeof(label)),
           "PostgreSQL L8 label was NULL or truncated");
    const std::string value(reinterpret_cast<const char*>(label));
    expect(SQLFetch(statement) == SQL_NO_DATA,
           "PostgreSQL L8 lookup returned more than one row");
    require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(close)",
                    SQL_HANDLE_STMT, statement);
    return value;
}

void verify_label(SQLHSTMT statement, const std::string& table, int id,
                  const std::string& expected) {
    expect(read_label(statement, table, id) == expected,
           "PostgreSQL L8 lookup returned an unexpected value");
}

std::string blocking_query(const std::string& database,
                           const std::string& oracle_sleep_function) {
    if (database == "Oracle") {
        return "SELECT " + oracle_sleep_function + "(2) FROM DUAL";
    }
    if (database == "DB2") {
        return "WITH digits(n) AS (VALUES 0 UNION ALL SELECT n + 1 FROM digits WHERE n < 9) "
            "SELECT SUM(d1.n) FROM digits d1 CROSS JOIN digits d2 "
            "CROSS JOIN digits d3 CROSS JOIN digits d4 CROSS JOIN digits d5 "
            "CROSS JOIN digits d6 CROSS JOIN digits d7";
    }
    if (database == "PostgreSQL") {
        return "SELECT 1 FROM pg_sleep(5)";
    }
    return "SELECT SUM(value) FROM generate_series(1, 10000000) AS series(value)";
}

void require_pool_exhaustion_not_retried(SQLHENV environment, const DatabaseConfig& config,
                                         const std::string& endpoint,
                                         const std::string& alternate_endpoint,
                                         const std::string& database) {
    SQLHDBC busy_connection = SQL_NULL_HDBC;
    SQLHDBC overloaded_connection = SQL_NULL_HDBC;
    std::vector<SQLHDBC> alternate_connections;
    SQLHSTMT busy_statement = SQL_NULL_HSTMT;
    SQLHSTMT overloaded_statement = SQL_NULL_HSTMT;
    const std::string oracle_sleep_function = database == "Oracle"
        ? "OJP_CPP_L8_SLEEP_" + random_suffix() : std::string{};
    bool oracle_sleep_function_created = false;
    std::atomic<bool> query_started{false};
    SQLRETURN long_query_result = SQL_ERROR;
    std::chrono::milliseconds long_query_duration{0};
    std::thread long_query_thread;
    try {
        // Make load-aware routing prefer the busy endpoint, not a round-robin
        // position changed by previous records or restart readiness probes.
        for (int index = 0; index < 3; ++index) {
            alternate_connections.push_back(open_connection(environment, config, alternate_endpoint));
        }
        busy_connection = open_connection(environment, config, endpoint);
        overloaded_connection = open_connection(
            environment, config, endpoint + "," + alternate_endpoint, true, 0);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, busy_connection,
                                       reinterpret_cast<SQLHANDLE*>(&busy_statement)),
                        "SQLAllocHandle(busy statement)", SQL_HANDLE_DBC, busy_connection);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, overloaded_connection,
                                       reinterpret_cast<SQLHANDLE*>(&overloaded_statement)),
                        "SQLAllocHandle(overloaded statement)", SQL_HANDLE_DBC,
                        overloaded_connection);

        if (database == "Oracle") {
            execute_direct(
                busy_statement,
                "CREATE FUNCTION " + oracle_sleep_function +
                    "(seconds IN NUMBER) RETURN NUMBER IS "
                    "BEGIN DBMS_LOCK.SLEEP(seconds); RETURN 42; END;");
            oracle_sleep_function_created = true;
            require_success(SQLFreeStmt(busy_statement, SQL_CLOSE),
                            "SQLFreeStmt(close Oracle function creation)",
                            SQL_HANDLE_STMT, busy_statement);
        }

        const std::string long_query = blocking_query(database, oracle_sleep_function);
        long_query_thread = std::thread([&] {
            const auto start = std::chrono::steady_clock::now();
            query_started.store(true);
            long_query_result = SQLExecDirect(busy_statement, sql_text(long_query), SQL_NTS);
            long_query_duration = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now() - start);
        });
        while (!query_started.load()) {
            std::this_thread::yield();
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(250));

        const std::string short_query = ojp::test::scalar_query(config);
        const SQLRETURN overloaded_result =
            SQLExecDirect(overloaded_statement, sql_text(short_query), SQL_NTS);
        SQLCHAR sql_state[6] = {};
        SQLCHAR detail[1024] = {};
        SQLINTEGER native_error = 0;
        SQLSMALLINT detail_length = 0;
        std::string error_detail;
        if (!SQL_SUCCEEDED(overloaded_result) &&
            SQLGetDiagRec(SQL_HANDLE_STMT, overloaded_statement, 1, sql_state, &native_error,
                          detail, sizeof(detail), &detail_length) == SQL_SUCCESS) {
            error_detail = reinterpret_cast<const char*>(detail);
        }
        long_query_thread.join();
        if (oracle_sleep_function_created) {
            require_success(SQLFreeStmt(busy_statement, SQL_CLOSE),
                            "SQLFreeStmt(close Oracle sleep query)",
                            SQL_HANDLE_STMT, busy_statement);
            execute_direct(busy_statement, "DROP FUNCTION " + oracle_sleep_function);
            oracle_sleep_function_created = false;
        }
        if (SQL_SUCCEEDED(overloaded_result) ||
            error_detail.find("Server overloaded") == std::string::npos ||
            !SQL_SUCCEEDED(long_query_result)) {
            std::cerr << database << " L8 overload check: short query succeeded="
                      << SQL_SUCCEEDED(overloaded_result)
                      << ", expected overload reported="
                      << (error_detail.find("Server overloaded") != std::string::npos)
                      << ", long query succeeded=" << SQL_SUCCEEDED(long_query_result)
                      << ", long query duration=" << long_query_duration.count() << "ms\n";
        }
        expect(!SQL_SUCCEEDED(overloaded_result) &&
                   error_detail.find("Server overloaded") != std::string::npos &&
                   SQL_SUCCEEDED(long_query_result),
               "PostgreSQL L8 pool exhaustion must be surfaced without retrying the request");

        require_success(SQLFreeHandle(SQL_HANDLE_STMT, overloaded_statement),
                        "SQLFreeHandle(overloaded statement)", SQL_HANDLE_DBC,
                        overloaded_connection);
        overloaded_statement = SQL_NULL_HSTMT;
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, busy_statement),
                        "SQLFreeHandle(busy statement)", SQL_HANDLE_DBC, busy_connection);
        busy_statement = SQL_NULL_HSTMT;
        require_success(SQLDisconnect(overloaded_connection), "SQLDisconnect(overloaded)",
                        SQL_HANDLE_DBC, overloaded_connection);
        require_success(SQLFreeHandle(SQL_HANDLE_DBC, overloaded_connection),
                        "SQLFreeHandle(overloaded connection)", SQL_HANDLE_ENV, environment);
        overloaded_connection = SQL_NULL_HDBC;
        require_success(SQLDisconnect(busy_connection), "SQLDisconnect(busy)",
                        SQL_HANDLE_DBC, busy_connection);
        require_success(SQLFreeHandle(SQL_HANDLE_DBC, busy_connection),
                        "SQLFreeHandle(busy connection)", SQL_HANDLE_ENV, environment);
        busy_connection = SQL_NULL_HDBC;
        for (auto& alternate : alternate_connections) {
            require_success(SQLDisconnect(alternate), "SQLDisconnect(alternate)",
                            SQL_HANDLE_DBC, alternate);
            require_success(SQLFreeHandle(SQL_HANDLE_DBC, alternate),
                            "SQLFreeHandle(alternate)", SQL_HANDLE_ENV, environment);
            alternate = SQL_NULL_HDBC;
        }
    } catch (...) {
        if (long_query_thread.joinable()) {
            long_query_thread.join();
        }
        if (oracle_sleep_function_created && busy_statement != SQL_NULL_HSTMT) {
            SQLFreeStmt(busy_statement, SQL_CLOSE);
            const std::string drop_function = "DROP FUNCTION " + oracle_sleep_function;
            SQLExecDirect(busy_statement, sql_text(drop_function), SQL_NTS);
        }
        if (busy_statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, busy_statement);
        }
        if (overloaded_statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, overloaded_statement);
        }
        if (overloaded_connection != SQL_NULL_HDBC) {
            SQLDisconnect(overloaded_connection);
            SQLFreeHandle(SQL_HANDLE_DBC, overloaded_connection);
        }
        if (busy_connection != SQL_NULL_HDBC) {
            SQLDisconnect(busy_connection);
            SQLFreeHandle(SQL_HANDLE_DBC, busy_connection);
        }
        for (const auto alternate : alternate_connections) {
            if (alternate != SQL_NULL_HDBC) {
                SQLDisconnect(alternate);
                SQLFreeHandle(SQL_HANDLE_DBC, alternate);
            }
        }
        throw;
    }
}

long stop_server(const std::string& pid_file, const std::string& endpoint) {
    const long process_id = read_process_id(pid_file);
    std::ifstream command_line_file(
        "/proc/" + std::to_string(process_id) + "/cmdline", std::ios::binary);
    const std::string command_line{
        std::istreambuf_iterator<char>(command_line_file), std::istreambuf_iterator<char>()};
    const auto port_separator = endpoint.rfind(':');
    const std::string server_port = port_separator == std::string::npos
        ? std::string{} : endpoint.substr(port_separator + 1);
    if (process_id <= 0 || server_port.empty() ||
        command_line.find("ojp-server-") == std::string::npos ||
        command_line.find("-Dojp.server.port=" + server_port) == std::string::npos ||
        ::kill(static_cast<pid_t>(process_id), SIGKILL) != 0) {
        throw std::runtime_error(
            "cannot stop the first PostgreSQL L8 OJP server using its PID file");
    }
    return process_id;
}

int run_connection(const DatabaseConfig& config,
                   const std::vector<std::string>& endpoints,
                   const std::string& pid_file, const std::string& database) {
    const std::string table = "ojp_cpp_pg_l8_" + random_suffix();
    SQLHENV environment = SQL_NULL_HENV;
    SQLHDBC first_connection = SQL_NULL_HDBC;
    SQLHDBC recovered_connection = SQL_NULL_HDBC;
    SQLHDBC redistributed_connection = SQL_NULL_HDBC;
    SQLHSTMT first_statement = SQL_NULL_HSTMT;
    SQLHSTMT recovered_statement = SQL_NULL_HSTMT;
    SQLHSTMT redistributed_statement = SQL_NULL_HSTMT;
    bool table_created = false;
    std::string stage = "configure ODBC environment";
    try {
        require_success(SQLSetEnvAttr(SQL_NULL_HENV, SQL_ATTR_CONNECTION_POOLING,
                                      reinterpret_cast<SQLPOINTER>(SQL_CP_OFF), 0),
                        "SQLSetEnvAttr(pooling off)");
        require_success(SQLAllocHandle(SQL_HANDLE_ENV, SQL_NULL_HANDLE,
                                       reinterpret_cast<SQLHANDLE*>(&environment)),
                        "SQLAllocHandle(environment)");
        require_success(SQLSetEnvAttr(environment, SQL_ATTR_ODBC_VERSION,
                                      reinterpret_cast<SQLPOINTER>(SQL_OV_ODBC3), SQL_IS_INTEGER),
                        "SQLSetEnvAttr", SQL_HANDLE_ENV, environment);

        stage = "open initial multinode connection";
        first_connection = open_connection(environment, config, endpoints[0] + "," + endpoints[1]);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, first_connection,
                                       reinterpret_cast<SQLHANDLE*>(&first_statement)),
                        "SQLAllocHandle(statement)", SQL_HANDLE_DBC, first_connection);
        stage = "create failover table";
        execute_direct(first_statement, "CREATE TABLE " + table +
                                       " (id INT NOT NULL PRIMARY KEY, label VARCHAR(100) NOT NULL)");
        table_created = true;
        stage = "insert initial failover row";
        execute_direct(first_statement, "INSERT INTO " + table +
                                       " VALUES (1, 'before-failover')");
        stage = "verify pool exhaustion is not retried";
        require_pool_exhaustion_not_retried(environment, config, endpoints[0], endpoints[1],
                                            database);

        stage = "stop first OJP server";
        const long stopped_process_id = stop_server(pid_file, endpoints[0]);
        stage = "execute query after failover";
        execute_direct(first_statement, "UPDATE " + table +
                                        " SET label = 'after-failover' WHERE id = 1");
        stage = "verify existing session after failover";
        verify_label(first_statement, table, 1, "after-failover");

        const std::string duplicate_insert =
            "INSERT INTO " + table + " VALUES (1, 'duplicate')";
        stage = "verify SQL error is not reported as transport failure";
        expect(!SQL_SUCCEEDED(SQLExecDirect(first_statement, sql_text(duplicate_insert), SQL_NTS)),
               "PostgreSQL L8 duplicate-key error unexpectedly succeeded");
        SQLCHAR sql_state[6] = {};
        SQLCHAR detail[1024] = {};
        SQLINTEGER native_error = 0;
        SQLSMALLINT detail_length = 0;
        expect(SQLGetDiagRec(SQL_HANDLE_STMT, first_statement, 1, sql_state, &native_error,
                             detail, sizeof(detail), &detail_length) == SQL_SUCCESS &&
                   std::string(reinterpret_cast<const char*>(sql_state)) != "08S01",
               "PostgreSQL SQL errors must not be reported as transport failures");
        verify_label(first_statement, table, 1, "after-failover");

        stage = "wait for first OJP server restart";
        ojp::test::wait_for_restart(pid_file, stopped_process_id,
            "DRIVER={OJP};SERVER=" + brace_value(endpoints[0]) +
            ";DATABASE=" + brace_value(config.url) + ";UID=" + brace_value(config.user) +
            ";PWD=" + brace_value(config.password) + ";", ojp::test::scalar_query(config));
        stage = "open connection to recovered OJP server";
        recovered_connection = open_connection(environment, config, endpoints[0]);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, recovered_connection,
                                       reinterpret_cast<SQLHANDLE*>(&recovered_statement)),
                        "SQLAllocHandle(recovered statement)", SQL_HANDLE_DBC,
                        recovered_connection);
        stage = "verify recovered OJP server data";
        verify_label(recovered_statement, table, 1, "after-failover");
        execute_direct(recovered_statement, "INSERT INTO " + table +
                                            " VALUES (2, 'recovered-node reuse')");

        stage = "open load-aware multinode connection";
        redistributed_connection = open_connection(
            environment, config, endpoints[0] + "," + endpoints[1], true);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, redistributed_connection,
                                       reinterpret_cast<SQLHANDLE*>(&redistributed_statement)),
                        "SQLAllocHandle(redistributed statement)", SQL_HANDLE_DBC,
                        redistributed_connection);
        stage = "verify load-aware connection sees recovered data";
        verify_label(redistributed_statement, table, 2, "recovered-node reuse");
        execute_direct(redistributed_statement, "UPDATE " + table +
                                                " SET label = 'cluster reuse' WHERE id = 2");
        stage = "verify update through load-aware connection";
        verify_label(recovered_statement, table, 2, "cluster reuse");

        stage = "drop failover table";
        execute_direct(first_statement, "DROP TABLE " + table);
        table_created = false;
        stage = "free ODBC handles";
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, redistributed_statement),
                        "SQLFreeHandle(redistributed statement)", SQL_HANDLE_DBC,
                        redistributed_connection);
        redistributed_statement = SQL_NULL_HSTMT;
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, recovered_statement),
                        "SQLFreeHandle(recovered statement)", SQL_HANDLE_DBC,
                        recovered_connection);
        recovered_statement = SQL_NULL_HSTMT;
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, first_statement),
                        "SQLFreeHandle(statement)", SQL_HANDLE_DBC, first_connection);
        first_statement = SQL_NULL_HSTMT;
        require_success(SQLDisconnect(redistributed_connection),
                        "SQLDisconnect(redistributed)", SQL_HANDLE_DBC,
                        redistributed_connection);
        require_success(SQLFreeHandle(SQL_HANDLE_DBC, redistributed_connection),
                        "SQLFreeHandle(redistributed connection)", SQL_HANDLE_ENV, environment);
        redistributed_connection = SQL_NULL_HDBC;
        require_success(SQLDisconnect(recovered_connection), "SQLDisconnect(recovered)",
                        SQL_HANDLE_DBC, recovered_connection);
        require_success(SQLFreeHandle(SQL_HANDLE_DBC, recovered_connection),
                        "SQLFreeHandle(recovered connection)", SQL_HANDLE_ENV, environment);
        recovered_connection = SQL_NULL_HDBC;
        require_success(SQLDisconnect(first_connection), "SQLDisconnect(first)",
                        SQL_HANDLE_DBC, first_connection);
        require_success(SQLFreeHandle(SQL_HANDLE_DBC, first_connection),
                        "SQLFreeHandle(first connection)", SQL_HANDLE_ENV, environment);
        first_connection = SQL_NULL_HDBC;
        require_success(SQLFreeHandle(SQL_HANDLE_ENV, environment),
                        "SQLFreeHandle(environment)");
        environment = SQL_NULL_HENV;
    } catch (...) {
        std::cerr << "PostgreSQL L8 failed during stage: " << stage << '\n' << std::flush;
        if (table_created && first_statement != SQL_NULL_HSTMT) {
            const std::string drop = "DROP TABLE IF EXISTS " + table;
            SQLExecDirect(first_statement, sql_text(drop), SQL_NTS);
        }
        if (redistributed_statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, redistributed_statement);
        }
        if (recovered_statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, recovered_statement);
        }
        if (first_statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, first_statement);
        }
        if (redistributed_connection != SQL_NULL_HDBC) {
            SQLDisconnect(redistributed_connection);
            SQLFreeHandle(SQL_HANDLE_DBC, redistributed_connection);
        }
        if (recovered_connection != SQL_NULL_HDBC) {
            SQLDisconnect(recovered_connection);
            SQLFreeHandle(SQL_HANDLE_DBC, recovered_connection);
        }
        if (first_connection != SQL_NULL_HDBC) {
            SQLDisconnect(first_connection);
            SQLFreeHandle(SQL_HANDLE_DBC, first_connection);
        }
        if (environment != SQL_NULL_HENV) {
            SQLFreeHandle(SQL_HANDLE_ENV, environment);
        }
        throw;
    }
    std::cout << "C++ ODBC PostgreSQL L8 failover and recovery integration test passed\n";
    return 0;
}

int run_integration_test(int argc, char** argv) {
    if (argc != 4 && argc != 5 && argc != 6) {
        throw std::runtime_error(
            "expected L8 CSV path, enable variable, endpoint variable, and optional PID-file variable");
    }
    const std::string enable_variable = argv[2];
    if (!enabled(environment_value(enable_variable.c_str()))) {
        std::cout << "Skipped: set " << enable_variable
                  << "=true to run the PostgreSQL L8 suite\n";
        return 77;
    }
    const std::vector<std::string> endpoints = split_endpoints(environment_value(argv[3]));
    const std::string pid_file_variable = argc >= 5
        ? argv[4] : "OJP_TEST_POSTGRESQL_L8_FIRST_SERVER_PID_FILE";
    const std::string pid_file = environment_value(pid_file_variable.c_str());
    if (pid_file.empty()) {
        throw std::runtime_error(
            pid_file_variable + " is required when L8 is enabled");
    }
    const std::string database = argc == 6 ? argv[5] : "PostgreSQL";
    return ojp::test::run_connections(argv[1], [&](const DatabaseConfig& config) {
        return run_connection(config, endpoints, pid_file, database);
    });
}

}  // namespace

int main(int argc, char** argv) {
    try {
        return run_integration_test(argc, argv);
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
