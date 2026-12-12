// Verifies ordered streaming, pagination, metadata, and early result cleanup.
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

void execute_direct(SQLHSTMT statement, const std::string& sql) {
    require_success(SQLExecDirect(statement, sql_text(sql), SQL_NTS), "SQLExecDirect",
                    SQL_HANDLE_STMT, statement);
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

std::string row_source(const DatabaseConfig& config, const std::string& table,
                       int row_count) {
    if (config.url.rfind("jdbc:oracle:", 0) == 0) {
        return "INSERT INTO " + table +
            " (id, label) SELECT LEVEL, 'ROW_' || TO_CHAR(LEVEL) FROM DUAL CONNECT BY LEVEL <= " +
            std::to_string(row_count);
    }
    if (config.url.rfind("jdbc:db2:", 0) == 0) {
        return "INSERT INTO " + table +
            " (id, label) WITH sequence(id) AS (SELECT 1 FROM SYSIBM.SYSDUMMY1 UNION ALL "
            "SELECT id + 1 FROM sequence WHERE id < " + std::to_string(row_count) +
            ") SELECT id, 'ROW_' || CAST(id AS VARCHAR(5)) FROM sequence";
    }
    return "INSERT INTO " + table +
        " (id, label) SELECT value, 'ROW_' || CAST(value AS STRING) "
        "FROM generate_series(1, " + std::to_string(row_count) + ") AS series(value)";
}

void verify_rows(SQLHSTMT statement, int expected_rows) {
    SQLSMALLINT columns = 0;
    require_success(SQLNumResultCols(statement, &columns), "SQLNumResultCols",
                    SQL_HANDLE_STMT, statement);
    if (columns != 2) {
        throw std::runtime_error("L3 streamed query returned an unexpected column count");
    }

    SQLCHAR name[32] = {};
    SQLSMALLINT name_length = 0;
    SQLSMALLINT type = SQL_UNKNOWN_TYPE;
    SQLULEN size = 0;
    SQLSMALLINT decimal_digits = 0;
    SQLSMALLINT nullable = SQL_NULLABLE_UNKNOWN;
    require_success(SQLDescribeCol(statement, 1, name, sizeof(name), &name_length, &type,
                                   &size, &decimal_digits, &nullable),
                    "SQLDescribeCol", SQL_HANDLE_STMT, statement);
    std::string column_name(reinterpret_cast<const char*>(name));
    std::transform(column_name.begin(), column_name.end(), column_name.begin(),
                   [](unsigned char character) { return static_cast<char>(std::toupper(character)); });
    if (column_name != "ID") {
        throw std::runtime_error("L3 streamed result metadata returned the wrong column name");
    }

    for (int expected_id = 1; expected_id <= expected_rows; ++expected_id) {
        require_success(SQLFetch(statement), "SQLFetch(streamed row)",
                        SQL_HANDLE_STMT, statement);
        SQLINTEGER id = 0;
        SQLLEN id_length = 0;
        require_success(SQLGetData(statement, 1, SQL_C_SLONG, &id, sizeof(id), &id_length),
                        "SQLGetData(id)", SQL_HANDLE_STMT, statement);
        SQLCHAR label[32] = {};
        SQLLEN label_length = 0;
        require_success(SQLGetData(statement, 2, SQL_C_CHAR, label, sizeof(label),
                                   &label_length),
                        "SQLGetData(label)", SQL_HANDLE_STMT, statement);
        if (id != expected_id ||
            std::string(reinterpret_cast<const char*>(label)) != "ROW_" +
                std::to_string(expected_id)) {
            throw std::runtime_error("L3 result rows were missing, duplicated, or reordered");
        }
    }
    if (SQLFetch(statement) != SQL_NO_DATA ||
        SQLFetch(statement) != SQL_NO_DATA) {
        throw std::runtime_error("L3 exhausted result set did not remain exhausted");
    }
}

int run_connection(const DatabaseConfig& config, const std::string& endpoint) {
    constexpr int row_count = 10001;
    const std::string table = "ojp_cpp_l3_" + random_suffix();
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
                                  " (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(32) NOT NULL)");
        table_created = true;
        execute_direct(statement, row_source(config, table, row_count));
        SQLLEN affected_rows = -1;
        require_success(SQLRowCount(statement, &affected_rows), "SQLRowCount",
                        SQL_HANDLE_STMT, statement);
        if (affected_rows != row_count) {
            throw std::runtime_error("L3 bulk insert returned an incorrect row count");
        }
        require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(insert)",
                        SQL_HANDLE_STMT, statement);

        execute_direct(statement, "SELECT id AS ID, label FROM " + table + " ORDER BY id");
        require_success(SQLFetch(statement), "SQLFetch(first row)", SQL_HANDLE_STMT, statement);
        SQLINTEGER first_id = 0;
        SQLLEN first_length = 0;
        require_success(SQLGetData(statement, 1, SQL_C_SLONG, &first_id, sizeof(first_id),
                                   &first_length),
                        "SQLGetData(first id)", SQL_HANDLE_STMT, statement);
        if (first_id != 1) {
            throw std::runtime_error("L3 first streamed row had an unexpected identifier");
        }
        require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(partial result)",
                        SQL_HANDLE_STMT, statement);

        execute_direct(statement, "SELECT id AS ID, label FROM " + table + " ORDER BY id");
        verify_rows(statement, row_count);
        require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(streamed result)",
                        SQL_HANDLE_STMT, statement);

        execute_direct(statement, "SELECT id AS ID, label FROM " + table + " WHERE id < 0");
        verify_rows(statement, 0);
        require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(empty result)",
                        SQL_HANDLE_STMT, statement);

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
        std::cout << "L3 streamed 10001 ordered rows and closed cursors for "
                  << config.url << '\n';
        return 0;
    } catch (...) {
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
        throw std::runtime_error(
            "expected CSV path, enable variable, and endpoint variable");
    }
    const std::string enable_variable = argv[2];
    const char* enabled_value = std::getenv(enable_variable.c_str());
    std::string enabled = enabled_value == nullptr ? "" : enabled_value;
    std::transform(enabled.begin(), enabled.end(), enabled.begin(),
                   [](unsigned char character) {
                       return static_cast<char>(std::tolower(character));
                   });
    if (enabled.empty() || enabled == "false" || enabled == "0" || enabled == "no") {
        std::cout << "Skipped: set " << enable_variable << "=true to run L3 integration\n";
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
