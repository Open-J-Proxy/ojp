#include <sql.h>
#include <sqlext.h>

#include "ojp_odbc_xa.h"

#include <cstring>
#include <iostream>

int main() {
    SQLHENV environment = SQL_NULL_HENV;
    SQLHDBC connection = SQL_NULL_HDBC;
    char version[32] = {};
    SQLSMALLINT length = 0;
    if (!SQL_SUCCEEDED(SQLAllocHandle(SQL_HANDLE_ENV, SQL_NULL_HANDLE, &environment)) ||
        !SQL_SUCCEEDED(SQLAllocHandle(SQL_HANDLE_DBC, environment, &connection)) ||
        !SQL_SUCCEEDED(SQLGetInfo(connection, SQL_DRIVER_VER, version, sizeof(version), &length)) ||
        std::strcmp(version, OJP_EXPECTED_DRIVER_VERSION) != 0 ||
        !SQL_SUCCEEDED(SQLFreeHandle(SQL_HANDLE_DBC, connection)) ||
        !SQL_SUCCEEDED(SQLFreeHandle(SQL_HANDLE_ENV, environment))) {
        std::cerr << "Driver version smoke test failed: " << version << '\n';
        return 1;
    }
    // Ensure the additional XA API is linkable too.
    if (OjpXAStart(SQL_NULL_HDBC, nullptr, OJP_XA_TMNOFLAGS) != SQL_INVALID_HANDLE) {
        std::cerr << "XA API smoke test failed\n";
        return 1;
    }
    std::cout << "ODBC driver " << version << " loaded successfully\n";
}
