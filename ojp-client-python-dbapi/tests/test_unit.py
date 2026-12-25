import datetime
from decimal import Decimal
import io
import pickle
from contextlib import ExitStack
from concurrent.futures import ThreadPoolExecutor
import unittest
from unittest.mock import Mock, patch

import grpc
from grpc_health.v1 import health_pb2

import ojp
import ojp.dbapi as dbapi_module
from ojp import _admission
from ojp._proto import StatementService_pb2 as pb
from ojp._values import parameter, decode, decode_column
from ojp.dbapi import (
    _CONNECTION_CACHE, _CONNECTION_CACHE_LOCK, _CONNECTION_HEALTH, _ENDPOINT_LOAD,
    _configuration, _connection_key, _sql_route, Connection, Cursor, Savepoint, _cache_connection,
    _cached_connection, _invalidate_connection,
)
from ojp.errors import from_rpc


class RPCError(grpc.RpcError):
    def __init__(self, detail=None, metadata=None):
        self.detail = detail
        self.metadata = metadata

    def trailing_metadata(self):
        if self.metadata is not None:
            return self.metadata
        if self.detail is None:
            return ()
        return (("com.openjproxy.grpc.sqlerrorresponse-bin", self.detail.SerializeToString()),)

    def code(self):
        return grpc.StatusCode.INTERNAL

    def details(self):
        return "RPC failed"


class UnavailableRPCError(grpc.RpcError):
    def code(self):
        return grpc.StatusCode.UNAVAILABLE

    def details(self):
        return "server unavailable"

    def trailing_metadata(self):
        return ()


class NotFoundRPCError(grpc.RpcError):
    def code(self):
        return grpc.StatusCode.NOT_FOUND

    def details(self):
        return "pool not found"

    def trailing_metadata(self):
        return ()


class UnitTests(unittest.TestCase):
    def test_rowid_decodes_opaque_bytes_and_rejects_invalid_base64(self):
        self.assertIn(-8, dbapi_module._SCALAR_TYPES)
        self.assertEqual(decode(pb.ParameterValue(rowid_value={"value": "AP8="})), b"\x00\xff")
        self.assertEqual(decode(pb.ParameterValue(rowid_value={"value": ""})), b"")
        self.assertEqual(decode(pb.ParameterValue(typed_value={"type_name": "jsonb", "text": "{}"})), "{}")
        self.assertEqual(decode(pb.ParameterValue(typed_value={"type_name": "vector", "data": b"\x01"})), b"\x01")
        with self.assertRaisesRegex(ojp.OperationalError, "invalid ROWID"):
            decode(pb.ParameterValue(rowid_value={"value": "!!!"}))

    def test_admission_is_shared_across_workers_and_released_after_failure(self):
        session = pb.SessionInfo(
            connHash="unit-admission-shared", maxAdmission=2, clientCount=2,
        )
        _admission.update(session)

        def contend(mode, in_transaction=False):
            with _admission.admit(session.connHash, mode, in_transaction):
                return "ran"

        with ThreadPoolExecutor(max_workers=1) as worker:
            with self.assertRaisesRegex(ValueError, "work failed"), _admission.admit(
                session.connHash, "reactive", False,
            ):
                with self.assertRaisesRegex(ojp.OperationalError, "admission limit") as error:
                    worker.submit(contend, "combined").result(timeout=1)
                self.assertEqual(error.exception.grpc_status, grpc.StatusCode.RESOURCE_EXHAUSTED)
                self.assertEqual(worker.submit(contend, "reactive", True).result(timeout=1), "ran")
                self.assertEqual(worker.submit(contend, "off").result(timeout=1), "ran")
                raise ValueError("work failed")
            self.assertEqual(worker.submit(contend, "reactive").result(timeout=1), "ran")

    def test_admission_applies_fair_share_headroom_and_gradual_recovery(self):
        session = pb.SessionInfo(
            connHash="unit-admission-aimd", maxAdmission=10, clientCount=3,
            clusterHealth="first:1059(UP);second:1059(UP);third:1059(DOWN)", observedPeak=2,
        )

        def assert_limit(mode, value):
            with ExitStack() as requests:
                for _ in range(value):
                    requests.enter_context(_admission.admit(session.connHash, mode, False))
                with self.assertRaises(ojp.OperationalError):
                    with _admission.admit(session.connHash, mode, False):
                        self.fail("a saturated budget must reject immediately")

        _admission.update(session)
        assert_limit("proactive", 7)
        assert_limit("reactive", 1)
        assert_limit("combined", 1)
        session.observedPeak = 0
        _admission.update(session)
        assert_limit("reactive", 2)
        assert_limit("combined", 2)
        _admission.update(session)
        assert_limit("reactive", 3)
        session.observedPeak = 1
        _admission.update(session)
        assert_limit("reactive", 1)
        assert_limit("combined", 1)

    def test_dbapi_contract_and_types(self):
        self.assertEqual((ojp.apilevel, ojp.threadsafety, ojp.paramstyle), ("2.0", 1, "qmark"))
        self.assertTrue(issubclass(ojp.IntegrityError, ojp.DatabaseError))
        self.assertTrue(issubclass(ojp.DatabaseError, ojp.Error))
        self.assertEqual(ojp.STRING, 12)
        self.assertEqual(ojp.BINARY, -3)
        self.assertEqual(ojp.NUMBER, 4)
        self.assertEqual(ojp.DATETIME, 93)
        self.assertEqual(ojp.ROWID, -8)
        self.assertNotEqual(ojp.NUMBER, 12)
        self.assertEqual(ojp.Date(2026, 1, 2), datetime.date(2026, 1, 2))
        self.assertEqual(ojp.Time(1, 2, 3), datetime.time(1, 2, 3))
        self.assertEqual(ojp.Timestamp(2026, 1, 2, 3, 4, 5), datetime.datetime(2026, 1, 2, 3, 4, 5))
        self.assertEqual(ojp.Binary(memoryview(b"abc")), b"abc")
        self.assertEqual(ojp.DateFromTicks(0), ojp.TimestampFromTicks(0).date())
        self.assertEqual(ojp.TimeFromTicks(0), ojp.TimestampFromTicks(0).time())

    def test_url_parsing(self):
        self.assertEqual(_configuration("jdbc:ojp[localhost:1059]_h2:mem:x", None),
                         ("jdbc:h2:mem:x", "localhost:1059"))
        self.assertEqual(_configuration("jdbc:ojp[[::1]:1059]_jdbc:h2:mem:x", "other:1060"),
                         ("jdbc:h2:mem:x", "other:1060"))
        self.assertEqual(_configuration("jdbc:ojp[localhost:1059]_h2:mem:x]_y", None),
                         ("jdbc:h2:mem:x]_y", "localhost:1059"))
        for url, endpoint in [("", None), ("h2:mem:x", None), ("jdbc:", None),
                              ("jdbc:h2:mem:x", ""), ("jdbc:h2:mem:x", "host:0"),
                              ("jdbc:h2:mem:x", "https://host:1059")]:
            with self.subTest(url=url, endpoint=endpoint), self.assertRaises(ojp.InterfaceError):
                _configuration(url, endpoint)
        with self.assertRaises(ojp.InterfaceError):
            ojp.connect("jdbc:h2:mem:x", client_certificate=b"client-cert")
        with self.assertRaises(ojp.InterfaceError):
            ojp.connect("jdbc:h2:mem:x", root_certificates="not-bytes")
        self.assertEqual(_configuration("jdbc:ojp[a:1,b:2]_h2:mem:x", None),
                         ("jdbc:h2:mem:x", "a:1,b:2"))
        with self.assertRaises(ojp.InterfaceError):
            ojp.connect("jdbc:h2:mem:x", endpoint="a:1,a:1")
        for endpoint in (123, "a:1,,b:2"):
            with self.subTest(endpoint=endpoint), self.assertRaises(ojp.InterfaceError):
                ojp.connect("jdbc:h2:mem:x", endpoint=endpoint)
        for timeout in (0, -1, float("nan"), float("inf"), True, "1"):
            with self.subTest(timeout=timeout), self.assertRaises(ojp.InterfaceError):
                ojp.connect("jdbc:h2:mem:x", timeout=timeout)

    def test_session_affinity_rejects_unconfigured_target(self):
        connection = Connection.__new__(Connection)
        connection._stubs = {"first:1059": object(), "second:1059": object()}
        connection._endpoint = "first:1059"
        session = pb.SessionInfo(
            sessionUUID="sticky-session",
            targetServer="unconfigured:1059",
        )
        with self.assertRaisesRegex(ojp.OperationalError, "unconfigured OJP endpoint"):
            connection._route_endpoint(session)
        connection._session = pb.SessionInfo()
        with self.assertRaisesRegex(ojp.OperationalError, "unconfigured OJP endpoint"):
            connection._apply_response(session, "first:1059")

    def test_unavailable_sticky_session_is_not_retried_on_another_endpoint(self):
        first = Mock()
        first.executeQuery.side_effect = UnavailableRPCError()
        second = Mock()
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._timeout = 1
        connection._session = pb.SessionInfo(
            sessionUUID="sticky-session",
            targetServer="first:1059",
        )
        connection._stubs = {"first:1059": first, "second:1059": second}
        connection._endpoints = ("first:1059", "second:1059")
        connection._endpoint = "first:1059"
        request = pb.StatementRequest(session=connection._session, sql="SELECT 1")
        with self.assertRaises(ojp.OperationalError):
            connection._invoke("executeQuery", request)
        first.executeQuery.assert_called_once_with(request, timeout=1)
        second.executeQuery.assert_not_called()

    def test_xa_start_requires_xa_connection_and_is_not_replayed(self):
        with self.assertRaisesRegex(ojp.InterfaceError, "cannot use autocommit"):
            ojp.connect("jdbc:h2:mem:unit", xa=True, autocommit=True)

        non_xa = Connection.__new__(Connection)
        non_xa._closed = False
        non_xa._is_xa = False
        with self.assertRaisesRegex(ojp.ProgrammingError, "xa=True"):
            non_xa.xa_start(ojp.Xid(1, b"unit-xid"))

        first = Mock()
        first.xaStart.side_effect = UnavailableRPCError()
        second = Mock()
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._is_xa = True
        connection._timeout = 1
        connection._session = pb.SessionInfo(
            sessionUUID="xa-session",
            targetServer="first:1059",
        )
        connection._stubs = {"first:1059": first, "second:1059": second}
        connection._endpoints = ("first:1059", "second:1059")
        connection._endpoint = "first:1059"
        connection._mark_unhealthy = Mock()

        with self.assertRaises(ojp.OperationalError):
            connection.xa_start(ojp.Xid(1, b"unit-xid"))

        first.xaStart.assert_called_once()
        second.xaStart.assert_not_called()

    def test_xa_forget_sends_xid_and_propagates_errors(self):
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._is_xa = True
        connection._session = pb.SessionInfo(sessionUUID="xa-session")
        connection._invoke = Mock(return_value=pb.XaResponse(success=True))
        xid = ojp.Xid(1, b"heuristic", b"branch")

        connection.xa_forget(xid)
        connection._invoke.assert_called_once_with("xaForget", pb.XaForgetRequest(
            session=connection._session,
            xid=pb.XidProto(formatId=1, globalTransactionId=b"heuristic", branchQualifier=b"branch"),
        ))
        connection._invoke.return_value = pb.XaResponse(success=False, message="not found")
        with self.assertRaisesRegex(ojp.OperationalError, "not found"):
            connection.xa_forget(xid)

    def test_endpoint_selection_prefers_lowest_load_and_round_robins_ties(self):
        endpoints = ("first:1059", "second:1059", "third:1059")
        with patch.dict(_ENDPOINT_LOAD, {"first:1059": 2, "second:1059": 0, "third:1059": 0},
                        clear=True), patch.object(dbapi_module, "_ENDPOINT_INDEX", 0):
            self.assertEqual(Connection._select_endpoint(endpoints), "second:1059")
            self.assertEqual(Connection._select_endpoint(endpoints), "third:1059")
            self.assertEqual(Connection._select_endpoint(endpoints), "second:1059")

    def test_endpoint_assignment_tracks_and_releases_active_connection_load(self):
        connection = Connection.__new__(Connection)
        connection._endpoint = "first:1059"
        connection._endpoint_load_acquired = True
        connection._stubs = {"first:1059": object(), "second:1059": object()}
        connection._channels = {"first:1059": object(), "second:1059": object()}
        with patch.dict(_ENDPOINT_LOAD, {"first:1059": 1}, clear=True):
            connection._set_endpoint("second:1059")
            self.assertEqual(_ENDPOINT_LOAD["first:1059"], 0)
            self.assertEqual(_ENDPOINT_LOAD["second:1059"], 1)
            connection._release_endpoint()
            self.assertEqual(_ENDPOINT_LOAD["second:1059"], 0)
            self.assertFalse(connection._endpoint_load_acquired)

    def test_cluster_health_reports_all_healthy_and_down_nodes(self):
        connection = Connection.__new__(Connection)
        connection._endpoints = ("first:1059", "second:1059", "third:1059")
        connection._healthy_endpoints = connection._endpoints
        self.assertEqual(
            connection._cluster_health(),
            "first:1059(UP);second:1059(UP);third:1059(UP)",
        )
        connection._healthy_endpoints = ("first:1059", "third:1059")
        self.assertEqual(
            connection._cluster_health(),
            "first:1059(UP);second:1059(DOWN);third:1059(UP)",
        )
        connection._healthy_endpoints = ()
        self.assertEqual(
            connection._cluster_health(),
            "first:1059(DOWN);second:1059(DOWN);third:1059(DOWN)",
        )

    def test_health_probe_detects_node_recovery(self):
        connection = Connection.__new__(Connection)
        first_channel, second_channel = object(), object()
        connection._channels = {"first:1059": first_channel, "second:1059": second_channel}
        connection._timeout = 1
        first = Mock()
        second = Mock()
        first.Check.return_value = Mock(status=health_pb2.HealthCheckResponse.SERVING)
        second.Check.side_effect = [
            NotFoundRPCError(),
            Mock(status=health_pb2.HealthCheckResponse.SERVING),
        ]
        stubs = {first_channel: first, second_channel: second}
        with patch.object(dbapi_module.health_pb2_grpc, "HealthStub",
                          side_effect=lambda channel: stubs[channel]):
            connection._healthy_endpoints = connection._probe_endpoints()
            self.assertEqual(connection._healthy_endpoints, ("first:1059",))
            connection._healthy_endpoints = connection._probe_endpoints()
        self.assertEqual(connection._healthy_endpoints, ("first:1059", "second:1059"))
        self.assertEqual(second.Check.call_count, 2)

    def test_connect_initializes_each_healthy_server_with_same_pool_identity(self):
        first = Mock()
        second = Mock()
        first.connect.return_value = pb.SessionInfo(connHash="shared-hash")
        second.connect.return_value = pb.SessionInfo(connHash="shared-hash")
        connection = Connection.__new__(Connection)
        connection._endpoints = ("first:1059", "second:1059")
        connection._healthy_endpoints = connection._endpoints
        connection._endpoint = "first:1059"
        connection._endpoint_load_acquired = False
        connection._stubs = {"first:1059": first, "second:1059": second}
        connection._channels = {"first:1059": object(), "second:1059": object()}
        connection._session = pb.SessionInfo()
        connection._timeout = 1
        details = pb.ConnectionDetails(
            url="jdbc:h2:mem:cluster", serverEndpoints=connection._endpoints,
        )
        connection._connect_cluster(details)
        self.assertEqual(connection._session.connHash, "shared-hash")
        for stub in (first, second):
            stub.connect.assert_called_once()
            request = stub.connect.call_args.args[0]
            self.assertEqual(request.serverEndpoints, ["first:1059", "second:1059"])
            self.assertEqual(
                request.clusterHealth, "first:1059(UP);second:1059(UP)",
            )

    def test_conn_hash_cache_reuses_identity_and_invalidates_all_matching_keys(self):
        session = pb.SessionInfo(connHash="cached-hash")
        with _CONNECTION_CACHE_LOCK:
            _CONNECTION_CACHE.pop("cache-one", None)
            _CONNECTION_CACHE.pop("cache-two", None)
            _CONNECTION_HEALTH.pop("cache-one", None)
            _CONNECTION_HEALTH.pop("cache-two", None)
        _cache_connection("cache-one", session, "first:1059(UP)")
        _cache_connection("cache-two", session, "first:1059(UP)")
        self.assertEqual(_cached_connection("cache-one"), ("cached-hash", "first:1059(UP)"))
        _invalidate_connection("cached-hash")
        self.assertIsNone(_cached_connection("cache-one"))
        self.assertIsNone(_cached_connection("cache-two"))

    def test_changed_cluster_health_reinitializes_cached_server_pools(self):
        endpoints = ("first:1059", "second:1059")
        dsn, user, password = "jdbc:h2:mem:health-cache", "sa", ""
        key = _connection_key(dsn, user, password)
        _cache_connection(key, pb.SessionInfo(connHash="shared-hash"), "first:1059(UP)")
        channels = {endpoint: Mock() for endpoint in endpoints}
        stubs = {endpoint: Mock() for endpoint in endpoints}
        channel_to_stub = {
            channels[endpoint]: stubs[endpoint] for endpoint in endpoints
        }
        for stub in stubs.values():
            stub.connect.return_value = pb.SessionInfo(connHash="shared-hash")
            stub.terminateSession.return_value = pb.SessionTerminationStatus(terminated=True)
        try:
            with patch.object(Connection, "_probe_endpoints", return_value=endpoints), patch(
                "ojp.dbapi.grpc.insecure_channel",
                side_effect=lambda endpoint, **kwargs: channels[endpoint],
            ), patch.object(
                dbapi_module.rpc, "StatementServiceStub",
                side_effect=lambda channel: channel_to_stub[channel],
            ):
                connection = Connection(
                    dsn, user, password, endpoints, 1, True,
                )
                self.assertEqual(connection._session.connHash, "shared-hash")
                for endpoint, stub in stubs.items():
                    stub.connect.assert_called_once()
                    request = stub.connect.call_args.args[0]
                    self.assertEqual(request.clusterHealth, "first:1059(UP);second:1059(UP)")
                connection.close()
        finally:
            _invalidate_connection("shared-hash")

    def test_stateless_not_found_reconnects_and_retries_once(self):
        stub = Mock()
        stub.executeUpdate.side_effect = [
            NotFoundRPCError(), pb.OpResult(int_value=1),
        ]
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._timeout = 1
        connection._session = pb.SessionInfo(connHash="stale-hash")
        connection._stubs = {"first:1059": stub}
        connection._channels = {"first:1059": object()}
        connection._endpoints = ("first:1059",)
        connection._endpoint = "first:1059"
        connection._connection_key = "jdbc:h2:mem:stale||"
        new_session = pb.SessionInfo(connHash="fresh-hash", clientUUID="client")
        with patch.object(connection, "_reconnect", side_effect=lambda endpoint: connection._session.CopyFrom(
                new_session)) as reconnect:
            request = pb.StatementRequest(
                session=connection._session, sql="UPDATE t SET value = 1",
            )
            response = connection._invoke("executeUpdate", request)
        self.assertEqual(response.int_value, 1)
        self.assertEqual(request.session.connHash, "fresh-hash")
        reconnect.assert_called_once_with("first:1059")
        self.assertEqual(stub.executeUpdate.call_count, 2)

    def test_not_found_retry_is_bounded_to_one_operation_retry(self):
        stub = Mock()
        stub.executeUpdate.side_effect = [NotFoundRPCError(), NotFoundRPCError()]
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._timeout = 1
        connection._session = pb.SessionInfo(connHash="stale-hash")
        connection._stubs = {"first:1059": stub}
        connection._channels = {"first:1059": object()}
        connection._endpoints = ("first:1059",)
        connection._endpoint = "first:1059"
        with patch.object(connection, "_reconnect", side_effect=lambda endpoint: connection._session.CopyFrom(
                pb.SessionInfo(connHash="fresh-hash"))) as reconnect:
            with self.assertRaises(ojp.OperationalError):
                connection._invoke("executeUpdate", pb.StatementRequest(
                    session=connection._session, sql="UPDATE t SET value = 1",
                ))
        reconnect.assert_called_once_with("first:1059")
        self.assertEqual(stub.executeUpdate.call_count, 2)

    def test_failover_budget_counts_distinct_alternates(self):
        endpoints = tuple(f"retry-{index}:1059" for index in range(4))
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._timeout = 1
        connection._session = pb.SessionInfo(connHash="unit-failover-budget")
        connection._stubs = {endpoint: Mock() for endpoint in endpoints}
        connection._endpoints = endpoints
        connection._healthy_endpoints = endpoints
        connection._endpoint = endpoints[0]
        connection._load_balancing = "round-robin"
        connection._retry_attempts = 2
        connection._retry_delay = 0
        for endpoint in endpoints[:3]:
            connection._stubs[endpoint].executeUpdate.side_effect = UnavailableRPCError()

        with self.assertRaises(ojp.OperationalError) as error:
            connection._invoke("executeUpdate", pb.StatementRequest(session=connection._session))
        self.assertEqual(error.exception.grpc_status, grpc.StatusCode.UNAVAILABLE)
        self.assertEqual(
            [connection._stubs[endpoint].executeUpdate.call_count for endpoint in endpoints],
            [1, 1, 1, 0],
        )

    def test_sticky_not_found_is_not_reconnected_or_retried(self):
        stub = Mock()
        stub.executeQuery.side_effect = NotFoundRPCError()
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._timeout = 1
        connection._session = pb.SessionInfo(
            connHash="pool", sessionUUID="sticky", targetServer="first:1059",
        )
        connection._stubs = {"first:1059": stub, "second:1059": Mock()}
        connection._channels = {"first:1059": object(), "second:1059": object()}
        connection._endpoints = ("first:1059", "second:1059")
        connection._endpoint = "first:1059"
        with patch.object(connection, "_reconnect") as reconnect:
            with self.assertRaises(ojp.OperationalError):
                connection._invoke("executeQuery", pb.StatementRequest(
                    session=connection._session, sql="SELECT 1",
                ))
        reconnect.assert_not_called()
        stub.executeQuery.assert_called_once()
        connection._stubs["second:1059"].executeQuery.assert_not_called()

    def test_session_without_server_target_is_bound_to_responding_endpoint(self):
        first = Mock()
        second = Mock()
        first.startTransaction.return_value = pb.SessionInfo(
            connHash="pool", sessionUUID="sticky-session",
        )
        first.callResource.return_value = pb.CallResourceResponse(session=pb.SessionInfo(
            connHash="pool", sessionUUID="sticky-session",
        ))
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._timeout = 1
        connection._session = pb.SessionInfo(connHash="pool")
        connection._stubs = {"first:1059": first, "second:1059": second}
        connection._channels = {"first:1059": object(), "second:1059": object()}
        connection._endpoints = ("first:1059", "second:1059")
        connection._endpoint = "first:1059"

        connection._invoke("startTransaction", connection._session)
        self.assertEqual(connection._session.targetServer, "first:1059")
        request = pb.CallResourceRequest(session=connection._session)
        connection._invoke("callResource", request)
        self.assertEqual(request.session.targetServer, "first:1059")
        self.assertEqual(connection._session.targetServer, "first:1059")
        first.callResource.assert_called_once_with(request, timeout=1)
        second.callResource.assert_not_called()

        connection._apply_response(pb.SessionInfo(
            connHash="pool", sessionUUID="sticky-session",
        ), "second:1059")
        self.assertEqual(connection._session.targetServer, "first:1059")
        connection._apply_response(pb.SessionInfo(
            connHash="pool", sessionUUID="new-session",
        ), "second:1059")
        self.assertEqual(connection._session.targetServer, "second:1059")
        connection._apply_response(pb.SessionInfo(
            connHash="pool", sessionUUID="new-session", targetServer="first:1059",
        ), "second:1059")
        self.assertEqual(connection._session.targetServer, "first:1059")

    def test_errors_preserve_sql_details(self):
        for state, expected in [("23505", ojp.IntegrityError), ("22003", ojp.DataError),
                                ("42000", ojp.ProgrammingError), ("08001", ojp.OperationalError),
                                ("0A000", ojp.NotSupportedError), ("XX000", ojp.InternalError),
                                ("HY000", ojp.DatabaseError)]:
            error = from_rpc(RPCError(pb.SqlErrorResponse(reason="bad SQL", sqlState=state, vendorCode=123)))
            self.assertIsInstance(error, expected)
            self.assertEqual((str(error), error.sqlstate, error.vendor_code), ("bad SQL", state, 123))
        self.assertIsInstance(from_rpc(RPCError()), ojp.OperationalError)
        self.assertIsInstance(from_rpc(RPCError(metadata=[
            ("com.openjproxy.grpc.sqlerrorresponse-bin", b"\xff"),
        ])), ojp.OperationalError)

    def test_scalar_encoding_and_null(self):
        for value in (None, False, True, 0, 2**40, -(2**63), 2**63 - 1, 1.25, "", "λ", b"", b"\x00\xff",
                      Decimal("12345678901234567890.00100"),
                      datetime.date(2026, 1, 2), datetime.time(3, 4, 5, 123000),
                      datetime.datetime(2026, 1, 2, 3, 4, 5, 123456)):
            setter, values = parameter(value)
            if isinstance(value, Decimal):
                self.assertEqual(setter, "BigDecimal")
                self.assertEqual(decode_column(values[0], 3), value)
            else:
                decoded = decode(values[0])
                self.assertTrue(setter)
                self.assertEqual(decoded, 0 if value is None else value)
        self.assertIsNone(decode(pb.ParameterValue(is_null=True)))
        aware = datetime.datetime(2026, 1, 2, 3, tzinfo=datetime.timezone(datetime.timedelta(hours=2)))
        self.assertEqual(decode(parameter(aware)[1][0]), datetime.datetime(2026, 1, 2, 1))
        with self.assertRaises(ojp.DataError):
            parameter(2**63)
        with self.assertRaises(ojp.DataError):
            parameter(-(2**63) - 1)
        with self.assertRaises(ojp.NotSupportedError):
            parameter(object())
        with self.assertRaises(ojp.NotSupportedError):
            parameter(datetime.time(1, tzinfo=datetime.timezone.utc))
        with self.assertRaises(ojp.DataError):
            parameter(Decimal("NaN"))

    def test_supported_scalar_bindings_select_the_expected_parameter_types(self):
        cases = (
            (None, "Null", "int_value"),
            (True, "Boolean", "bool_value"),
            (-(2**31), "Int", "int_value"),
            (2**31, "Long", "long_value"),
            (1.25, "Double", "double_value"),
            (Decimal("12.340"), "BigDecimal", "bytes_value"),
            ("λ", "String", "string_value"),
            (memoryview(b"\x00\xff"), "Bytes", "bytes_value"),
            (datetime.date(2026, 1, 2), "Date", "date_value"),
            (datetime.time(3, 4, 5), "Time", "time_value"),
            (datetime.datetime(2026, 1, 2, 3, 4, 5), "Timestamp", "timestamp_value"),
        )
        for value, expected_setter, expected_field in cases:
            with self.subTest(value=value):
                setter, values = parameter(value)
                self.assertEqual(setter, expected_setter)
                self.assertEqual(values[0].WhichOneof("value"), expected_field)

    def test_big_integer_wire_values_preserve_unsigned_jdbc_keys(self):
        value = pb.ParameterValue()
        value.biginteger_value.value = "18446744073709551615"
        self.assertEqual(decode(value), 2**64 - 1)
        value.biginteger_value.value = "18_446"
        with self.assertRaisesRegex(ojp.OperationalError, "invalid BigInteger"):
            decode(value)

    def test_binary_streams_are_read_in_bounded_chunks_without_closing(self):
        connection = Connection.__new__(Connection)

        class CountingBytesIO(io.BytesIO):
            def __init__(self, value):
                super().__init__(value)
                self.read_sizes = []

            def read(self, size=-1):
                self.read_sizes.append(size)
                return super().read(size)

        payload = b"x" * (2 * 64 * 1024 + 3)
        stream = CountingBytesIO(payload)
        setter, values = connection._create_stream_parameter(stream)

        self.assertEqual(setter, "BinaryStream")
        self.assertEqual(values[0].bytes_value, payload)
        self.assertGreaterEqual(stream.read_sizes.count(64 * 1024), 3)
        self.assertTrue(all(size in (0, 64 * 1024) for size in stream.read_sizes))
        self.assertFalse(stream.closed)

    def test_character_streams_preserve_unicode_and_empty_values(self):
        connection = Connection.__new__(Connection)
        text = "λ🙂漢字" * 40_000

        class CountingStringIO(io.StringIO):
            def __init__(self, value):
                super().__init__(value)
                self.read_sizes = []

            def read(self, size=-1):
                self.read_sizes.append(size)
                return super().read(size)

        stream = CountingStringIO(text)
        setter, values = connection._create_stream_parameter(stream)

        self.assertEqual(setter, "CharacterReader")
        self.assertEqual(values[0].string_value, text)
        self.assertGreaterEqual(stream.read_sizes.count(64 * 1024), 3)
        self.assertTrue(all(size in (0, 64 * 1024) for size in stream.read_sizes))
        self.assertFalse(stream.closed)
        empty_setter, empty_values = connection._create_stream_parameter(io.StringIO(""))
        self.assertEqual(empty_setter, "CharacterReader")
        self.assertEqual(empty_values[0].string_value, "")
        binary_setter, binary_values = connection._create_stream_parameter(io.BytesIO(b""))
        self.assertEqual(binary_setter, "BinaryStream")
        self.assertEqual(binary_values[0].bytes_value, b"")

    def test_stream_parameter_types_must_be_consistent(self):
        connection = Connection.__new__(Connection)

        class InvalidStream:
            def read(self, size):
                return None if size == 0 else b"unexpected"

        with self.assertRaises(ojp.NotSupportedError):
            connection._create_stream_parameter(InvalidStream())

        class MixedStream:
            def __init__(self):
                self.first = True

            def read(self, size):
                if size == 0:
                    return ""
                if self.first:
                    self.first = False
                    return b"not text"
                return ""

        with self.assertRaises(ojp.DataError):
            connection._create_stream_parameter(MixedStream())

    def test_cursor_encodes_readable_parameters_as_typed_streams(self):
        connection = Mock(_details=pb.ConnectionDetails(url="jdbc:h2:mem:unit"))
        connection._session = pb.SessionInfo(clientUUID="client")
        connection._has_hydrated_clob = False
        connection._call.return_value = pb.CallResourceResponse(
            resourceUUID="prepared-statement",
            values=[pb.ParameterValue(int_value=3)],
        )
        connection._create_stream_parameter.side_effect = [
            ("BinaryStream", [pb.ParameterValue(bytes_value=b"binary")]),
            ("CharacterReader", [pb.ParameterValue(string_value="text")]),
            ("BinaryStream", [pb.ParameterValue(bytes_value=b"third")]),
        ]
        connection._invoke.return_value = pb.OpResult(int_value=1)

        Cursor(connection).execute(
            "INSERT INTO t VALUES (?, ?, ?)",
            (io.BytesIO(b"payload"), io.StringIO("text"), io.BytesIO(b"binary")),
        )

        request = connection._invoke.call_args.args[1]
        self.assertEqual([parameter.index for parameter in request.parameters], [1, 2, 3])
        self.assertEqual(request.parameters[0].type, pb.PT_BINARY_STREAM)
        self.assertEqual(request.parameters[0].values[0].bytes_value, b"binary")
        self.assertEqual(request.parameters[1].type, pb.PT_CHARACTER_READER)
        self.assertEqual(request.parameters[1].values[0].string_value, "text")
        self.assertEqual(request.parameters[2].type, pb.PT_BINARY_STREAM)
        self.assertEqual(request.parameters[2].values[0].bytes_value, b"third")

    def test_generated_key_option_uses_the_statement_protocol_property(self):
        connection = Mock(_details=pb.ConnectionDetails(url="jdbc:h2:mem:unit"))
        connection._session = pb.SessionInfo(clientUUID="client")
        connection._has_hydrated_clob = False
        connection._call.return_value = pb.CallResourceResponse(
            resourceUUID="metadata-statement",
            values=[pb.ParameterValue(int_value=1)],
        )
        connection._invoke.return_value = pb.OpResult(
            uuid="generated-key-statement",
            int_value=1,
        )
        with patch.object(Cursor, "_read_generated_keys", return_value=""):
            cursor = Cursor(connection)
            cursor.execute(
                "INSERT INTO t VALUES (?)",
                (7,),
                return_generated_keys=True,
            )
        request = connection._invoke.call_args.args[1]
        self.assertEqual(request.statementUUID, "")
        self.assertEqual(
            [(entry.key, entry.int_value) for entry in request.properties],
            [("STATEMENT_AUTO_GENERATED_KEYS_KEY", 1)],
        )
        self.assertEqual(request.parameters[0].index, 1)
        self.assertEqual(request.parameters[0].type, pb.PT_INT)
        self.assertEqual(request.parameters[0].values[0].int_value, 7)

    def test_result_producing_dml_uses_update_rpc_and_fetches_its_result(self):
        connection = Mock(_details=pb.ConnectionDetails(url="jdbc:h2:mem:unit"))
        connection._session = pb.SessionInfo(clientUUID="client")
        connection._has_hydrated_clob = False
        connection._call.return_value = pb.CallResourceResponse(
            resourceUUID="metadata-statement",
            values=[pb.ParameterValue(int_value=0)],
        )
        connection._invoke.return_value = pb.OpResult(
            uuid="dml-result-set",
            flag="UPDATE_RESULT_SET",
            int_value=1,
        )

        def read_result(cursor, identifier):
            self.assertEqual(identifier, "dml-result-set")
            cursor.description = (("ID", ojp.NUMBER, None, None, None, None, None),)
            cursor._rows = [(1,)]
            cursor._position = 0
            cursor.rowcount = 1

        with patch.object(Cursor, "_read_result", new=read_result):
            cursor = Cursor(connection)
            cursor.execute("INSERT INTO t VALUES (1) RETURNING id")
        request = connection._invoke.call_args.args[1]
        self.assertEqual(connection._invoke.call_args.args[0], "executeUpdate")
        self.assertEqual(request.statementUUID, "")
        self.assertEqual(
            [(entry.key, entry.bool_value) for entry in request.properties],
            [("STATEMENT_EXECUTE_UPDATE_RESULT_SET_KEY", True)],
        )
        self.assertEqual(cursor.fetchall(), [(1,)])

    def test_session_response_is_replaced_not_merged(self):
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._timeout = 1
        connection._session = pb.SessionInfo(connHash="old", sessionUUID="old", targetServer="old")
        response = pb.CallResourceResponse(session=pb.SessionInfo(
            connHash="new", clientUUID="client", sessionUUID="new",
            transactionInfo=pb.TransactionInfo(transactionUUID="txn"),
            clusterHealth="server:1(UP)", maxAdmission=5,
        ))
        connection._invoke(lambda request, timeout: response, object())
        self.assertEqual(connection._session, response.session)
        session = pb.SessionInfo(connHash="new", clientUUID="client")
        connection._invoke(lambda request, timeout: session, object())
        self.assertEqual(connection._session, session)

    def test_isolation_validation(self):
        connection = Connection.__new__(Connection)
        connection._closed = False
        for level in (0, 3, 5, True, "2"):
            with self.subTest(level=level), self.assertRaises(ojp.ProgrammingError):
                Connection.set_transaction_isolation(connection, level)
        with self.assertRaises(ValueError):
            ojp.Xid(1, b"x" * 65)

    def test_savepoints_are_invalidated_after_commit_and_rollback(self):
        connection = Connection.__new__(Connection)
        connection._closed = False
        connection._transaction = True
        connection._transaction_generation = 0
        connection._session = pb.SessionInfo()
        connection._invoke = Mock()
        committed = Savepoint(connection, "committed", 0)

        connection.commit()

        self.assertEqual(connection._transaction_generation, 1)
        with self.assertRaisesRegex(ojp.ProgrammingError, "no longer valid"):
            connection._check_savepoint(committed)

        connection._transaction = True
        rolled_back = Savepoint(connection, "rolled-back", 1)
        connection.rollback()

        self.assertEqual(connection._transaction_generation, 2)
        with self.assertRaisesRegex(ojp.ProgrammingError, "no longer valid"):
            connection._check_savepoint(rolled_back)

    def test_generated_bindings_use_private_module_names(self):
        session = pb.SessionInfo(connHash="pool", clientUUID="client")
        self.assertEqual(pickle.loads(pickle.dumps(session)), session)
        self.assertTrue(type(session).__module__.startswith("ojp._proto."))

    def test_sql_routing_distinguishes_queries_updates_and_dml_results(self):
        for sql in ("SELECT 1", " values(1)", "-- line\n /* block */ SELECT 1",
                    "/* nested /* block */ comment */ SELECT '?'"):
            self.assertEqual(_sql_route(sql), "query")
        for sql in ("INSERT INTO t VALUES(1)", "/* leading */ UPDATE t SET x=1",
                    "DELETE FROM t", "CREATE TABLE t(x INT)"):
            self.assertEqual(_sql_route(sql), "update")
        self.assertEqual(_sql_route("SELECT id FROM FINAL TABLE (INSERT INTO t VALUES (1))"),
                         "update_result")
        self.assertEqual(_sql_route("INSERT INTO t VALUES (1) RETURNING id"), "update_result")
        self.assertEqual(_sql_route("INSERT INTO t VALUES (1) OUTPUT INSERTED.id"), "update_result")
        self.assertIsNone(_sql_route("INSERT INTO t VALUES (1) RETURNING id INTO ?"))
        for sql in ("WITH t AS (SELECT 1) UPDATE x SET y=2", "WITH t AS (SELECT 1) SELECT * FROM t",
                    "CALL p()", "(SELECT 1)", "SELECTED", "SELECTé", "/* unfinished", "-- only a comment"):
            self.assertIsNone(_sql_route(sql))

    def test_generated_key_options_are_validated_before_rpc(self):
        connection = Connection.__new__(Connection)
        connection._closed = False
        cursor = Cursor(connection)
        with self.assertRaises(ojp.ProgrammingError):
            cursor.execute("INSERT INTO t VALUES (1)", return_generated_keys=1)
        with self.assertRaises(ojp.ProgrammingError):
            cursor.execute("SELECT 1", return_generated_keys=True)

    def test_decimal_stream_decode_preserves_precision(self):
        digits = b"123456789012345678901234567890123456789"
        wire = b"\x01" + len(digits).to_bytes(4, "big", signed=True) + digits + (5).to_bytes(4, "big", signed=True)
        self.assertEqual(decode_column(pb.ParameterValue(bytes_value=wire), 3),
                         Decimal("1234567890123456789012345678901234.56789"))
        self.assertEqual(decode_column(pb.ParameterValue(bytes_value=wire), -3), wire)
        with self.assertRaises(ojp.OperationalError):
            decode_column(pb.ParameterValue(bytes_value=b"\x01"), 3)


if __name__ == "__main__":
    unittest.main()
