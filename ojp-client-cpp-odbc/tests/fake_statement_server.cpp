// Fake OJP server used by the driver unit tests. It runs in its own process because on Windows
// gRPC is linked statically: two gRPC copies (test executable and ojp_odbc.dll) cannot coexist
// in one process.
//
// Protocol on stdout: the first line is "PORT <port>"; every handled call is then reported as
// one line, so the test can verify the requests after the server exits. The server exits when
// a session is terminated (SQLDisconnect) or after kIdleLimit.
#include "StatementService.grpc.pb.h"

#include <grpcpp/grpcpp.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <iostream>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

namespace proto = com::openjproxy::grpc;
using Clock = std::chrono::steady_clock;

constexpr auto kIdleLimit = std::chrono::seconds(60);

std::string describe(const proto::ParameterValue& value) {
    switch (value.value_case()) {
        case proto::ParameterValue::kIntValue: return std::to_string(value.int_value());
        case proto::ParameterValue::kLongValue: return std::to_string(value.long_value());
        case proto::ParameterValue::kDoubleValue: return std::to_string(value.double_value());
        case proto::ParameterValue::kStringValue: return "'" + value.string_value() + "'";
        default: return std::string("<other>");
    }
}

void populate_query(const std::string& sql, proto::OpQueryResultProto* query) {
    query->add_labels("first");
    query->add_labels("second");
    if (sql.find("legacy") != std::string::npos) {
        return;
    }
    auto* first = query->add_column_metadata();
    first->set_jdbc_type(3);
    first->set_precision(12);
    first->set_scale(0);
    first->set_nullable(0);
    if (sql.find("zero") != std::string::npos) {
        first->set_jdbc_type(0);
        first->set_precision(0);
    }
    if (sql.find("mismatch") != std::string::npos) {
        return;
    }
    auto* second = query->add_column_metadata();
    if (sql.find("complete") != std::string::npos) {
        second->set_jdbc_type(12);
        second->set_precision(20);
        second->set_scale(0);
        second->set_nullable(1);
    } else if (sql.find("zero") != std::string::npos) {
        second->set_nullable(0);
    } else {
        second->set_jdbc_type(3);
        second->set_scale(0);
    }
}

class FakeStatementService final : public proto::StatementService::Service {
public:
    grpc::Status connect(grpc::ServerContext*, const proto::ConnectionDetails* request,
                         proto::SessionInfo* response) override {
        report("connect " + request->url());
        fail_transactions_ = request->url().find("autocommit_failures") != std::string::npos;
        transport_failure_ = request->url().find("autocommit_transport") != std::string::npos;
        response->set_connhash("fake-server");
        return grpc::Status::OK;
    }

    grpc::Status startTransaction(grpc::ServerContext* context, const proto::SessionInfo* request,
                                   proto::SessionInfo* response) override {
        report("startTransaction " + request->sessionuuid());
        if (fail_transactions_ && !start_failed_) {
            start_failed_ = true;
            return sql_error(context, "40001", "start transaction rejected", 701);
        }
        response->CopyFrom(*request);
        response->set_sessionuuid("autocommit-session");
        response->mutable_transactioninfo()->set_transactionstatus(proto::TRX_ACTIVE);
        return grpc::Status::OK;
    }

    grpc::Status commitTransaction(grpc::ServerContext* context, const proto::SessionInfo* request,
                                    proto::SessionInfo* response) override {
        report("commitTransaction " + request->sessionuuid());
        if (fail_transactions_ && !commit_failed_) {
            commit_failed_ = true;
            return sql_error(context, "40001", "commit rejected", 702);
        }
        response->CopyFrom(*request);
        response->mutable_transactioninfo()->set_transactionstatus(proto::TRX_COMMITED);
        return grpc::Status::OK;
    }

    grpc::Status rollbackTransaction(grpc::ServerContext* context, const proto::SessionInfo* request,
                                      proto::SessionInfo* response) override {
        report("rollbackTransaction " + request->sessionuuid());
        if (fail_transactions_ && !rollback_failed_) {
            rollback_failed_ = true;
            return sql_error(context, "40001", "rollback rejected", 703);
        }
        response->CopyFrom(*request);
        response->mutable_transactioninfo()->set_transactionstatus(proto::TRX_ROLLBACK);
        return grpc::Status::OK;
    }

    // SQL containing "slow" blocks until the client cancels the call or its deadline expires.
    grpc::Status executeUpdate(grpc::ServerContext* context, const proto::StatementRequest* request,
                               proto::OpResult* response) override {
        for (const auto& property : request->properties()) {
            if (property.key() == "PREPARED_STATEMENT_ADD_BATCH_FLAG" && property.bool_value()) {
                return add_batch(context, *request, response);
            }
        }
        // The update-result-set request returns the first result set or the update count; the
        // fake server never has a result set, so it answers with the update count.
        const bool update_result_set = std::any_of(
            request->properties().begin(), request->properties().end(), [](const auto& property) {
                return property.key() == "STATEMENT_EXECUTE_UPDATE_RESULT_SET_KEY" &&
                       property.bool_value();
            });
        report((update_result_set ? "executeUpdateResultSet " : "executeUpdate ") + request->sql());
        if (request->parameters_size() > 0) {
            std::string line = "parameters " + request->sql() + ":";
            for (const auto& parameter : request->parameters()) {
                line += " " + std::to_string(parameter.index()) + "=" +
                    (parameter.values_size() > 0 ? describe(parameter.values(0)) : "<none>");
            }
            report(line);
        }
        if (request->sql().find("slow") != std::string::npos) {
            const auto limit = Clock::now() + std::chrono::seconds(10);
            while (!context->IsCancelled() && Clock::now() < limit) {
                std::this_thread::sleep_for(std::chrono::milliseconds(10));
            }
            if (context->IsCancelled()) {
                report("cancelled " + request->sql());
                return grpc::Status(grpc::StatusCode::CANCELLED, "cancelled by client");
            }
        }
        if (update_result_set && request->sql().find("metadata_case") != std::string::npos) {
            if (request->sql().find("throttled") != std::string::npos) {
                throttled_.store(false);
            }
            response->set_flag("UPDATE_RESULT_SET");
            response->set_uuid("update-" + request->sql());
            return grpc::Status::OK;
        }
        response->set_type(proto::INTEGER);
        response->set_int_value(1);
        return grpc::Status::OK;
    }

    grpc::Status executeQuery(grpc::ServerContext*, const proto::StatementRequest* request,
                              grpc::ServerWriter<proto::OpResult>* writer) override {
        const std::string sql = request->sql();
        report("executeQuery " + sql);
        proto::OpResult result;
        auto* query = result.mutable_query_result();
        query->set_resultsetuuid("query-" + sql);
        populate_query(sql, query);
        writer->Write(result);
        return grpc::Status::OK;
    }

    // DatabaseMetaData calls (getMetaData().getX(...)) are reported as "metadata X p1|p2|...",
    // with NULL parameters as "<null>" and string arrays as "[a,b]", and answered with a result
    // set in the JDBC shape.
    grpc::Status callResource(grpc::ServerContext* context, const proto::CallResourceRequest* request,
                              proto::CallResourceResponse* response) override {
        if (request->resourcetype() == proto::RES_CONNECTION &&
            request->target().calltype() == proto::CALL_SET &&
            request->target().resourcename() == "AutoCommit") {
            report("setAutoCommit " + request->session().sessionuuid());
            if (request->session().sessionuuid() != "autocommit-session" ||
                request->target().params_size() != 1 ||
                request->target().params(0).value_case() != proto::ParameterValue::kBoolValue ||
                !request->target().params(0).bool_value()) {
                return sql_error(context, "HY000", "invalid autocommit request", 704);
            }
            if (transport_failure_) {
                return grpc::Status(grpc::StatusCode::UNAVAILABLE, "transaction owner unavailable");
            }
            if (fail_transactions_ && !enable_failed_) {
                enable_failed_ = true;
                return sql_error(context, "40001", "autocommit commit rejected", 705);
            }
            response->mutable_session()->CopyFrom(request->session());
            return grpc::Status::OK;
        }
        if (request->resourcetype() == proto::RES_RESULT_SET &&
            request->target().calltype() == proto::CALL_CLOSE) {
            report("closeResultSet " + request->resourceuuid());
            return grpc::Status::OK;
        }
        if (request->resourcetype() == proto::RES_RESULT_SET &&
            request->target().resourcename() == "MetaData" &&
            request->target().has_nextcall()) {
            const auto& call = request->target().nextcall();
            const int column = call.params(0).int_value();
            const std::string id = request->resourceuuid();
            report("column " + id + " " + call.resourcename() + " " + std::to_string(column));
            if (id.find("throttled") != std::string::npos && !throttled_.exchange(true)) {
                return grpc::Status(grpc::StatusCode::RESOURCE_EXHAUSTED, "throttled");
            }
            if (id.find("failure") != std::string::npos && call.resourcename() == "Nullable") {
                return grpc::Status(grpc::StatusCode::INTERNAL, "metadata unavailable");
            }
            int value = 0;
            if (call.resourcename() == "ColumnType") {
                value = column == 1 ? 3 : 12;
            } else if (call.resourcename() == "Precision") {
                value = column == 1 ? 12 : 20;
            } else if (call.resourcename() == "Scale") {
                value = 2;
            } else if (call.resourcename() == "Nullable") {
                value = 1;
            }
            response->add_values()->set_int_value(value);
            return grpc::Status::OK;
        }
        if (request->resourcetype() == proto::RES_CONNECTION &&
            request->target().calltype() == proto::CALL_PREPARE) {
            return prepare_call(*request, response);
        }
        if (request->resourcetype() == proto::RES_CALLABLE_STATEMENT) {
            return call_callable(context, *request, response);
        }
        if (request->resourcetype() == proto::RES_PREPARED_STATEMENT) {
            return call_prepared(context, *request, response);
        }
        if (request->target().resourcename() != "MetaData" || !request->target().has_nextcall()) {
            return grpc::Status(grpc::StatusCode::UNIMPLEMENTED, "unsupported resource call");
        }
        const auto& call = request->target().nextcall();
        std::string parameters;
        for (const auto& parameter : call.params()) {
            if (!parameters.empty()) {
                parameters += "|";
            }
            if (parameter.value_case() == proto::ParameterValue::kStringValue) {
                parameters += parameter.string_value();
            } else if (parameter.value_case() == proto::ParameterValue::kStringArrayValue) {
                std::string values;
                for (const auto& value : parameter.string_array_value().values()) {
                    values += (values.empty() ? "" : ",") + value;
                }
                parameters += "[" + values + "]";
            } else {
                parameters += "<null>";
            }
        }
        report("metadata " + call.resourcename() + " " + parameters);
        std::lock_guard<std::mutex> lock(mutex_);
        pending_metadata_ = call.resourcename();
        response->add_values()->set_string_value("rs-" + call.resourcename());
        return grpc::Status::OK;
    }

    // Returns the rows of the last metadata call on the first fetch.
    grpc::Status fetchNextRows(grpc::ServerContext*, const proto::ResultSetFetchRequest* request,
                               proto::OpResult* response) override {
        if (request->resultsetuuid().rfind("update-", 0) == 0) {
            auto* query = response->mutable_query_result();
            populate_query(request->resultsetuuid(), query);
            auto* row = query->add_rows();
            row->add_columns()->set_int_value(123);
            row->add_columns()->set_string_value("example");
            response->set_flag("RESULT_SET_LAST_BLOCK");
            return grpc::Status::OK;
        }
        std::string method;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            method.swap(pending_metadata_);
        }
        if (method.empty() && request->resultsetuuid() == "rs-Tables") {
            return grpc::Status(grpc::StatusCode::FAILED_PRECONDITION, "result set is closed");
        }
        auto* result = response->mutable_query_result();
        auto add_row = [result](std::initializer_list<proto::ParameterValue> values) {
            auto* row = result->add_rows();
            for (const auto& value : values) {
                *row->add_columns() = value;
            }
        };
        auto text = [](const char* value) {
            proto::ParameterValue parameter;
            if (value == nullptr) {
                parameter.set_is_null(true);
            } else {
                parameter.set_string_value(value);
            }
            return parameter;
        };
        auto number = [](int value) {
            proto::ParameterValue parameter;
            parameter.set_int_value(value);
            return parameter;
        };
        if (method == "CallableRows") {
            result->add_labels("total");
            add_row({number(12)});
        } else if (method.rfind("BatchRows", 0) == 0) {
            result->add_labels("value");
            add_row({number(std::stoi(method.substr(9)))});
        } else if (method == "Catalogs") {
            result->add_labels("TABLE_CAT");
            add_row({text("db")});
        } else if (method == "Schemas") {
            result->add_labels("TABLE_SCHEM");
            result->add_labels("TABLE_CATALOG");
            add_row({text("dbo"), text("db")});
        } else if (method == "TableTypes") {
            result->add_labels("TABLE_TYPE");
            add_row({text("TABLE")});
        } else if (method == "TypeInfo") {
            result->add_labels("TYPE_NAME");
            result->add_labels("DATA_TYPE");
            add_row({text("vendor_type"), text("-104")});
            add_row({text("integer"), text("4")});
            add_row({text("varchar"), number(12)});
        } else if (method == "Tables") {
            response->set_flag("RESULT_SET_LAST_BLOCK");
            for (const char* label : {"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "TABLE_TYPE",
                                      "REMARKS", "TYPE_CAT"}) {
                result->add_labels(label);
            }
            add_row({text("db"), text("dbo"), text("items"), text("TABLE"), text(nullptr),
                     text(nullptr)});
        } else if (method == "Procedures") {
            for (const char* label : {"PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME",
                                      "RESERVED1", "RESERVED2", "RESERVED3", "REMARKS",
                                      "PROCEDURE_TYPE", "SPECIFIC_NAME"}) {
                result->add_labels(label);
            }
            add_row({text("db"), text("dbo"), text("add_values;1"), text(nullptr), text(nullptr),
                     text(nullptr), text(nullptr), number(2), text("add_values")});
        } else if (method == "ProcedureColumns") {
            for (const char* label : {"PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME",
                                      "COLUMN_NAME", "COLUMN_TYPE", "DATA_TYPE", "TYPE_NAME",
                                      "PRECISION", "LENGTH", "SCALE", "RADIX", "NULLABLE",
                                      "REMARKS", "COLUMN_DEF", "SQL_DATA_TYPE",
                                      "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH",
                                      "ORDINAL_POSITION", "IS_NULLABLE", "SPECIFIC_NAME"}) {
                result->add_labels(label);
            }
            const struct {
                const char* name;
                int column_type;
                int ordinal;
            } parameters[] = {{"@RETURN_VALUE", 5, 0}, {"@a", 1, 1}, {"@r", 2, 2}};
            for (const auto& parameter : parameters) {
                add_row({text("db"), text("dbo"), text("add_values;1"), text(parameter.name),
                         number(parameter.column_type), number(4), text("int"), number(10),
                         number(4), number(0), number(10), number(1), text(nullptr),
                         text(nullptr), number(4), text(nullptr), text(nullptr),
                         number(parameter.ordinal), text("YES"), text("add_values")});
            }
        }
        return grpc::Status::OK;
    }

    grpc::Status terminateSession(grpc::ServerContext*, const proto::SessionInfo*,
                                  proto::SessionTerminationStatus* response) override {
        report("terminateSession");
        response->set_terminated(true);
        {
            std::lock_guard<std::mutex> lock(mutex_);
            terminated_ = true;
        }
        terminated_cv_.notify_all();
        return grpc::Status::OK;
    }

    // PreparedStatement.addBatch: the first row creates the statement "ps-<n>" and binds the
    // session, as the OJP server does. A row whose first parameter is 98 fails to bind.
    grpc::Status add_batch(grpc::ServerContext* context, const proto::StatementRequest& request,
                           proto::OpResult* response) {
        const int id = request.parameters_size() > 0 && request.parameters(0).values_size() > 0
            ? request.parameters(0).values(0).int_value() : 0;
        report("addBatch " + request.sql() + " " +
               (request.statementuuid().empty() ? "<new>" : request.statementuuid()) + " " +
               std::to_string(id));
        if (id == 98) {
            return sql_error(context, "22018", "invalid character value for cast", 245);
        }
        std::lock_guard<std::mutex> lock(mutex_);
        std::string uuid = request.statementuuid();
        if (uuid.empty()) {
            uuid = "ps-" + std::to_string(++prepared_count_);
            batches_[uuid].sql = request.sql();
        } else if (batches_.find(uuid) == batches_.end()) {
            return grpc::Status(grpc::StatusCode::NOT_FOUND, "unknown prepared statement");
        }
        batches_[uuid].ids.push_back(id);
        response->mutable_session()->CopyFrom(request.session());
        response->mutable_session()->set_sessionuuid("batch-session");
        response->set_type(proto::UUID_STRING);
        response->set_uuid_value(uuid);
        return grpc::Status::OK;
    }

    // executeBatch fails when a row has the id 99, without the update counts, as the OJP server
    // reports a BatchUpdateException. SQL containing "noinfo" answers SUCCESS_NO_INFO for every row
    // and SQL containing "slow" blocks until the client cancels the call or its deadline expires.
    grpc::Status call_prepared(grpc::ServerContext* context, const proto::CallResourceRequest& request,
                               proto::CallResourceResponse* response) {
        const auto& target = request.target();
        Batch batch;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            const auto found = batches_.find(request.resourceuuid());
            if (found == batches_.end()) {
                return grpc::Status(grpc::StatusCode::NOT_FOUND, "unknown prepared statement");
            }
            batch = found->second;
            if (target.calltype() == proto::CALL_CLOSE) {
                batches_.erase(found);
            }
        }
        if (target.calltype() == proto::CALL_CLOSE) {
            report("closePreparedStatement " + request.resourceuuid());
            return grpc::Status::OK;
        }
        if (target.calltype() == proto::CALL_CANCEL) {
            report("cancelPreparedStatement " + request.resourceuuid());
            return grpc::Status::OK;
        }
        if (target.calltype() != proto::CALL_EXECUTE || target.resourcename() != "Batch") {
            return grpc::Status(grpc::StatusCode::UNIMPLEMENTED, "unsupported prepared statement call");
        }
        report("executeBatch " + request.resourceuuid() + " " + std::to_string(batch.ids.size()));
        if (batch.sql.find("slow") != std::string::npos) {
            const auto limit = Clock::now() + std::chrono::seconds(10);
            while (!context->IsCancelled() && Clock::now() < limit) {
                std::this_thread::sleep_for(std::chrono::milliseconds(10));
            }
            report("cancelled executeBatch " + request.resourceuuid());
            return grpc::Status(grpc::StatusCode::CANCELLED, "cancelled by client");
        }
        if (std::find(batch.ids.begin(), batch.ids.end(), 99) != batch.ids.end()) {
            return sql_error(context, "23000", "duplicate key", 2627);
        }
        const bool no_info = batch.sql.find("noinfo") != std::string::npos;
        auto* counts = response->add_values()->mutable_int_array_value();
        for (std::size_t row = 0; row < batch.ids.size(); ++row) {
            counts->add_values(no_info ? -2 : 1);
        }
        return grpc::Status::OK;
    }

    // Reports a SQLException the way the OJP server does (SqlErrorResponse trailer).
    static grpc::Status sql_error(grpc::ServerContext* context, const std::string& state,
                                  const std::string& reason, int vendor_code) {
        proto::SqlErrorResponse error;
        error.set_sqlstate(state);
        error.set_reason(reason);
        error.set_vendorcode(vendor_code);
        context->AddTrailingMetadata("sqlerrorresponse-bin", error.SerializeAsString());
        return grpc::Status(grpc::StatusCode::INTERNAL, reason);
    }

    // Simulates "{? = CALL add_values(?, ?)}": the return value is 42 and the INPUT_OUTPUT
    // parameter 3 becomes parameter 2 + parameter 3. SQL containing "rows" also returns a result set.
    grpc::Status prepare_call(const proto::CallResourceRequest& request,
                              proto::CallResourceResponse* response) {
        if (request.target().resourcename() != "Call" || request.target().params_size() != 1) {
            return grpc::Status(grpc::StatusCode::INVALID_ARGUMENT, "unexpected prepareCall");
        }
        report("prepareCall " + request.target().params(0).string_value());
        std::lock_guard<std::mutex> lock(mutex_);
        callable_sql_ = request.target().params(0).string_value();
        callable_values_.clear();
        batch_position_ = 0;
        response->add_values()->set_string_value("cs-1");
        return grpc::Status::OK;
    }

    // A batch (SQL containing ';' or a call to a "multi" procedure) yields, in order: update
    // count 3, a result set with value 1, update count 5 and a result set with value 2.
    struct BatchResult {
        bool result_set;
        int value;
    };
    static constexpr BatchResult kBatchResults[] = {{false, 3}, {true, 1}, {false, 5}, {true, 2}};
    static constexpr std::size_t kBatchResultCount = sizeof(kBatchResults) / sizeof(BatchResult);

    bool is_batch() const {
        return callable_sql_.find(';') != std::string::npos ||
            callable_sql_.find("multi") != std::string::npos;
    }

    bool batch_has_result_set() const {
        return batch_position_ < kBatchResultCount && kBatchResults[batch_position_].result_set;
    }

    // SQL containing "slow" blocks the execution until the client cancels the call or its deadline
    // expires; CALL_CANCEL is reported as "cancelCallable".
    grpc::Status call_callable(grpc::ServerContext* context, const proto::CallResourceRequest& request,
                               proto::CallResourceResponse* response) {
        const auto& target = request.target();
        if (request.resourceuuid() != "cs-1") {
            return grpc::Status(grpc::StatusCode::NOT_FOUND, "unknown callable statement");
        }
        if (target.calltype() == proto::CALL_CANCEL) {
            report("cancelCallable");
            return grpc::Status::OK;
        }
        bool slow = false;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            slow = callable_sql_.find("slow") != std::string::npos;
        }
        if (slow && target.calltype() == proto::CALL_EXECUTE) {
            report("callable execute slow");
            const auto limit = Clock::now() + std::chrono::seconds(10);
            while (!context->IsCancelled() && Clock::now() < limit) {
                std::this_thread::sleep_for(std::chrono::milliseconds(10));
            }
            report("cancelled callable execute");
            return grpc::Status(grpc::StatusCode::CANCELLED, "cancelled by client");
        }
        std::string line = "callable " + target.resourcename();
        for (const auto& parameter : target.params()) {
            line += " " + describe(parameter);
        }
        report(target.calltype() == proto::CALL_CLOSE ? "closeCallable" : line);
        std::lock_guard<std::mutex> lock(mutex_);
        switch (target.calltype()) {
            case proto::CALL_SET:
                if (target.resourcename() == "Object") {
                    callable_values_[target.params(0).int_value()] = target.params(1).int_value();
                }
                return grpc::Status::OK;
            case proto::CALL_REGISTER:
            case proto::CALL_CLOSE:
                return grpc::Status::OK;
            case proto::CALL_EXECUTE: {
                if (is_batch()) {
                    response->add_values()->set_bool_value(batch_has_result_set());
                    return grpc::Status::OK;
                }
                const bool rows = callable_sql_.find("rows") != std::string::npos;
                callable_values_[3] += callable_values_[2];
                callable_values_[1] = 42;
                if (rows) {
                    pending_metadata_ = "CallableRows";
                }
                response->add_values()->set_bool_value(rows);
                return grpc::Status::OK;
            }
            case proto::CALL_GET:
                if (is_batch() && target.resourcename() == "ResultSet") {
                    const int value = kBatchResults[batch_position_].value;
                    pending_metadata_ = "BatchRows" + std::to_string(value);
                    response->add_values()->set_string_value("rs-batch-" + std::to_string(value));
                } else if (is_batch() && target.resourcename() == "UpdateCount") {
                    response->add_values()->set_int_value(
                        batch_position_ < kBatchResultCount && !batch_has_result_set()
                            ? kBatchResults[batch_position_].value : -1);
                } else if (is_batch() && target.resourcename() == "MoreResults") {
                    if (batch_position_ < kBatchResultCount) {
                        ++batch_position_;
                    }
                    response->add_values()->set_bool_value(batch_has_result_set());
                } else if (target.resourcename() == "ResultSet") {
                    response->add_values()->set_string_value("rs-callable");
                } else if (target.resourcename() == "UpdateCount") {
                    response->add_values()->set_int_value(-1);
                } else if (target.resourcename() == "Object") {
                    response->add_values()->set_int_value(callable_values_[target.params(0).int_value()]);
                }
                return grpc::Status::OK;
            default:
                return grpc::Status(grpc::StatusCode::UNIMPLEMENTED, "unsupported callable call");
        }
    }

    void wait_for_termination() {
        std::unique_lock<std::mutex> lock(mutex_);
        terminated_cv_.wait_for(lock, kIdleLimit, [this]() { return terminated_; });
    }

    void report(const std::string& line) {
        std::lock_guard<std::mutex> lock(mutex_);
        std::cout << line << std::endl;
    }

private:
    std::mutex mutex_;
    std::condition_variable terminated_cv_;
    bool terminated_ = false;
    bool fail_transactions_ = false;
    bool transport_failure_ = false;
    bool start_failed_ = false;
    bool commit_failed_ = false;
    bool rollback_failed_ = false;
    bool enable_failed_ = false;
    std::atomic<bool> throttled_{false};
    std::string pending_metadata_;
    std::string callable_sql_;
    std::map<int, int> callable_values_;
    std::size_t batch_position_ = 0;
    struct Batch {
        std::string sql;
        std::vector<int> ids;
    };
    std::map<std::string, Batch> batches_;
    int prepared_count_ = 0;
};

}  // namespace

int main() {
    FakeStatementService service;
    grpc::ServerBuilder builder;
    int port = 0;
    builder.AddListeningPort("127.0.0.1:0", grpc::InsecureServerCredentials(), &port);
    builder.RegisterService(&service);
    auto server = builder.BuildAndStart();
    if (server == nullptr || port == 0) {
        std::cerr << "Could not start the fake OJP server\n";
        return 1;
    }
    service.report("PORT " + std::to_string(port));
    service.wait_for_termination();
    server->Shutdown(std::chrono::system_clock::now() + std::chrono::seconds(2));
    return 0;
}
