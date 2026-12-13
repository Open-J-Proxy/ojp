#ifndef OJP_TEST_CONNECTION_SUITE_H
#define OJP_TEST_CONNECTION_SUITE_H

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif
#include <sql.h>
#include <sqlext.h>

#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <utility>
#include <vector>

namespace ojp::test {

struct DatabaseConfig {
    std::string url;
    std::string user;
    std::string password;
    std::size_t row;
};

template <typename OpenConnection>
SQLHDBC connect_to_endpoint(const std::string& expected, OpenConnection open) {
    // The driver uses round-robin selection even when load-aware routing is disabled.
    for (int attempt = 0; attempt < 2; ++attempt) {
        SQLHDBC connection = open();
        SQLCHAR server[1024] = {};
        const SQLRETURN result = SQLGetInfo(connection, SQL_SERVER_NAME, server,
                                            sizeof(server), nullptr);
        if (result == SQL_SUCCESS &&
            std::string(reinterpret_cast<const char*>(server)) == expected) {
            return connection;
        }
        SQLDisconnect(connection);
        SQLFreeHandle(SQL_HANDLE_DBC, connection);
        if (result != SQL_SUCCESS) {
            throw std::runtime_error("cannot determine selected OJP endpoint");
        }
    }
    throw std::runtime_error("cannot connect to the OJP endpoint selected for failure");
}

inline const char* scalar_query(const DatabaseConfig& config) {
    if (config.url.rfind("jdbc:oracle:", 0) == 0) {
        return "SELECT 1 FROM DUAL";
    }
    if (config.url.rfind("jdbc:db2:", 0) == 0) {
        return "VALUES 1";
    }
    return "SELECT 1";
}

inline const char* backend_label(const std::string& url) {
    const std::pair<const char*, const char*> backends[] = {
        {"jdbc:h2:", "H2"},
        {"jdbc:postgresql:", "PostgreSQL"},
        {"jdbc:mariadb:", "MariaDB"},
        {"jdbc:mysql:", "MySQL"},
        {"jdbc:sqlserver:", "SQL Server"},
        {"jdbc:oracle:", "Oracle"},
        {"jdbc:db2:", "DB2"}
    };
    for (const auto& backend : backends) {
        if (url.rfind(backend.first, 0) == 0) {
            return backend.second;
        }
    }
    return "Unknown";
}

inline std::vector<DatabaseConfig> read_connections(const std::string& path) {
    std::ifstream input(path, std::ios::binary);
    if (!input) {
        throw std::runtime_error("cannot open the database connection CSV");
    }
    enum class State { start, unquoted, quoted, closed };
    State state = State::start;
    std::vector<DatabaseConfig> connections;
    std::vector<std::string> fields;
    std::string field;
    std::size_t line = 1;
    std::size_t row = 1;
    bool nonempty = false;
    const auto invalid = [&] {
        return std::runtime_error("invalid database connection CSV at row " +
                                  std::to_string(row) + " [" +
                                  backend_label(fields.empty() ? field : fields[0]) + "]" +
                                  ": expected JDBC URL, username, and password");
    };
    const auto finish_record = [&] {
        if (nonempty) {
            fields.push_back(field);
            if (fields.size() != 3 || fields[0].empty()) {
                throw invalid();
            }
            connections.push_back({fields[0], fields[1], fields[2], row});
        }
        fields.clear();
        field.clear();
        state = State::start;
        nonempty = false;
    };
    char character;
    while (input.get(character)) {
        if (state == State::quoted) {
            if (character == '"') {
                state = State::closed;
            } else {
                field.push_back(character);
                if (character == '\n' || (character == '\r' && input.peek() != '\n')) {
                    ++line;
                }
            }
            continue;
        }
        if (character == '\n' || character == '\r') {
            if (character == '\r' && input.peek() == '\n') {
                input.get();
            }
            finish_record();
            row = ++line;
            continue;
        }
        nonempty = true;
        if (character == ',') {
            fields.push_back(field);
            field.clear();
            state = State::start;
        } else if (character == '"') {
            if (state == State::start) {
                state = State::quoted;
            } else if (state == State::closed) {
                field.push_back('"');
                state = State::quoted;
            } else {
                throw invalid();
            }
        } else {
            if (state == State::closed) {
                throw invalid();
            }
            field.push_back(character);
            state = State::unquoted;
        }
    }
    if (!input.eof()) {
        throw std::runtime_error("cannot read the database connection CSV");
    }
    if (state == State::quoted) {
        throw invalid();
    }
    finish_record();
    if (connections.empty()) {
        throw std::runtime_error("database connection CSV is empty");
    }
    return connections;
}

inline void wait_for_restart(const std::string& pid_file, long stopped_pid,
                             const std::string& connection_string,
                             const char* scalar_sql = "SELECT 1") {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(30);
    while (std::chrono::steady_clock::now() < deadline) {
        std::ifstream input(pid_file);
        long current_pid = 0;
        if (input >> current_pid && current_pid > 0 && current_pid != stopped_pid) {
            SQLHENV environment = SQL_NULL_HENV;
            SQLHDBC connection = SQL_NULL_HDBC;
            SQLHSTMT statement = SQL_NULL_HSTMT;
            bool ready = false;
            bool connected = false;
            bool cleaned = true;
            if (SQL_SUCCEEDED(SQLAllocHandle(SQL_HANDLE_ENV, SQL_NULL_HANDLE, &environment)) &&
                SQL_SUCCEEDED(SQLSetEnvAttr(environment, SQL_ATTR_ODBC_VERSION,
                    reinterpret_cast<SQLPOINTER>(SQL_OV_ODBC3), SQL_IS_INTEGER)) &&
                SQL_SUCCEEDED(SQLAllocHandle(SQL_HANDLE_DBC, environment, &connection))) {
                connected = SQL_SUCCEEDED(SQLDriverConnect(connection, nullptr,
                    reinterpret_cast<SQLCHAR*>(const_cast<char*>(connection_string.c_str())),
                    SQL_NTS, nullptr, 0, nullptr, SQL_DRIVER_NOPROMPT));
                if (connected &&
                    SQL_SUCCEEDED(SQLAllocHandle(SQL_HANDLE_STMT, connection, &statement))) {
                    SQLINTEGER value = 0;
                    SQLLEN length = 0;
                    ready = SQL_SUCCEEDED(SQLExecDirect(statement,
                                reinterpret_cast<SQLCHAR*>(const_cast<char*>(scalar_sql)),
                                SQL_NTS)) &&
                            SQL_SUCCEEDED(SQLFetch(statement)) &&
                            SQL_SUCCEEDED(SQLGetData(statement, 1, SQL_C_SLONG, &value,
                                                     sizeof(value), &length)) &&
                            length != SQL_NULL_DATA && value == 1;
                }
            }
            if (statement != SQL_NULL_HSTMT) {
                const auto result = SQLFreeHandle(SQL_HANDLE_STMT, statement);
                cleaned = SQL_SUCCEEDED(result) && cleaned;
            }
            if (connection != SQL_NULL_HDBC) {
                if (connected) {
                    const auto disconnect = SQLDisconnect(connection);
                    // A throttled termination RPC still disconnects locally; retry the probe.
                    ready = SQL_SUCCEEDED(disconnect) && ready;
                }
                const auto release = SQLFreeHandle(SQL_HANDLE_DBC, connection);
                cleaned = SQL_SUCCEEDED(release) && cleaned;
            }
            if (environment != SQL_NULL_HENV) {
                const auto result = SQLFreeHandle(SQL_HANDLE_ENV, environment);
                cleaned = SQL_SUCCEEDED(result) && cleaned;
            }
            if (!cleaned) {
                throw std::runtime_error("failed to clean up OJP restart readiness handles");
            }
            if (ready) {
                return;
            }
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    throw std::runtime_error("the stopped OJP server did not restart and become ready within 30 seconds");
}

class RowDeadline {
public:
    RowDeadline(const std::string& identity, std::chrono::milliseconds timeout)
        : watcher([this, identity, timeout] {
            std::unique_lock<std::mutex> lock(mutex);
            if (!finished.wait_for(lock, timeout, [this] { return complete; })) {
                std::cerr << identity << " exceeded its execution deadline\n"
                          << std::flush;
                std::_Exit(EXIT_FAILURE);
            }
        }) {}

    ~RowDeadline() {
        {
            std::lock_guard<std::mutex> lock(mutex);
            complete = true;
        }
        finished.notify_one();
        watcher.join();
    }

private:
    std::mutex mutex;
    std::condition_variable finished;
    bool complete = false;
    std::thread watcher;
};

template <typename Suite>
int run_connections(const std::string& path, Suite suite,
                    std::chrono::milliseconds row_timeout = std::chrono::seconds(180)) {
    // Validate the entire fixture before allocating handles or contacting any server.
    const auto connections = read_connections(path);
    for (const auto& config : connections) {
        const std::string identity = "CSV row " + std::to_string(config.row) +
                                     " [" + backend_label(config.url) + "]";
        std::cout << "Running " << identity << '\n' << std::flush;
        try {
            RowDeadline deadline(identity, row_timeout);
            const int result = suite(config);
            if (result != 0) {
                throw std::runtime_error("suite returned " + std::to_string(result));
            }
        } catch (const std::exception&) {
            // Driver diagnostics can reformat credentials, making string redaction unsafe.
            throw std::runtime_error(identity + " failed");
        } catch (...) {
            throw std::runtime_error(identity + " failed with an unknown exception");
        }
    }
    return 0;
}

}  // namespace ojp::test

#endif
