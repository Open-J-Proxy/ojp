// Verifies typed prepared parameters, rebinding, NULL handling, and result metadata.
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

void bind_parameter(SQLHSTMT statement, SQLUSMALLINT index, SQLSMALLINT c_type,
                    SQLSMALLINT sql_type, SQLPOINTER value, SQLLEN buffer_length,
                    SQLLEN* indicator) {
    require_success(SQLBindParameter(statement, index, SQL_PARAM_INPUT, c_type, sql_type,
                                     0, 0, value, buffer_length, indicator),
                    "SQLBindParameter", SQL_HANDLE_STMT, statement);
}

void execute_direct(SQLHSTMT statement, const std::string& sql) {
    require_success(SQLExecDirect(statement, sql_text(sql), SQL_NTS), "SQLExecDirect",
                    SQL_HANDLE_STMT, statement);
}

std::string create_table_sql(const DatabaseConfig& config, const std::string& table) {
    std::string binary_type = "VARBINARY(2000)";
    if (config.url.rfind("jdbc:oracle:", 0) == 0) {
        binary_type = "RAW(2000)";
    } else if (config.url.find("cockroach") != std::string::npos ||
               config.url.rfind("jdbc:postgresql:", 0) == 0) {
        binary_type = "BYTES";
    }
    return "CREATE TABLE " + table +
        " (id INTEGER PRIMARY KEY, decimal_value DECIMAL(12, 2), text_value VARCHAR(40), "
        "binary_value " + binary_type + ", date_value DATE, timestamp_value TIMESTAMP)";
}

void check_row(SQLHSTMT statement, SQLINTEGER expected_id, bool expected_nulls) {
    require_success(SQLFetch(statement), "SQLFetch", SQL_HANDLE_STMT, statement);
    SQLINTEGER id = 0;
    SQLLEN id_length = 0;
    require_success(SQLGetData(statement, 1, SQL_C_SLONG, &id, sizeof(id), &id_length),
                    "SQLGetData(id)", SQL_HANDLE_STMT, statement);
    if (id != expected_id || id_length == SQL_NULL_DATA) {
        throw std::runtime_error("L2 returned an incorrect row identifier");
    }

    SQLCHAR decimal_value[32] = {};
    SQLLEN decimal_length = 0;
    require_success(SQLGetData(statement, 2, SQL_C_CHAR, decimal_value,
                               sizeof(decimal_value), &decimal_length),
                    "SQLGetData(decimal)", SQL_HANDLE_STMT, statement);
    SQLCHAR text_value[64] = {};
    SQLLEN text_length = 0;
    require_success(SQLGetData(statement, 3, SQL_C_CHAR, text_value,
                               sizeof(text_value), &text_length),
                    "SQLGetData(text)", SQL_HANDLE_STMT, statement);
    unsigned char binary_value[8] = {};
    SQLLEN binary_length = 0;
    require_success(SQLGetData(statement, 4, SQL_C_BINARY, binary_value,
                               sizeof(binary_value), &binary_length),
                    "SQLGetData(binary)", SQL_HANDLE_STMT, statement);
    SQL_DATE_STRUCT date_value{};
    SQLLEN date_length = 0;
    require_success(SQLGetData(statement, 5, SQL_C_TYPE_DATE, &date_value,
                               sizeof(date_value), &date_length),
                    "SQLGetData(date)", SQL_HANDLE_STMT, statement);
    SQL_TIMESTAMP_STRUCT timestamp_value{};
    SQLLEN timestamp_length = 0;
    require_success(SQLGetData(statement, 6, SQL_C_TYPE_TIMESTAMP, &timestamp_value,
                               sizeof(timestamp_value), &timestamp_length),
                    "SQLGetData(timestamp)", SQL_HANDLE_STMT, statement);

    if (expected_nulls) {
        if (decimal_length != SQL_NULL_DATA || text_length != SQL_NULL_DATA ||
            binary_length != SQL_NULL_DATA || date_length != SQL_NULL_DATA ||
            timestamp_length != SQL_NULL_DATA) {
            throw std::runtime_error("L2 did not preserve SQL NULL typed parameter values");
        }
        return;
    }
    if (std::string(reinterpret_cast<const char*>(decimal_value)) != "1234.56" ||
        std::string(reinterpret_cast<const char*>(text_value)) != "typed-value" ||
        binary_length != 3 || binary_value[0] != 0x00 || binary_value[1] != 0x7f ||
        binary_value[2] != 0xff || date_length == SQL_NULL_DATA ||
        date_value.year != 2026 || date_value.month != 10 || date_value.day != 7 ||
        timestamp_length == SQL_NULL_DATA || timestamp_value.year != 2026 ||
        timestamp_value.month != 10 || timestamp_value.day != 7 ||
        timestamp_value.hour != 12 || timestamp_value.minute != 34 ||
        timestamp_value.second != 56) {
        throw std::runtime_error("L2 typed parameter round trip changed a value");
    }
}

int run_connection(const DatabaseConfig& config, const std::string& endpoint) {
    const std::string table = "ojp_cpp_l2_" + random_suffix();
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
        require_success(SQLExecDirect(statement, sql_text(create_table_sql(config, table)), SQL_NTS),
                        "SQLExecDirect(create table)", SQL_HANDLE_STMT, statement);
        table_created = true;
        require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(create table)",
                        SQL_HANDLE_STMT, statement);

        const std::string insert = "INSERT INTO " + table +
            " (id, decimal_value, text_value, binary_value, date_value, timestamp_value) "
            "VALUES (?, ?, ?, ?, ?, ?)";
        require_success(SQLPrepare(statement, sql_text(insert), SQL_NTS), "SQLPrepare(insert)",
                        SQL_HANDLE_STMT, statement);
        SQLINTEGER id = 1;
        SQLLEN id_length = sizeof(id);
        SQL_NUMERIC_STRUCT decimal{};
        decimal.precision = 12;
        decimal.scale = 2;
        decimal.sign = 1;
        decimal.val[0] = 0x40;
        decimal.val[1] = 0xe2;
        decimal.val[2] = 0x01;
        SQLLEN decimal_length = sizeof(decimal);
        char text[] = "typed-value";
        SQLLEN text_length = SQL_NTS;
        unsigned char binary[] = {0x00, 0x7f, 0xff};
        SQLLEN binary_length = sizeof(binary);
        SQL_DATE_STRUCT date{2026, 10, 7};
        SQLLEN date_length = sizeof(date);
        SQL_TIMESTAMP_STRUCT timestamp{2026, 10, 7, 12, 34, 56, 0};
        SQLLEN timestamp_length = sizeof(timestamp);
        bind_parameter(statement, 1, SQL_C_SLONG, SQL_INTEGER, &id, sizeof(id), &id_length);
        require_success(SQLBindParameter(statement, 2, SQL_PARAM_INPUT, SQL_C_NUMERIC,
                                         SQL_DECIMAL, 12, 2, &decimal, sizeof(decimal),
                                         &decimal_length),
                        "SQLBindParameter(decimal)", SQL_HANDLE_STMT, statement);
        bind_parameter(statement, 3, SQL_C_CHAR, SQL_VARCHAR, text, sizeof(text), &text_length);
        bind_parameter(statement, 4, SQL_C_BINARY, SQL_VARBINARY, binary, sizeof(binary),
                       &binary_length);
        bind_parameter(statement, 5, SQL_C_TYPE_DATE, SQL_TYPE_DATE, &date, sizeof(date),
                       &date_length);
        bind_parameter(statement, 6, SQL_C_TYPE_TIMESTAMP, SQL_TYPE_TIMESTAMP, &timestamp,
                       sizeof(timestamp), &timestamp_length);
        require_success(SQLExecute(statement), "SQLExecute(first typed row)",
                        SQL_HANDLE_STMT, statement);
        SQLLEN affected_rows = -1;
        require_success(SQLRowCount(statement, &affected_rows), "SQLRowCount(first row)",
                        SQL_HANDLE_STMT, statement);
        if (affected_rows != 1) {
            throw std::runtime_error("L2 typed insert affected an unexpected number of rows");
        }
        require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(first insert)",
                        SQL_HANDLE_STMT, statement);

        id = 2;
        id_length = sizeof(id);
        decimal_length = SQL_NULL_DATA;
        text_length = SQL_NULL_DATA;
        binary_length = SQL_NULL_DATA;
        date_length = SQL_NULL_DATA;
        timestamp_length = SQL_NULL_DATA;
        require_success(SQLExecute(statement), "SQLExecute(NULL typed row)",
                        SQL_HANDLE_STMT, statement);
        require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(NULL insert)",
                        SQL_HANDLE_STMT, statement);
        require_success(SQLFreeStmt(statement, SQL_RESET_PARAMS), "SQLFreeStmt(reset params)",
                        SQL_HANDLE_STMT, statement);

        const std::string select = "SELECT id, decimal_value, text_value, binary_value, "
            "date_value, timestamp_value FROM " + table + " ORDER BY id";
        require_success(SQLExecDirect(statement, sql_text(select), SQL_NTS),
                        "SQLExecDirect(select)", SQL_HANDLE_STMT, statement);
        SQLSMALLINT column_count = 0;
        require_success(SQLNumResultCols(statement, &column_count), "SQLNumResultCols",
                        SQL_HANDLE_STMT, statement);
        if (column_count != 6) {
            throw std::runtime_error("L2 typed result returned an unexpected column count");
        }
        check_row(statement, 1, false);
        check_row(statement, 2, true);
        if (SQLFetch(statement) != SQL_NO_DATA) {
            throw std::runtime_error("L2 typed result returned extra rows");
        }
        require_success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt(select)",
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
        std::cout << "L2 typed prepared parameters and NULL round trips passed for "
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
        std::cout << "Skipped: set " << enable_variable << "=true to run L2 integration\n";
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
