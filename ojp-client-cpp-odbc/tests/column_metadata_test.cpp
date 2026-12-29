#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#endif
#include <sql.h>
#include <sqlext.h>

#include "fake_server_process.h"

#include <algorithm>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

void require(bool condition, const std::string& message) {
    if (!condition) {
        throw std::runtime_error(message);
    }
}

void success(SQLRETURN result, const std::string& operation) {
    require(SQL_SUCCEEDED(result), operation + " failed");
}

void describe(SQLHSTMT statement, SQLUSMALLINT column, SQLSMALLINT type,
              SQLULEN size, SQLSMALLINT scale, SQLSMALLINT nullable) {
    SQLSMALLINT actual_type = 0;
    SQLULEN actual_size = 0;
    SQLSMALLINT actual_scale = 0;
    SQLSMALLINT actual_nullable = 0;
    success(SQLDescribeCol(statement, column, nullptr, 0, nullptr, &actual_type,
                           &actual_size, &actual_scale, &actual_nullable), "SQLDescribeCol");
    require(actual_type == type && actual_size == size && actual_scale == scale &&
            actual_nullable == nullable, "Unexpected metadata for column " + std::to_string(column));
}

void run(const std::string& connection_string) {
    SQLHENV environment = SQL_NULL_HENV;
    SQLHDBC connection = SQL_NULL_HDBC;
    SQLHSTMT statement = SQL_NULL_HSTMT;
    success(SQLAllocHandle(SQL_HANDLE_ENV, SQL_NULL_HANDLE, &environment), "Allocate environment");
    success(SQLSetEnvAttr(environment, SQL_ATTR_ODBC_VERSION,
                          reinterpret_cast<SQLPOINTER>(SQL_OV_ODBC3), 0), "SQL_ATTR_ODBC_VERSION");
    success(SQLAllocHandle(SQL_HANDLE_DBC, environment, &connection), "Allocate connection");
    std::string text = connection_string;
    success(SQLDriverConnect(connection, nullptr, reinterpret_cast<SQLCHAR*>(text.data()), SQL_NTS,
                             nullptr, 0, nullptr, SQL_DRIVER_NOPROMPT), "SQLDriverConnect");
    success(SQLAllocHandle(SQL_HANDLE_STMT, connection, &statement), "Allocate statement");

    for (const std::string mode : {"complete", "mixed", "zero", "legacy", "mismatch",
                                   "failure", "throttled"}) {
        std::string sql = "select " + mode;
        success(SQLExecDirect(statement, reinterpret_cast<SQLCHAR*>(sql.data()), SQL_NTS), sql);
        if (mode == "legacy" || mode == "mismatch") {
            describe(statement, 1, SQL_DECIMAL, 12, 2, SQL_NULLABLE);
            describe(statement, 2, SQL_VARCHAR, 20, 0, SQL_NULLABLE);
        } else if (mode == "zero") {
            describe(statement, 1, SQL_VARCHAR, 255, 0, SQL_NO_NULLS);
            describe(statement, 2, SQL_VARCHAR, 20, 0, SQL_NO_NULLS);
        } else {
            describe(statement, 1, SQL_DECIMAL, 12, 0, SQL_NO_NULLS);
            if (mode == "complete") {
                describe(statement, 2, SQL_VARCHAR, 20, 0, SQL_NULLABLE);
            } else if (mode == "failure") {
                describe(statement, 2, SQL_DECIMAL, 38, 0, SQL_NULLABLE_UNKNOWN);
            } else {
                describe(statement, 2, SQL_DECIMAL, 20, 0, SQL_NULLABLE);
            }
        }
        success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt");
    }

    for (const std::string mode : {"complete", "mixed", "zero", "legacy", "mismatch",
                                   "failure", "throttled"}) {
        std::string sql = "update metadata_case set value=1 returning " + mode;
        success(SQLExecDirect(statement, reinterpret_cast<SQLCHAR*>(sql.data()), SQL_NTS), sql);
        if (mode == "legacy" || mode == "mismatch") {
            describe(statement, 1, SQL_INTEGER, 10, 0, SQL_NULLABLE);
            describe(statement, 2, SQL_VARCHAR, 255, 0, SQL_NULLABLE);
        } else if (mode == "zero") {
            describe(statement, 1, SQL_INTEGER, 10, 0, SQL_NO_NULLS);
            describe(statement, 2, SQL_VARCHAR, 20, 0, SQL_NO_NULLS);
        } else {
            describe(statement, 1, SQL_DECIMAL, 12, 0, SQL_NO_NULLS);
            if (mode == "complete") {
                describe(statement, 2, SQL_VARCHAR, 20, 0, SQL_NULLABLE);
            } else if (mode == "failure") {
                describe(statement, 2, SQL_DECIMAL, 38, 0, SQL_NULLABLE_UNKNOWN);
            } else {
                describe(statement, 2, SQL_DECIMAL, 20, 0, SQL_NULLABLE);
            }
        }
        success(SQLFreeStmt(statement, SQL_CLOSE), "SQLFreeStmt");
    }

    SQLFreeHandle(SQL_HANDLE_STMT, statement);
    SQLDisconnect(connection);
    SQLFreeHandle(SQL_HANDLE_DBC, connection);
    SQLFreeHandle(SQL_HANDLE_ENV, environment);
}

void expect_calls(const std::vector<std::string>& calls, const std::string& result_id,
                  const std::string& attribute, int column, int expected) {
    const std::string line = "column " + result_id + " " + attribute + " " +
                             std::to_string(column);
    require(std::count(calls.begin(), calls.end(), line) == expected,
            "Unexpected request count for " + line);
}

}  // namespace

int main(int argc, char** argv) {
    try {
        require(argc == 2, "Usage: ojp_odbc_column_metadata_test <fake server executable>");
        FakeServerProcess server(argv[1]);
        run(server.connection_string("jdbc:h2:mem:column_metadata"));
        const auto calls = server.finish();
        for (const std::string mode : {"complete", "mixed", "zero", "legacy", "mismatch",
                                       "failure", "throttled"}) {
            for (int column = 1; column <= 2; ++column) {
                for (const std::string attribute : {"ColumnType", "Precision", "Scale", "Nullable"}) {
                    int expected = mode == "legacy" || mode == "mismatch" ? 1 : 0;
                    if ((mode == "mixed" || mode == "failure" || mode == "throttled") && column == 2 &&
                        (attribute == "Precision" || attribute == "Nullable")) {
                        expected = mode == "throttled" ? 2 : 1;
                    }
                    if (mode == "zero" && column == 2 && attribute != "Nullable") {
                        expected = 1;
                    }
                    expect_calls(calls, "query-select " + mode, attribute, column, expected);
                    const int update_expected =
                        mode == "legacy" || mode == "mismatch" ? 0 : expected;
                    const std::string update_id =
                        "update-update metadata_case set value=1 returning " + mode;
                    expect_calls(calls, update_id, attribute, column, update_expected);
                    if (update_expected > 0) {
                        const std::string line = "column " + update_id + " " + attribute + " " +
                                                 std::to_string(column);
                        const auto last_call = std::find(calls.rbegin(), calls.rend(), line).base();
                        const auto closed = std::find(calls.begin(), calls.end(),
                                                      "closeResultSet " + update_id);
                        require(closed != calls.end() && last_call <= closed,
                                "Metadata request occurred after result set was closed");
                    }
                }
            }
        }
        std::cout << "Column metadata tests passed\n";
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
