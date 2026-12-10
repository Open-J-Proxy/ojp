// Verifies commit, rollback, savepoint, and transaction-isolation behavior.
#include "connection_suite.h"

#include <sql.h>
#include <sqlext.h>

#include <algorithm>
#include <cctype>
#include <cstdint>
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

void set_attribute(SQLHDBC connection, SQLINTEGER attribute, SQLULEN value) {
    require_success(SQLSetConnectAttr(connection, attribute,
                                      reinterpret_cast<SQLPOINTER>(
                                          static_cast<std::uintptr_t>(value)),
                                      SQL_IS_UINTEGER),
                    "SQLSetConnectAttr", SQL_HANDLE_DBC, connection);
}

void end_transaction(SQLHDBC connection, SQLSMALLINT operation) {
    require_success(SQLEndTran(SQL_HANDLE_DBC, connection, operation), "SQLEndTran",
                    SQL_HANDLE_DBC, connection);
}

int read_count(SQLHSTMT statement, const std::string& table, int id) {
    execute_direct(statement, "SELECT COUNT(*) FROM " + table +
                              " WHERE id = " + std::to_string(id));
    require_success(SQLFetch(statement), "SQLFetch(count)", SQL_HANDLE_STMT, statement);
    SQLINTEGER count = -1;
    SQLLEN length = 0;
    require_success(SQLGetData(statement, 1, SQL_C_SLONG, &count, sizeof(count), &length),
                    "SQLGetData(count)", SQL_HANDLE_STMT, statement);
    if (length == SQL_NULL_DATA) {
        throw std::runtime_error("L4 count query returned SQL NULL");
    }
    require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(count)",
                    SQL_HANDLE_STMT, statement);
    return count;
}

std::string savepoint_statement(const DatabaseConfig& config) {
    return config.url.rfind("jdbc:db2:", 0) == 0
        ? "SAVEPOINT ojp_l4_point ON ROLLBACK RETAIN CURSORS"
        : "SAVEPOINT ojp_l4_point";
}

int run_connection(const DatabaseConfig& config, const std::string& endpoint) {
    const std::string table = "ojp_cpp_l4_" + random_suffix();
    SQLHENV environment = SQL_NULL_HENV;
    SQLHDBC connection = SQL_NULL_HDBC;
    SQLHSTMT statement = SQL_NULL_HSTMT;
    bool table_created = false;
    try {
        require_success(SQLAllocHandle(SQL_HANDLE_ENV, SQL_NULL_HANDLE, &environment),
                        "SQLAllocHandle(environment)");
        require_success(SQLSetEnvAttr(environment, SQL_ATTR_ODBC_VERSION,
                                      reinterpret_cast<SQLPOINTER>(SQL_OV_ODBC3), SQL_IS_INTEGER),
                        "SQLSetEnvAttr", SQL_HANDLE_ENV, environment);
        require_success(SQLAllocHandle(SQL_HANDLE_DBC, environment, &connection),
                        "SQLAllocHandle(connection)", SQL_HANDLE_ENV, environment);
        const std::string connection_string =
            "DRIVER={OJP};SERVER=" + brace_value(endpoint) +
            ";DATABASE=" + brace_value(config.url) +
            ";UID=" + brace_value(config.user) +
            ";PWD=" + brace_value(config.password) + ";";
        require_success(SQLDriverConnect(connection, nullptr, sql_text(connection_string),
                                         SQL_NTS, nullptr, 0, nullptr, SQL_DRIVER_NOPROMPT),
                        "SQLDriverConnect", SQL_HANDLE_DBC, connection);
        require_success(SQLAllocHandle(SQL_HANDLE_STMT, connection, &statement),
                        "SQLAllocHandle(statement)", SQL_HANDLE_DBC, connection);
        execute_direct(statement, "CREATE TABLE " + table +
                                  " (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(40) NOT NULL)");
        table_created = true;
        execute_direct(statement, "INSERT INTO " + table + " VALUES (1, 'initial')");
        set_attribute(connection, SQL_ATTR_TXN_ISOLATION, SQL_TXN_SERIALIZABLE);
        set_attribute(connection, SQL_ATTR_AUTOCOMMIT, SQL_AUTOCOMMIT_OFF);

        execute_direct(statement, "UPDATE " + table + " SET label = 'committed' WHERE id = 1");
        execute_direct(statement, "INSERT INTO " + table + " VALUES (2, 'commit-row')");
        end_transaction(connection, SQL_COMMIT);
        if (read_count(statement, table, 1) != 1 || read_count(statement, table, 2) != 1) {
            throw std::runtime_error("L4 commit did not persist transaction changes");
        }

        execute_direct(statement, "UPDATE " + table + " SET label = 'rolled-back' WHERE id = 1");
        execute_direct(statement, "INSERT INTO " + table + " VALUES (3, 'rollback-row')");
        end_transaction(connection, SQL_ROLLBACK);
        if (read_count(statement, table, 3) != 0) {
            throw std::runtime_error("L4 rollback left an inserted row visible");
        }

        execute_direct(statement, "INSERT INTO " + table + " VALUES (4, 'before-savepoint')");
        execute_direct(statement, savepoint_statement(config));
        execute_direct(statement, "INSERT INTO " + table + " VALUES (5, 'after-savepoint')");
        const std::string rollback_to = config.url.rfind("jdbc:oracle:", 0) == 0
            ? "ROLLBACK TO ojp_l4_point" : "ROLLBACK TO SAVEPOINT ojp_l4_point";
        execute_direct(statement, rollback_to);
        if (read_count(statement, table, 4) != 1 || read_count(statement, table, 5) != 0) {
            throw std::runtime_error("L4 rollback-to-savepoint changed the wrong rows");
        }
        execute_direct(statement, "INSERT INTO " + table + " VALUES (6, 'after-rollback')");
        if (config.url.rfind("jdbc:oracle:", 0) != 0) {
            execute_direct(statement, "RELEASE SAVEPOINT ojp_l4_point");
        }
        end_transaction(connection, SQL_COMMIT);
        if (read_count(statement, table, 4) != 1 || read_count(statement, table, 6) != 1 ||
            read_count(statement, table, 5) != 0) {
            throw std::runtime_error("L4 savepoint outcome was not committed correctly");
        }

        set_attribute(connection, SQL_ATTR_AUTOCOMMIT, SQL_AUTOCOMMIT_ON);
        execute_direct(statement, "DROP TABLE " + table);
        table_created = false;
        require_success(SQLFreeHandle(SQL_HANDLE_STMT, statement), "SQLFreeHandle(statement)",
                        SQL_HANDLE_DBC, connection);
        statement = SQL_NULL_HSTMT;
        require_success(SQLDisconnect(connection), "SQLDisconnect", SQL_HANDLE_DBC, connection);
        require_success(SQLFreeHandle(SQL_HANDLE_DBC, connection), "SQLFreeHandle(connection)",
                        SQL_HANDLE_ENV, environment);
        connection = SQL_NULL_HDBC;
        require_success(SQLFreeHandle(SQL_HANDLE_ENV, environment), "SQLFreeHandle(environment)");
        std::cout << "L4 transaction and savepoint assertions passed for " << config.url << '\n';
        return 0;
    } catch (...) {
        if (connection != SQL_NULL_HDBC) {
            SQLEndTran(SQL_HANDLE_DBC, connection, SQL_ROLLBACK);
            SQLSetConnectAttr(connection, SQL_ATTR_AUTOCOMMIT,
                              reinterpret_cast<SQLPOINTER>(SQL_AUTOCOMMIT_ON), SQL_IS_UINTEGER);
        }
        if (table_created && statement != SQL_NULL_HSTMT) {
            const std::string drop = "DROP TABLE " + table;
            SQLExecDirect(statement, sql_text(drop), SQL_NTS);
        }
        if (statement != SQL_NULL_HSTMT) {
            SQLFreeHandle(SQL_HANDLE_STMT, statement);
        }
        if (connection != SQL_NULL_HDBC) {
            SQLDisconnect(connection);
            SQLFreeHandle(SQL_HANDLE_DBC, connection);
        }
        if (environment != SQL_NULL_HENV) {
            SQLFreeHandle(SQL_HANDLE_ENV, environment);
        }
        throw;
    }
}

int run_integration_test(int argc, char** argv) {
    if (argc != 4) {
        throw std::runtime_error("expected CSV path, enable variable, and endpoint variable");
    }
    const std::string enable_variable = argv[2];
    const char* enabled_value = std::getenv(enable_variable.c_str());
    std::string enabled = enabled_value == nullptr ? "" : enabled_value;
    std::transform(enabled.begin(), enabled.end(), enabled.begin(),
                   [](unsigned char character) {
                       return static_cast<char>(std::tolower(character));
                   });
    if (enabled.empty() || enabled == "false" || enabled == "0" || enabled == "no") {
        std::cout << "Skipped: set " << enable_variable << "=true to run L4 integration\n";
        return 77;
    }
    if (enabled != "true" && enabled != "1" && enabled != "yes") {
        throw std::runtime_error(enable_variable + " must be true or false");
    }
    const char* endpoint_value = std::getenv(argv[3]);
    if (endpoint_value == nullptr || *endpoint_value == '\0') {
        throw std::runtime_error(std::string(argv[3]) + " is required when " +
                                 enable_variable + "=true");
    }
    return ojp::test::run_connections(argv[1], [&](const DatabaseConfig& config) {
        return run_connection(config, endpoint_value);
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
