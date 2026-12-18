// Verifies PostgreSQL XA lifecycle and server-affinity behavior through ODBC.
#include "connection_suite.h"

#include <sql.h>
#include <sqlext.h>

#include "ojp_odbc_xa.h"

#include <algorithm>
#include <cctype>
#include <chrono>
#include <csignal>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fstream>
#include <iostream>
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

struct XaApi {
    decltype(&OjpXAStart) start;
    decltype(&OjpXAEnd) end;
    decltype(&OjpXAPrepare) prepare;
    decltype(&OjpXACommit) commit;
    decltype(&OjpXARollback) rollback;
    decltype(&OjpXARecover) recover;
    decltype(&OjpXAForget) forget;
    decltype(&OjpXASetTransactionTimeout) set_timeout;
    decltype(&OjpXAGetTransactionTimeout) get_timeout;
    decltype(&OjpXAIsSameRM) is_same_rm;
};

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

template <typename Function>
Function load_symbol(void* module, const char* name) {
    auto* symbol = dlsym(module, name);
    if (symbol == nullptr) {
        throw std::runtime_error(std::string("missing OJP XA API symbol: ") + name);
    }
    return reinterpret_cast<Function>(symbol);
}

XaApi load_xa_api(void* module) {
    return {
        load_symbol<decltype(&OjpXAStart)>(module, "OjpXAStart"),
        load_symbol<decltype(&OjpXAEnd)>(module, "OjpXAEnd"),
        load_symbol<decltype(&OjpXAPrepare)>(module, "OjpXAPrepare"),
        load_symbol<decltype(&OjpXACommit)>(module, "OjpXACommit"),
        load_symbol<decltype(&OjpXARollback)>(module, "OjpXARollback"),
        load_symbol<decltype(&OjpXARecover)>(module, "OjpXARecover"),
        load_symbol<decltype(&OjpXAForget)>(module, "OjpXAForget"),
        load_symbol<decltype(&OjpXASetTransactionTimeout)>(module, "OjpXASetTransactionTimeout"),
        load_symbol<decltype(&OjpXAGetTransactionTimeout)>(module, "OjpXAGetTransactionTimeout"),
        load_symbol<decltype(&OjpXAIsSameRM)>(module, "OjpXAIsSameRM")};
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

bool disabled(std::string value) {
    std::transform(value.begin(), value.end(), value.begin(),
                   [](unsigned char character) {
                       return static_cast<char>(std::tolower(character));
                   });
    return value.empty() || value == "false" || value == "0" || value == "no";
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
                "PostgreSQL L9 endpoint list contains an empty or duplicate endpoint");
        }
        endpoints.push_back(std::move(endpoint));
        if (separator == std::string::npos) {
            break;
        }
        start = separator + 1;
    }
    if (endpoints.size() < 2) {
        throw std::runtime_error("OJP_TEST_POSTGRESQL_L9_ADDRS must contain at least two servers");
    }
    return endpoints;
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

SQLHDBC open_connection(SQLHENV environment, const DatabaseConfig& config,
                        const std::string& endpoints, bool xa) {
    SQLHDBC connection = SQL_NULL_HDBC;
    require_success(SQLAllocHandle(SQL_HANDLE_DBC, environment,
                                   reinterpret_cast<SQLHANDLE*>(&connection)),
                    "SQLAllocHandle(connection)", SQL_HANDLE_ENV, environment);
    const std::string connection_string =
        "DRIVER={OJP};SERVER=" + brace_value(endpoints) +
        ";DATABASE=" + brace_value(config.url) +
        ";UID=" + brace_value(config.user) +
        ";PWD=" + brace_value(config.password) +
        ";OJP.LOADAWARE.SELECTION.ENABLED=false;" +
        (xa ? "OJP.XA=TRUE;" : "");
    require_success(SQLDriverConnect(connection, nullptr,
                                     reinterpret_cast<SQLCHAR*>(
                                         const_cast<char*>(connection_string.c_str())),
                                     SQL_NTS, nullptr, 0, nullptr, SQL_DRIVER_NOPROMPT),
                    "SQLDriverConnect", SQL_HANDLE_DBC, connection);
    return connection;
}

SQLCHAR* sql_text(const std::string& sql) {
    return reinterpret_cast<SQLCHAR*>(const_cast<char*>(sql.c_str()));
}

void execute_direct(SQLHSTMT statement, const std::string& sql) {
    require_success(SQLExecDirect(statement, sql_text(sql), SQL_NTS),
                    "SQLExecDirect", SQL_HANDLE_STMT, statement);
}

int row_count(SQLHSTMT statement, const std::string& table, int id) {
    execute_direct(statement, "SELECT COUNT(*) FROM " + table + " WHERE id = " +
                              std::to_string(id));
    require_success(SQLFetch(statement), "SQLFetch(count)", SQL_HANDLE_STMT, statement);
    SQLINTEGER count = -1;
    SQLLEN count_length = 0;
    require_success(SQLGetData(statement, 1, SQL_C_SLONG, &count, sizeof(count), &count_length),
                    "SQLGetData(count)", SQL_HANDLE_STMT, statement);
    require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(count)",
                    SQL_HANDLE_STMT, statement);
    return count;
}

void verify_endpoint_available(SQLHSTMT statement, const DatabaseConfig& config) {
    const std::string query = config.url.rfind("jdbc:oracle:", 0) == 0
        ? "SELECT 1 FROM DUAL"
        : (config.url.rfind("jdbc:db2:", 0) == 0 ? "VALUES 1" : "SELECT 1");
    execute_direct(statement, query);
    require_success(SQLFetch(statement), "SQLFetch(endpoint availability)",
                    SQL_HANDLE_STMT, statement);
    SQLINTEGER value = 0;
    SQLLEN value_length = 0;
    require_success(SQLGetData(statement, 1, SQL_C_SLONG, &value, sizeof(value), &value_length),
                    "SQLGetData(endpoint availability)", SQL_HANDLE_STMT, statement);
    if (value != 1) {
        throw std::runtime_error("the other PostgreSQL OJP endpoint returned an unexpected result");
    }
    require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(endpoint availability)",
                    SQL_HANDLE_STMT, statement);
}

OjpXid xid_for(const std::string& global_id, const std::string& branch_id) {
    if (global_id.size() > OJP_XA_MAX_GTRID_SIZE || branch_id.size() > OJP_XA_MAX_BQUAL_SIZE) {
        throw std::runtime_error("test XID exceeds XA limits");
    }
    OjpXid xid{};
    xid.format_id = 0x4f4a50;
    xid.global_transaction_id_length = static_cast<std::uint32_t>(global_id.size());
    std::copy(global_id.begin(), global_id.end(), xid.global_transaction_id);
    xid.branch_qualifier_length = static_cast<std::uint32_t>(branch_id.size());
    std::copy(branch_id.begin(), branch_id.end(), xid.branch_qualifier);
    return xid;
}

bool same_xid(const OjpXid& left, const OjpXid& right) {
    return left.format_id == right.format_id &&
        left.global_transaction_id_length == right.global_transaction_id_length &&
        left.branch_qualifier_length == right.branch_qualifier_length &&
        std::equal(left.global_transaction_id,
                   left.global_transaction_id + left.global_transaction_id_length,
                   right.global_transaction_id) &&
        std::equal(left.branch_qualifier,
                   left.branch_qualifier + left.branch_qualifier_length,
                   right.branch_qualifier);
}

long read_process_id(const std::string& path) {
    std::ifstream input(path);
    long process_id = 0;
    if (!(input >> process_id) || process_id <= 0) {
        return 0;
    }
    return process_id;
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
        ::kill(static_cast<pid_t>(process_id), SIGTERM) != 0) {
        throw std::runtime_error(
            "cannot stop the first PostgreSQL L9 OJP server using its PID file");
    }
    for (int attempt = 0; attempt < 100; ++attempt) {
        if (::kill(static_cast<pid_t>(process_id), 0) != 0) {
            return process_id;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    throw std::runtime_error("PostgreSQL L9 OJP server did not stop");
}

void close_connection(SQLHDBC* connection) {
    if (*connection != SQL_NULL_HDBC) {
        SQLDisconnect(*connection);
        SQLFreeHandle(SQL_HANDLE_DBC, *connection);
        *connection = SQL_NULL_HDBC;
    }
}

int run_connection(const DatabaseConfig& config,
                   const std::vector<std::string>& endpoints,
                   const std::string& pid_file,
                   char** argv) {
    const auto stage = [&config](const char* name) {
        std::cout << ojp::test::backend_label(config.url) << " L9 stage: "
                  << name << '\n' << std::flush;
    };
    const std::string table = "ojp_cpp_pg_l9_" + random_suffix();
    SQLHENV environment = SQL_NULL_HENV;
    SQLHDBC xa_connection = SQL_NULL_HDBC;
    SQLHDBC same_rm_connection = SQL_NULL_HDBC;
    SQLHDBC regular_connection = SQL_NULL_HDBC;
    SQLHSTMT xa_statement = SQL_NULL_HSTMT;
    SQLHSTMT regular_statement = SQL_NULL_HSTMT;
    void* driver_module = nullptr;
    bool table_created = false;
    long stopped_process_id = 0;
    try {
        require_success(SQLAllocHandle(SQL_HANDLE_ENV, SQL_NULL_HANDLE,
                                       reinterpret_cast<SQLHANDLE*>(&environment)),
                        "SQLAllocHandle(environment)");
        require_success(SQLSetEnvAttr(environment, SQL_ATTR_ODBC_VERSION,
                                      reinterpret_cast<SQLPOINTER>(SQL_OV_ODBC3), SQL_IS_INTEGER),
                        "SQLSetEnvAttr", SQL_HANDLE_ENV, environment);

        stage("open XA connection");
        xa_connection = open_connection(environment, config, endpoints.front(), true);
        stage("open second XA connection");
        same_rm_connection = open_connection(environment, config, endpoints.front(), true);
        stage("open regular connection");
        regular_connection = open_connection(environment, config, endpoints.back(), false);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, xa_connection,
                                       reinterpret_cast<SQLHANDLE*>(&xa_statement)),
                        "SQLAllocHandle(XA statement)", SQL_HANDLE_DBC, xa_connection);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, regular_connection,
                                       reinterpret_cast<SQLHANDLE*>(&regular_statement)),
                        "SQLAllocHandle(regular statement)", SQL_HANDLE_DBC, regular_connection);
        stage("create table");
        execute_direct(regular_statement, "CREATE TABLE " + table +
                                           " (id INT NOT NULL PRIMARY KEY, label VARCHAR(100) NOT NULL)");
        table_created = true;

        SQLULEN auto_commit = SQL_AUTOCOMMIT_ON;
        require_success(SQLGetConnectAttr(xa_connection, SQL_ATTR_AUTOCOMMIT, &auto_commit,
                                          sizeof(auto_commit), nullptr),
                        "SQLGetConnectAttr(autocommit)", SQL_HANDLE_DBC, xa_connection);
        if (auto_commit != SQL_AUTOCOMMIT_OFF) {
            throw std::runtime_error("OJP XA connections must have autocommit disabled");
        }

        stage("compare XA resources");
        driver_module = dlopen(argv[5], RTLD_NOW | RTLD_LOCAL);
        if (driver_module == nullptr) {
            throw std::runtime_error(std::string("cannot load OJP driver XA API: ") + dlerror());
        }
        const XaApi xa = load_xa_api(driver_module);
        SQLSMALLINT same_resource_manager = SQL_FALSE;
        require_success(xa.is_same_rm(xa_connection, xa_connection, &same_resource_manager),
                        "OjpXAIsSameRM(same session)", SQL_HANDLE_DBC, xa_connection);
        if (same_resource_manager != SQL_TRUE) {
            throw std::runtime_error("an XA resource must share its resource manager with itself");
        }
        same_resource_manager = SQL_TRUE;
        require_success(xa.is_same_rm(xa_connection, same_rm_connection, &same_resource_manager),
                        "OjpXAIsSameRM(PostgreSQL resources)", SQL_HANDLE_DBC, xa_connection);
        const bool same_database_rm = config.url.rfind("jdbc:oracle:", 0) == 0 ||
                                      config.url.rfind("jdbc:db2:", 0) == 0;
        if (same_resource_manager != (same_database_rm ? SQL_TRUE : SQL_FALSE)) {
            throw std::runtime_error("XA resources returned an unexpected resource-manager identity");
        }

        stage("start two-phase transaction");
        const OjpXid two_phase_xid = xid_for(table + "_two_phase", "branch-1");
        require_success(xa.start(xa_connection, &two_phase_xid, OJP_XA_TMNOFLAGS),
                        "OjpXAStart(two-phase)", SQL_HANDLE_DBC, xa_connection);
        stage("insert two-phase row");
        execute_direct(xa_statement, "INSERT INTO " + table +
                                     " VALUES (1, 'two-phase')");
        stage("end two-phase transaction");
        require_success(xa.end(xa_connection, &two_phase_xid, OJP_XA_TMSUCCESS),
                        "OjpXAEnd(two-phase)", SQL_HANDLE_DBC, xa_connection);
        SQLINTEGER prepare_result = -1;
        stage("prepare two-phase transaction");
        require_success(xa.prepare(xa_connection, &two_phase_xid, &prepare_result),
                        "OjpXAPrepare", SQL_HANDLE_DBC, xa_connection);
        if (prepare_result != OJP_XA_XA_OK && prepare_result != OJP_XA_XA_RDONLY) {
            throw std::runtime_error("XA prepare must return XA_OK or XA_RDONLY");
        }
        OjpXid recovered_xids[16]{};
        SQLSMALLINT recovered_count = 0;
        // DB2 may leave a branch prepared if its own XA resource scans recovery.
        SQLHDBC recovery_connection = config.url.rfind("jdbc:db2:", 0) == 0
            ? same_rm_connection : xa_connection;
        stage("scan prepared transactions");
        require_success(xa.recover(recovery_connection, OJP_XA_TMSTARTRSCAN,
                                   recovered_xids, 16, &recovered_count),
                        "OjpXARecover(start scan)", SQL_HANDLE_DBC, recovery_connection);
        if (prepare_result == OJP_XA_XA_OK &&
            std::none_of(recovered_xids, recovered_xids + recovered_count,
                         [&two_phase_xid](const OjpXid& recovered) {
                             return same_xid(two_phase_xid, recovered);
                         })) {
            throw std::runtime_error("XA recovery scan did not return the prepared XID");
        }
        stage("end recovery scan");
        require_success(xa.recover(recovery_connection, OJP_XA_TMENDRSCAN,
                                   recovered_xids, 16, &recovered_count),
                        "OjpXARecover(end scan)", SQL_HANDLE_DBC, recovery_connection);
        if (prepare_result == OJP_XA_XA_OK) {
            stage("commit two-phase transaction");
            require_success(xa.commit(xa_connection, &two_phase_xid, SQL_FALSE),
                            "OjpXACommit(two-phase)", SQL_HANDLE_DBC, xa_connection);
        }
        if (recovery_connection != xa_connection) {
            stage("verify committed branch is no longer prepared");
            require_success(xa.recover(recovery_connection, OJP_XA_TMSTARTRSCAN,
                                       recovered_xids, 16, &recovered_count),
                            "OjpXARecover(after commit)", SQL_HANDLE_DBC, recovery_connection);
            const bool still_prepared = std::any_of(recovered_xids, recovered_xids + recovered_count,
                [&two_phase_xid](const OjpXid& recovered) { return same_xid(two_phase_xid, recovered); });
            require_success(xa.recover(recovery_connection, OJP_XA_TMENDRSCAN,
                                       recovered_xids, 16, &recovered_count),
                            "OjpXARecover(end scan)", SQL_HANDLE_DBC, recovery_connection);
            if (still_prepared) {
                throw std::runtime_error("committed XA branch remains prepared");
            }
        }
        stage("verify two-phase commit");
        if (row_count(regular_statement, table, 1) != 1) {
            throw std::runtime_error("two-phase XA commit did not persist the inserted row");
        }

        stage("verify rollback");
        const OjpXid rollback_xid = xid_for(table + "_rollback", "branch-2");
        require_success(xa.start(xa_connection, &rollback_xid, OJP_XA_TMNOFLAGS),
                        "OjpXAStart(rollback)", SQL_HANDLE_DBC, xa_connection);
        execute_direct(xa_statement, "INSERT INTO " + table +
                                     " VALUES (2, 'rollback')");
        require_success(xa.end(xa_connection, &rollback_xid, OJP_XA_TMSUCCESS),
                        "OjpXAEnd(rollback)", SQL_HANDLE_DBC, xa_connection);
        require_success(xa.rollback(xa_connection, &rollback_xid),
                        "OjpXARollback", SQL_HANDLE_DBC, xa_connection);
        if (row_count(regular_statement, table, 2) != 0) {
            throw std::runtime_error("XA rollback left the inserted row visible");
        }

        stage("verify one-phase commit");
        const OjpXid one_phase_xid = xid_for(table + "_one_phase", "branch-3");
        require_success(xa.start(xa_connection, &one_phase_xid, OJP_XA_TMNOFLAGS),
                        "OjpXAStart(one-phase)", SQL_HANDLE_DBC, xa_connection);
        execute_direct(xa_statement, "INSERT INTO " + table +
                                     " VALUES (3, 'one-phase')");
        require_success(xa.end(xa_connection, &one_phase_xid, OJP_XA_TMSUCCESS),
                        "OjpXAEnd(one-phase)", SQL_HANDLE_DBC, xa_connection);
        require_success(xa.commit(xa_connection, &one_phase_xid, SQL_TRUE),
                        "OjpXACommit(one-phase)", SQL_HANDLE_DBC, xa_connection);
        if (row_count(regular_statement, table, 3) != 1) {
            throw std::runtime_error("one-phase XA commit did not persist the inserted row");
        }

        stage("verify XA timeout and forget");
        SQLSMALLINT timeout_set = SQL_FALSE;
        require_success(xa.set_timeout(xa_connection, 30, &timeout_set),
                        "OjpXASetTransactionTimeout", SQL_HANDLE_DBC, xa_connection);
        SQLINTEGER timeout = -1;
        require_success(xa.get_timeout(xa_connection, &timeout),
                        "OjpXAGetTransactionTimeout", SQL_HANDLE_DBC, xa_connection);
        if (timeout_set != SQL_TRUE && timeout_set != SQL_FALSE) {
            throw std::runtime_error("XA timeout setter returned an invalid ODBC boolean");
        }
        if ((timeout_set == SQL_TRUE && timeout != 30) ||
            (timeout_set == SQL_FALSE && timeout != 0)) {
            throw std::runtime_error("XA timeout state does not match the setter result");
        }
        require_success(xa.set_timeout(xa_connection, 0, &timeout_set),
                        "OjpXASetTransactionTimeout(reset)", SQL_HANDLE_DBC, xa_connection);
        require_success(xa.get_timeout(xa_connection, &timeout),
                        "OjpXAGetTransactionTimeout(reset)", SQL_HANDLE_DBC, xa_connection);
        if (timeout != 0) {
            throw std::runtime_error("PostgreSQL XA transaction timeout was not reset");
        }

        const SQLRETURN forget_result = xa.forget(xa_connection, &two_phase_xid);
        if (!SQL_SUCCEEDED(forget_result) && forget_result != SQL_ERROR) {
            throw std::runtime_error("OjpXAForget returned an unexpected status");
        }

        stage("verify XA server affinity");
        const OjpXid unavailable_branch = xid_for(table + "_unavailable", "branch-4");
        require_success(xa.start(xa_connection, &unavailable_branch, OJP_XA_TMNOFLAGS),
                        "OjpXAStart(unavailable server)", SQL_HANDLE_DBC, xa_connection);
        stopped_process_id = stop_server(pid_file, endpoints.front());
        if (xa.end(xa_connection, &unavailable_branch, OJP_XA_TMSUCCESS) != SQL_ERROR) {
            throw std::runtime_error("XA end should fail when its pinned OJP server is unavailable");
        }
        SQLCHAR error_state[6] = {};
        SQLCHAR error_message[512] = {};
        SQLINTEGER xa_error = 0;
        SQLSMALLINT error_length = 0;
        require_success(SQLGetDiagRec(SQL_HANDLE_DBC, xa_connection, 1, error_state, &xa_error,
                                      error_message, sizeof(error_message), &error_length),
                        "SQLGetDiagRec(XA affinity failure)", SQL_HANDLE_DBC, xa_connection);
        if (std::string(reinterpret_cast<const char*>(error_state)) != "08S01" ||
            xa_error != OJP_XA_XAER_RMFAIL) {
            throw std::runtime_error("XA affinity failure must report XAER_RMFAIL without rerouting");
        }
        verify_endpoint_available(regular_statement, config);

        stage("drop table and close connections");
        execute_direct(regular_statement, "DROP TABLE " + table);
        table_created = false;
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, xa_statement),
                        "SQLFreeHandle(XA statement)", SQL_HANDLE_DBC, xa_connection);
        xa_statement = SQL_NULL_HSTMT;
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, regular_statement),
                        "SQLFreeHandle(regular statement)", SQL_HANDLE_DBC, regular_connection);
        regular_statement = SQL_NULL_HSTMT;
        close_connection(&same_rm_connection);
        close_connection(&xa_connection);
        close_connection(&regular_connection);
        require_success(SQLFreeHandle(SQL_HANDLE_ENV, environment),
                        "SQLFreeHandle(environment)");
        environment = SQL_NULL_HENV;
        dlclose(driver_module);
        driver_module = nullptr;
    } catch (...) {
        stage("cleanup after failure");
        if (table_created && regular_statement != SQL_NULL_HSTMT) {
            const std::string drop = "DROP TABLE IF EXISTS " + table;
            SQLExecDirect(regular_statement, sql_text(drop), SQL_NTS);
        }
        if (xa_statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, xa_statement);
        }
        if (regular_statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, regular_statement);
        }
        close_connection(&same_rm_connection);
        close_connection(&xa_connection);
        close_connection(&regular_connection);
        if (environment != SQL_NULL_HENV) {
            SQLFreeHandle(SQL_HANDLE_ENV, environment);
        }
        if (driver_module != nullptr) {
            dlclose(driver_module);
        }
        throw;
    }
    stage("wait for server restart");
    ojp::test::wait_for_restart(pid_file, stopped_process_id,
        "DRIVER={OJP};SERVER=" + brace_value(endpoints.front()) +
        ";DATABASE=" + brace_value(config.url) + ";UID=" + brace_value(config.user) +
        ";PWD=" + brace_value(config.password) + ";", ojp::test::scalar_query(config));
    std::cout << "C++ ODBC PostgreSQL L9 XA integration test passed\n";
    return 0;
}

int run_integration_test(int argc, char** argv) {
    if (argc != 6) {
        throw std::runtime_error(
            "expected PostgreSQL CSV path, enable variable, endpoints variable, target PID file, and driver path");
    }
    const std::string enable_variable = argv[2];
    const std::string enabled_value = environment_value(enable_variable.c_str());
    if (!enabled(enabled_value)) {
        if (!disabled(enabled_value)) {
            throw std::runtime_error(enable_variable + " must be true or false");
        }
        std::cout << "Skipped: set " << enable_variable
                  << "=true to run the PostgreSQL L9 suite\n";
        return 77;
    }
    const std::vector<std::string> endpoints =
        split_endpoints(environment_value(argv[3]));
    const std::string pid_file = environment_value(argv[4]);
    if (pid_file.empty()) {
        throw std::runtime_error(std::string(argv[4]) + " is required when " +
                                 enable_variable + "=true");
    }
    return ojp::test::run_connections(argv[1], [&](const DatabaseConfig& config) {
        return run_connection(config, endpoints, pid_file, argv);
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
