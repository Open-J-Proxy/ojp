// Verifies temporary-table session state stays on its owning virtual connection.
#include "connection_suite.h"

#include <sql.h>
#include <sqlext.h>

#include <algorithm>
#include <cctype>
#include <cstdlib>
#include <iostream>
#include <random>
#include <sstream>
#include <stdexcept>
#include <string>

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

SQLCHAR* sql_text(const std::string& sql) {
    return reinterpret_cast<SQLCHAR*>(const_cast<char*>(sql.c_str()));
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
            message << " [" << reinterpret_cast<const char*>(state) << ", "
                    << native_error << "] " << reinterpret_cast<const char*>(detail);
        }
    }
    throw std::runtime_error(message.str());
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

void execute_direct(SQLHSTMT statement, const std::string& sql) {
    require_success(SQLExecDirect(statement, sql_text(sql), SQL_NTS), "SQLExecDirect",
                    SQL_HANDLE_STMT, statement);
}

SQLHDBC open_connection(SQLHENV environment, const DatabaseConfig& config,
                        const std::string& endpoints) {
    SQLHDBC connection = SQL_NULL_HDBC;
    require_success(SQLAllocHandle(SQL_HANDLE_DBC, environment, &connection),
                    "SQLAllocHandle(connection)", SQL_HANDLE_ENV, environment);
    const std::string connection_string =
        "DRIVER={OJP};SERVER=" + brace_value(endpoints) +
        ";DATABASE=" + brace_value(config.url) +
        ";UID=" + brace_value(config.user) +
        ";PWD=" + brace_value(config.password) + ";";
    require_success(SQLDriverConnect(connection, nullptr, sql_text(connection_string), SQL_NTS,
                                     nullptr, 0, nullptr, SQL_DRIVER_NOPROMPT),
                    "SQLDriverConnect", SQL_HANDLE_DBC, connection);
    return connection;
}

struct TempTable {
    std::string name;
    std::string reference;
    std::string create_sql;
    bool drop_on_close;
};

TempTable temp_table_for(const DatabaseConfig& config) {
    const std::string name = "ojp_cpp_l6_" + random_suffix();
    if (config.url.rfind("jdbc:oracle:", 0) == 0) {
        return {name, name,
                "CREATE GLOBAL TEMPORARY TABLE " + name +
                    " (id INTEGER PRIMARY KEY, label VARCHAR(40)) ON COMMIT PRESERVE ROWS",
                true};
    }
    if (config.url.rfind("jdbc:db2:", 0) == 0) {
        return {name, "SESSION." + name,
                "DECLARE GLOBAL TEMPORARY TABLE SESSION." + name +
                    " (id INTEGER NOT NULL, label VARCHAR(40)) "
                    "ON COMMIT PRESERVE ROWS NOT LOGGED",
                false};
    }
    return {name, name,
            "CREATE TEMP TABLE " + name +
                " (id INTEGER PRIMARY KEY, label VARCHAR(40)) ON COMMIT PRESERVE ROWS",
            true};
}

void verify_owned_value(SQLHSTMT statement, const std::string& table,
                        const std::string& expected) {
    execute_direct(statement, "SELECT label FROM " + table + " WHERE id = 1");
    require_success(SQLFetch(statement), "SQLFetch(session marker)", SQL_HANDLE_STMT, statement);
    SQLCHAR label[64] = {};
    SQLLEN length = 0;
    require_success(SQLGetData(statement, 1, SQL_C_CHAR, label, sizeof(label), &length),
                    "SQLGetData(session marker)", SQL_HANDLE_STMT, statement);
    if (length == SQL_NULL_DATA ||
        std::string(reinterpret_cast<const char*>(label)) != expected ||
        SQLFetch(statement) != SQL_NO_DATA) {
        throw std::runtime_error("L6 sticky session returned an unexpected temporary-table value");
    }
    require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(session marker)",
                    SQL_HANDLE_STMT, statement);
}

void verify_isolation(SQLHSTMT statement, const std::string& table) {
    const SQLRETURN result = SQLExecDirect(statement, sql_text(
        "SELECT label FROM " + table + " WHERE id = 1"), SQL_NTS);
    if (!SQL_SUCCEEDED(result)) {
        SQLCHAR state[6] = {};
        SQLINTEGER native_error = 0;
        SQLCHAR detail[1024] = {};
        SQLSMALLINT detail_length = 0;
        require_success(SQLGetDiagRec(SQL_HANDLE_STMT, statement, 1, state, &native_error,
                                      detail, sizeof(detail), &detail_length),
                        "SQLGetDiagRec(isolated temporary table)", SQL_HANDLE_STMT, statement);
        const std::string sql_state(reinterpret_cast<const char*>(state));
        if (sql_state.rfind("42", 0) != 0 && sql_state.rfind("3F", 0) != 0) {
            throw std::runtime_error(
                "L6 isolated temporary-table lookup failed with a non-SQL object error");
        }
        SQLFreeStmt(statement, SQL_CLOSE);
        return;
    }
    const SQLRETURN fetch = SQLFetch(statement);
    if (fetch != SQL_NO_DATA) {
        throw std::runtime_error("L6 session state leaked to an independent virtual connection");
    }
    require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(isolated marker)",
                    SQL_HANDLE_STMT, statement);
}

int run_connection(const DatabaseConfig& config, const std::string& endpoints) {
    const TempTable temporary = temp_table_for(config);
    SQLHENV environment = SQL_NULL_HENV;
    SQLHDBC owner_connection = SQL_NULL_HDBC;
    SQLHDBC other_connection = SQL_NULL_HDBC;
    SQLHSTMT owner_statement = SQL_NULL_HSTMT;
    SQLHSTMT other_statement = SQL_NULL_HSTMT;
    bool table_created = false;
    try {
        require_success(SQLSetEnvAttr(SQL_NULL_HENV, SQL_ATTR_CONNECTION_POOLING,
                                      reinterpret_cast<SQLPOINTER>(SQL_CP_OFF), 0),
                        "SQLSetEnvAttr(pooling off)");
        require_success(SQLAllocHandle(SQL_HANDLE_ENV, SQL_NULL_HANDLE, &environment),
                        "SQLAllocHandle(environment)");
        require_success(SQLSetEnvAttr(environment, SQL_ATTR_ODBC_VERSION,
                                      reinterpret_cast<SQLPOINTER>(SQL_OV_ODBC3), SQL_IS_INTEGER),
                        "SQLSetEnvAttr", SQL_HANDLE_ENV, environment);
        owner_connection = open_connection(environment, config, endpoints);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, owner_connection, &owner_statement),
                        "SQLAllocHandle(owner statement)", SQL_HANDLE_DBC, owner_connection);
        execute_direct(owner_statement, temporary.create_sql);
        table_created = true;
        execute_direct(owner_statement, "INSERT INTO " + temporary.reference +
                                        " VALUES (1, 'owner-session')");
        verify_owned_value(owner_statement, temporary.reference, "owner-session");

        other_connection = open_connection(environment, config, endpoints);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, other_connection, &other_statement),
                        "SQLAllocHandle(other statement)", SQL_HANDLE_DBC, other_connection);
        verify_isolation(other_statement, temporary.reference);

        execute_direct(owner_statement, "UPDATE " + temporary.reference +
                                        " SET label = 'owner-updated' WHERE id = 1");
        verify_owned_value(owner_statement, temporary.reference, "owner-updated");
        verify_isolation(other_statement, temporary.reference);

        if (config.url.rfind("jdbc:oracle:", 0) == 0) {
            execute_direct(other_statement, "TRUNCATE TABLE " + temporary.name);
            execute_direct(owner_statement, "TRUNCATE TABLE " + temporary.name);
        }
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, other_statement),
                        "SQLFreeHandle(other statement)", SQL_HANDLE_DBC, other_connection);
        other_statement = SQL_NULL_HSTMT;
        require_success(SQLDisconnect(other_connection), "SQLDisconnect(other)",
                        SQL_HANDLE_DBC, other_connection);
        require_success(SQLFreeHandle(SQL_HANDLE_DBC, other_connection),
                        "SQLFreeHandle(other connection)", SQL_HANDLE_ENV, environment);
        other_connection = SQL_NULL_HDBC;

        if (temporary.drop_on_close) {
            execute_direct(owner_statement, "DROP TABLE " + temporary.name);
            table_created = false;
        }
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, owner_statement),
                        "SQLFreeHandle(owner statement)", SQL_HANDLE_DBC, owner_connection);
        owner_statement = SQL_NULL_HSTMT;
        require_success(SQLDisconnect(owner_connection), "SQLDisconnect(owner)",
                        SQL_HANDLE_DBC, owner_connection);
        require_success(SQLFreeHandle(SQL_HANDLE_DBC, owner_connection),
                        "SQLFreeHandle(owner connection)", SQL_HANDLE_ENV, environment);
        owner_connection = SQL_NULL_HDBC;
        require_success(SQLFreeHandle(SQL_HANDLE_ENV, environment),
                        "SQLFreeHandle(environment)");
        std::cout << "L6 session affinity and temporary-table isolation passed for "
                  << config.url << '\n';
        return 0;
    } catch (...) {
        if (other_statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, other_statement);
        }
        if (owner_statement != SQL_NULL_HSTMT) {
            if (table_created && temporary.drop_on_close) {
                const std::string drop = "DROP TABLE " + temporary.name;
                SQLExecDirect(owner_statement, sql_text(drop), SQL_NTS);
            }
            SQLFreeHandle(SQL_HANDLE_STMT, owner_statement);
        }
        if (other_connection != SQL_NULL_HDBC) {
            SQLDisconnect(other_connection);
            SQLFreeHandle(SQL_HANDLE_DBC, other_connection);
        }
        if (owner_connection != SQL_NULL_HDBC) {
            SQLDisconnect(owner_connection);
            SQLFreeHandle(SQL_HANDLE_DBC, owner_connection);
        }
        if (environment != SQL_NULL_HENV) {
            SQLFreeHandle(SQL_HANDLE_ENV, environment);
        }
        throw;
    }
}

int run_integration_test(int argc, char** argv) {
    if (argc != 4) {
        throw std::runtime_error("expected CSV path, enable variable, and endpoints variable");
    }
    const std::string enable_variable = argv[2];
    const char* enabled_value = std::getenv(enable_variable.c_str());
    std::string enabled = enabled_value == nullptr ? "" : enabled_value;
    std::transform(enabled.begin(), enabled.end(), enabled.begin(),
                   [](unsigned char character) {
                       return static_cast<char>(std::tolower(character));
                   });
    if (enabled.empty() || enabled == "false" || enabled == "0" || enabled == "no") {
        std::cout << "Skipped: set " << enable_variable << "=true to run L6 integration\n";
        return 77;
    }
    if (enabled != "true" && enabled != "1" && enabled != "yes") {
        throw std::runtime_error(enable_variable + " must be true or false");
    }
    const char* endpoints_value = std::getenv(argv[3]);
    if (endpoints_value == nullptr || *endpoints_value == '\0') {
        throw std::runtime_error(std::string(argv[3]) + " is required when " +
                                 enable_variable + "=true");
    }
    std::istringstream endpoint_stream(endpoints_value);
    std::string endpoint;
    int endpoint_count = 0;
    while (std::getline(endpoint_stream, endpoint, ',')) {
        if (endpoint.empty()) {
            throw std::runtime_error(std::string(argv[3]) + " contains an empty endpoint");
        }
        ++endpoint_count;
    }
    if (endpoint_count < 2) {
        throw std::runtime_error(std::string(argv[3]) +
                                 " must contain at least two OJP endpoints");
    }
    return ojp::test::run_connections(argv[1], [&](const DatabaseConfig& config) {
        return run_connection(config, endpoints_value);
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
