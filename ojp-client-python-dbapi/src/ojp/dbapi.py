"""Synchronous DB-API implementation using server-side JDBC execution dispatch."""

from collections.abc import Mapping, Sequence
import logging
import math
import re
import threading
import time
import uuid
import weakref
from dataclasses import dataclass

import grpc
from grpc_health.v1 import health_pb2, health_pb2_grpc

from . import _admission
from ._proto import StatementService_pb2 as pb
from ._proto import StatementService_pb2_grpc as rpc
from ._values import decode, decode_column, parameter
from .errors import (
    SQL_ERROR_TRAILER, DataError, InterfaceError, OperationalError, ProgrammingError,
    NotSupportedError, from_rpc,
)

_CLIENT_UUID = str(uuid.uuid4())
_ENDPOINT = re.compile(r"(?:[A-Za-z0-9_.-]+|\[[0-9A-Fa-f:]+\]):([0-9]+)\Z")
_SCALAR_TYPES = {0, 1, 12, -1, -15, -9, -16, -2, -3, -4, -7, -8, 16, -6, 5, 4, -5,
                 6, 7, 8, 2, 3, 91, 92, 93, 2004, 2005, 2011, 2013, 2014}
_UPDATE_WORDS = {"INSERT", "UPDATE", "DELETE", "MERGE", "CREATE", "ALTER", "DROP", "TRUNCATE"}
_ISOLATION_LEVELS = {1, 2, 4, 8}
_CLOB_PREFIX = "OJP_CLOB_PREFIX:"
_MYSQL_TEXT_TYPES = {"TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT"}
_ROW_BY_ROW = "RESULT_SET_ROW_BY_ROW_MODE"
_LAST_BLOCK = "RESULT_SET_LAST_BLOCK"
_LOB_CHUNK_SIZE = 64 * 1024
_ENDPOINT_INDEX = 0
_ENDPOINT_LOCK = threading.RLock()
_ENDPOINT_LOAD = {}
_ROUND_ROBIN_INDEX = {}
_CONNECTION_CACHE = {}
_CONNECTION_HEALTH = {}
_CONNECTION_CACHE_LOCK = threading.Lock()
_POOL_RETRY_METHODS = {"executeUpdate", "executeQuery", "callResource", "startTransaction"}
_LOG = logging.getLogger(__name__)


def _transport_failure(error):
    if any(key == SQL_ERROR_TRAILER for key, _ in error.trailing_metadata() or ()):
        return False
    message = (error.details() or "").lower()
    if "session" in message and any(fragment in message for fragment in (
        "has no associated server", "binding was lost", "may have expired", "were invalidated",
    )):
        return False
    status = error.code()
    return status in (
        grpc.StatusCode.UNAVAILABLE, grpc.StatusCode.DEADLINE_EXCEEDED, grpc.StatusCode.INTERNAL,
    ) or (status == grpc.StatusCode.UNKNOWN and "connection" in message)


def _connection_key(dsn, user, password, datasource_name=""):
    return f"{dsn}|{user}|{password}|{datasource_name}"


def _cache_connection(key, session, cluster_health):
    with _CONNECTION_CACHE_LOCK:
        _CONNECTION_CACHE[key] = session.connHash
        _CONNECTION_HEALTH[key] = cluster_health


def _cached_connection(key):
    with _CONNECTION_CACHE_LOCK:
        conn_hash = _CONNECTION_CACHE.get(key)
        if conn_hash is None:
            return None
        return conn_hash, _CONNECTION_HEALTH.get(key, "")


def _invalidate_connection(conn_hash):
    with _CONNECTION_CACHE_LOCK:
        for key, cached_hash in list(_CONNECTION_CACHE.items()):
            if cached_hash == conn_hash:
                del _CONNECTION_CACHE[key]
                _CONNECTION_HEALTH.pop(key, None)


def _parse_endpoints(endpoint: str) -> tuple[str, ...]:
    if not isinstance(endpoint, str):
        raise InterfaceError("endpoint must be a comma-separated host:port list")
    endpoints = tuple(endpoint.split(","))
    if not endpoints or any(not item for item in endpoints):
        raise InterfaceError("endpoint must contain one or more host:port entries")
    if len(set(endpoints)) != len(endpoints):
        raise InterfaceError("endpoint list must not contain duplicates")
    for item in endpoints:
        match = _ENDPOINT.fullmatch(item)
        if match is None or not 0 < int(match.group(1)) < 65536:
            raise InterfaceError("each endpoint must be one host:port (IPv6 addresses require brackets)")
    return endpoints


def _sql_route(sql):
    """Keep unambiguous reads/writes direct and route result-producing DML as an update."""
    position = 0
    while position < len(sql):
        if sql[position].isspace():
            position += 1
        elif sql.startswith("--", position):
            end = sql.find("\n", position + 2)
            position = len(sql) if end < 0 else end + 1
        elif sql.startswith("/*", position):
            depth = 1
            position += 2
            while position < len(sql) and depth:
                if sql.startswith("/*", position):
                    depth += 1
                    position += 2
                elif sql.startswith("*/", position):
                    depth -= 1
                    position += 2
                else:
                    position += 1
            if depth:
                return None
        else:
            break
    match = re.match(r"[A-Za-z][\w$]*", sql[position:])
    word = match.group().upper() if match else ""
    if word in ("SELECT", "VALUES"):
        if word == "SELECT" and re.search(
            r"\bFINAL\s+TABLE\s*\(\s*(?:INSERT|UPDATE|DELETE)\b", sql, re.IGNORECASE,
        ):
            return "update_result"
        return "query"
    if word in _UPDATE_WORDS:
        if re.search(r"\bRETURNING\b.*\bINTO\b", sql, re.IGNORECASE | re.DOTALL):
            return None
        if re.search(r"\b(?:OUTPUT|RETURNING)\b", sql, re.IGNORECASE):
            return "update_result"
        return "update"
    return None


def _configuration(dsn: str, endpoint: str | None) -> tuple[str, str]:
    if not isinstance(dsn, str) or not dsn:
        raise InterfaceError("dsn must be a nonempty JDBC URL")
    if dsn.startswith("jdbc:ojp["):
        start = len("jdbc:ojp[")
        separator = dsn.find("]_", start)
        if separator <= start or separator + 2 == len(dsn):
            raise InterfaceError("expected jdbc:ojp[host:port]_backend_url")
        embedded, backend = dsn[start:separator], dsn[separator + 2:]
        endpoint = endpoint if endpoint is not None else embedded
        dsn = backend if backend.startswith("jdbc:") else "jdbc:" + backend
    if not dsn.startswith("jdbc:") or dsn == "jdbc:":
        raise InterfaceError("backend URL must start with jdbc:")
    endpoint = "localhost:1059" if endpoint is None else endpoint
    if not isinstance(endpoint, str):
        raise InterfaceError("endpoint must be a comma-separated host:port list")
    _parse_endpoints(endpoint)
    return dsn, endpoint


def connect(dsn: str, user: str = "", password: str = "", *,
            endpoint: str | None = None, timeout: float = 30.0,
            autocommit: bool = False, xa: bool = False,
            root_certificates: bytes | None = None,
            client_certificate: bytes | None = None,
            client_key: bytes | None = None,
            load_balancing: str = "least-connections",
            retry_attempts: int = 3, retry_delay: float = 0.1,
            health_check_interval: float = 1.0,
            throttle_mode: str = "reactive",
            connection_properties: Mapping[str, str] | None = None) -> "Connection":
    """Connect to OJP; manual commit is the default."""
    dsn, endpoint = _configuration(dsn, endpoint)
    if not isinstance(user, str) or not isinstance(password, str):
        raise InterfaceError("user and password must be strings")
    if isinstance(timeout, bool) or not isinstance(timeout, (float, int)) or not math.isfinite(timeout) or timeout <= 0:
        raise InterfaceError("timeout must be a positive finite number of seconds")
    if not isinstance(autocommit, bool):
        raise InterfaceError("autocommit must be a bool")
    if not isinstance(xa, bool):
        raise InterfaceError("xa must be a bool")
    if xa and autocommit:
        raise InterfaceError("XA connections cannot use autocommit")
    if root_certificates is not None and not isinstance(root_certificates, bytes):
        raise InterfaceError("root_certificates must be bytes or None")
    if (client_certificate is None) != (client_key is None):
        raise InterfaceError("client_certificate and client_key must be provided together")
    if client_certificate is not None and not isinstance(client_certificate, bytes):
        raise InterfaceError("client_certificate must be bytes")
    if client_key is not None and not isinstance(client_key, bytes):
        raise InterfaceError("client_key must be bytes")
    if load_balancing not in ("least-connections", "round-robin"):
        raise InterfaceError("load_balancing must be least-connections or round-robin")
    if type(retry_attempts) is not int or retry_attempts < 0:
        raise InterfaceError("retry_attempts must be a nonnegative integer")
    for name, value in (
        ("retry_delay", retry_delay),
        ("health_check_interval", health_check_interval),
    ):
        if (type(value) not in (int, float) or not math.isfinite(value) or value < 0 or
                (name == "health_check_interval" and value == 0)):
            raise InterfaceError(f"invalid {name}: expected a finite duration in seconds")
    if throttle_mode not in _admission.MODES:
        raise InterfaceError("throttle_mode must be off, proactive, reactive or combined")
    if connection_properties is not None and (
        not isinstance(connection_properties, Mapping)
        or any(not isinstance(key, str) or not key or not isinstance(value, str)
               for key, value in connection_properties.items())
    ):
        raise InterfaceError("connection_properties must map nonempty strings to strings")
    endpoints = _parse_endpoints(endpoint)
    return Connection(
        dsn, user, password, endpoints, float(timeout), autocommit, xa,
        root_certificates, client_certificate, client_key, load_balancing,
        retry_attempts, retry_delay, health_check_interval, throttle_mode,
        tuple(sorted((connection_properties or {}).items())),
    )


class Connection:
    """A logical connection. Connections and their cursors must not be shared between threads."""

    def __init__(self, dsn, user, password, endpoint, timeout, autocommit, xa=False,
                 root_certificates=None, client_certificate=None, client_key=None,
                 load_balancing="least-connections", retry_attempts=3, retry_delay=0.1,
                 health_check_interval=1.0, throttle_mode="reactive", connection_properties=()):
        self._closed = False
        self._autocommit = autocommit
        self._is_xa = xa
        self._has_hydrated_clob = False
        self._transaction = False
        self._transaction_generation = 0
        self._timeout = timeout
        self._load_balancing = load_balancing
        self._retry_attempts = retry_attempts
        self._retry_delay = retry_delay
        self._health_check_interval = health_check_interval
        self._throttle_mode = throttle_mode
        self._statement_admission = None
        self._health_lock = threading.Lock()
        self._health_generation = 0
        self._recovery_generation = 0
        self._last_selection_generation = 0
        self._health_dirty = False
        self._health_wakeup = threading.Event()
        self._health_stop = threading.Event()
        self._health_thread = None
        self._cursors = weakref.WeakSet()
        self._endpoints = tuple(endpoint)
        if not self._endpoints:
            raise InterfaceError("at least one OJP endpoint is required")
        self._channels = {}
        self._stubs = {}
        self._endpoint_load_acquired = False
        options = [
            ("grpc.max_receive_message_length", 16 * 1024 * 1024),
            ("grpc.max_send_message_length", 16 * 1024 * 1024),
            ("grpc.enable_retries", 0),
            ("grpc.max_reconnect_backoff_ms", 1000),
        ]
        credentials = None
        if root_certificates is not None or client_certificate is not None:
            credentials = grpc.ssl_channel_credentials(
                root_certificates=root_certificates,
                private_key=client_key,
                certificate_chain=client_certificate,
            )
        for server_endpoint in self._endpoints:
            channel = (
                grpc.insecure_channel(server_endpoint, options=options)
                if credentials is None
                else grpc.secure_channel(server_endpoint, credentials, options=options)
            )
            self._channels[server_endpoint] = channel
            self._stubs[server_endpoint] = rpc.StatementServiceStub(channel)
        self._healthy_endpoints = self._probe_endpoints()
        candidates = self._healthy_endpoints or self._endpoints
        with _ENDPOINT_LOCK:
            self._set_endpoint(self._choose_endpoint(candidates), acquire=True)
        self._session = pb.SessionInfo()
        try:
            cluster_health = self._cluster_health()
            details = pb.ConnectionDetails(
                url=dsn, user=user, clientUUID=_CLIENT_UUID,
                serverEndpoints=self._endpoints, clusterHealth=cluster_health, isXA=xa,
                properties=[pb.PropertyEntry(key=key, string_value=value)
                            for key, value in connection_properties],
            )
            setattr(details, "password", password)
            self._details = details
            datasource_name = dict(connection_properties).get("ojp.datasource.name", "")
            self._connection_key = _connection_key(dsn, user, password, datasource_name)
            cached = None if xa else _cached_connection(self._connection_key)
            if xa:
                self._invoke("connect", details)
            elif cached:
                cached_hash, cached_health = cached
                if cached_health != cluster_health:
                    self._connect_cluster(details)
                else:
                    self._session = pb.SessionInfo(
                        connHash=cached_hash, clientUUID=_CLIENT_UUID,
                        clusterHealth=cluster_health,
                    )
            else:
                self._connect_cluster(details)
            if not self._session.connHash:
                raise OperationalError("server returned an empty connection identifier")
            self._pool_hash = self._session.connHash
            if not xa:
                _cache_connection(
                    self._connection_key, self._session, self._cluster_health(),
                )
            if len(self._endpoints) > 1:
                self._health_thread = threading.Thread(
                    target=self._watch_health,
                    args=(weakref.ref(self), self._health_wakeup, self._health_stop,
                          self._health_check_interval),
                    name="ojp-health", daemon=True,
                )
                self._health_thread.start()
        except BaseException:
            self._release_endpoint()
            for channel in self._channels.values():
                channel.close()
            self._closed = True
            raise

    @staticmethod
    def _select_endpoint(candidates):
        global _ENDPOINT_INDEX
        candidates = tuple(candidates)
        if not candidates:
            raise OperationalError("no OJP endpoints are available")
        with _ENDPOINT_LOCK:
            least_load = min(_ENDPOINT_LOAD.get(endpoint, 0) for endpoint in candidates)
            candidates = tuple(
                endpoint for endpoint in candidates
                if _ENDPOINT_LOAD.get(endpoint, 0) == least_load
            )
            selected = candidates[_ENDPOINT_INDEX % len(candidates)]
            _ENDPOINT_INDEX += 1
            return selected

    def _choose_endpoint(self, candidates):
        if getattr(self, "_load_balancing", "") != "round-robin":
            return self._select_endpoint(candidates)
        candidates = set(candidates)
        with _ENDPOINT_LOCK:
            index = _ROUND_ROBIN_INDEX.get(self._endpoints, 0)
            for offset in range(len(self._endpoints)):
                position = (index + offset) % len(self._endpoints)
                endpoint = self._endpoints[position]
                if endpoint in candidates:
                    _ROUND_ROBIN_INDEX[self._endpoints] = (position + 1) % len(self._endpoints)
                    return endpoint
        raise OperationalError("no OJP endpoints are available")

    def _set_endpoint(self, endpoint, *, acquire=False):
        previous = getattr(self, "_endpoint", None)
        if acquire or (getattr(self, "_endpoint_load_acquired", False) and previous != endpoint):
            with _ENDPOINT_LOCK:
                if previous is not None and getattr(self, "_endpoint_load_acquired", False):
                    _ENDPOINT_LOAD[previous] = max(0, _ENDPOINT_LOAD.get(previous, 1) - 1)
                _ENDPOINT_LOAD[endpoint] = _ENDPOINT_LOAD.get(endpoint, 0) + 1
            self._endpoint_load_acquired = True
        self._endpoint = endpoint

    def _release_endpoint(self):
        if not getattr(self, "_endpoint_load_acquired", False):
            return
        with _ENDPOINT_LOCK:
            _ENDPOINT_LOAD[self._endpoint] = max(
                0, _ENDPOINT_LOAD.get(self._endpoint, 1) - 1,
            )
        self._endpoint_load_acquired = False

    def _cluster_health(self):
        healthy = set(self._healthy_endpoints)
        return ";".join(
            f"{endpoint}({'UP' if endpoint in healthy else 'DOWN'})"
            for endpoint in self._endpoints
        )

    def _connect_cluster(self, details):
        healthy = self._healthy_endpoints or self._endpoints
        candidates = (self._endpoint, *(endpoint for endpoint in healthy if endpoint != self._endpoint))
        primary = None
        primary_endpoint = None
        last_error = None
        successful_hash = None
        for endpoint in candidates:
            details.clusterHealth = self._cluster_health()
            try:
                response = self._stubs[endpoint].connect(details, timeout=self._timeout)
            except grpc.RpcError as error:
                last_error = error
                if _transport_failure(error):
                    self._healthy_endpoints = tuple(
                        item for item in self._healthy_endpoints if item != endpoint
                    )
                    continue
                raise from_rpc(error) from error
            if endpoint not in self._healthy_endpoints:
                self._healthy_endpoints = (*self._healthy_endpoints, endpoint)
            if not response.connHash:
                raise OperationalError("server returned an empty connection identifier")
            if successful_hash is not None and response.connHash != successful_hash:
                raise OperationalError("OJP endpoints returned different connection identifiers")
            successful_hash = response.connHash
            if primary is None:
                primary = response
                primary_endpoint = endpoint
            else:
                _admission.update(response, details.clusterHealth)
        if primary is None:
            if last_error is not None:
                raise from_rpc(last_error) from last_error
            raise OperationalError("failed to connect to any healthy OJP endpoint")
        self._apply_response(primary, primary_endpoint)

    def _probe_endpoints(self) -> tuple[str, ...]:
        request = health_pb2.HealthCheckRequest(service="")
        healthy = []
        for endpoint, channel in self._channels.items():
            if hasattr(self, "_health_stop") and self._health_stop.is_set():
                break
            try:
                response = health_pb2_grpc.HealthStub(channel).Check(
                    request, timeout=min(self._timeout, 1.0),
                )
            except grpc.RpcError:
                continue
            if response.status == health_pb2.HealthCheckResponse.SERVING:
                healthy.append(endpoint)
        return tuple(healthy)

    def _mark_unhealthy(self, endpoint, error):
        if getattr(self, "_health_thread", None) is None:
            return
        with self._health_lock:
            self._health_generation += 1
            if endpoint in self._healthy_endpoints:
                self._healthy_endpoints = tuple(
                    item for item in self._healthy_endpoints if item != endpoint
                )
                self._health_dirty = True
                _LOG.warning("OJP endpoint %s unavailable: %s", endpoint, error.code().name)
                self._health_wakeup.set()

    @staticmethod
    def _watch_health(reference, wakeup, stop, interval):
        while not stop.is_set():
            failure_notification = wakeup.wait(interval)
            wakeup.clear()
            connection = reference()
            if connection is None or stop.is_set():
                return
            if not failure_notification:
                connection._refresh_health()
            connection._publish_health()
            del connection

    def _health_connect(self, endpoint, health):
        details = self._details_for_health(health)
        try:
            response = self._stubs[endpoint].connect(details, timeout=min(self._timeout, 1.0))
        except grpc.RpcError as error:
            _LOG.warning("OJP pool health update failed on %s: %s", endpoint, error.code().name)
            return False
        if response.connHash != self._pool_hash:
            _LOG.warning("OJP pool health update returned an unexpected identity on %s", endpoint)
            return False
        _admission.update(response, health)
        return True

    def _details_for_health(self, health):
        details = pb.ConnectionDetails()
        details.CopyFrom(self._details)
        details.clusterHealth = health
        return details

    def _refresh_health(self):
        with self._health_lock:
            generation = self._health_generation
            previous = self._healthy_endpoints
        probed = self._probe_endpoints()
        healthy = set(previous).intersection(probed)
        for endpoint in probed:
            if self._health_stop.is_set():
                return
            if endpoint not in previous:
                # Do not route work to a restarted server until its pool is ready.
                if not self._is_xa and not self._health_connect(endpoint, self._cluster_health()):
                    continue
                healthy.add(endpoint)
        with self._health_lock:
            if generation != self._health_generation or set(previous) == healthy:
                return
            self._healthy_endpoints = tuple(item for item in self._endpoints if item in healthy)
            if healthy.difference(previous):
                self._recovery_generation += 1
            self._health_dirty = True

    def _publish_health(self):
        with self._health_lock:
            if not self._health_dirty or self._is_xa:
                return
            self._health_dirty = False
            health = self._cluster_health()
            endpoints = self._healthy_endpoints
        for endpoint in endpoints:
            if self._health_stop.is_set():
                return
            if not self._health_connect(endpoint, health):
                with self._health_lock:
                    self._health_dirty = True

    @property
    def closed(self) -> bool:
        return self._closed

    @property
    def autocommit(self) -> bool:
        """Read-only; choose transaction mode at connect time."""
        return self._autocommit

    def _check(self):
        if self._closed:
            raise InterfaceError("connection is closed")

    def _route_endpoint(self, session=None):
        target = session.targetServer if session is not None else ""
        if target:
            if target not in self._stubs:
                raise OperationalError(
                    f"session is bound to unconfigured OJP endpoint {target!r}"
                )
            return target
        return self._endpoint

    def _invoke(self, method, request):
        self._check()
        session = request if isinstance(request, pb.SessionInfo) else getattr(request, "session", None)
        if not isinstance(method, str):
            try:
                response = method(request, timeout=self._timeout)
            except grpc.RpcError as error:
                raise from_rpc(error) from error
            self._apply_response(response)
            return response
        def call(endpoint):
            response = getattr(self._stubs[endpoint], method)(request, timeout=self._timeout)
            self._apply_response(response, endpoint)
            return response

        return self._execute_rpc(method, request, session, call)

    def _execute_rpc(self, method, request, session, call, started=lambda: False):
        endpoint = self._route_endpoint(session)
        healthy = getattr(self, "_healthy_endpoints", self._endpoints)
        failover = method == "connect" or (
            method in _POOL_RETRY_METHODS and self._can_reconnect(session)
            and not getattr(self, "_is_xa", False) and not getattr(self, "_transaction", False)
        )
        sticky = session is not None and bool(session.sessionUUID or session.targetServer)
        if sticky and len(self._endpoints) > 1 and endpoint not in healthy and method != "terminateSession":
            raise OperationalError(
                f"OJP session is bound to unavailable endpoint {endpoint}",
                grpc_status=grpc.StatusCode.UNAVAILABLE,
            )
        if failover and method != "connect" and not healthy:
            raise OperationalError(
                "no healthy OJP endpoints are available",
                grpc_status=grpc.StatusCode.UNAVAILABLE,
            )
        generation = getattr(self, "_recovery_generation", 0)
        if failover and healthy and (
            endpoint not in healthy or generation != getattr(self, "_last_selection_generation", 0)
        ):
            endpoint = self._choose_endpoint(healthy)
            self._last_selection_generation = generation
        attempted = {endpoint}
        pool_retried = False
        retries = getattr(self, "_retry_attempts", 3)
        while True:
            if session is not None and hasattr(self, "_healthy_endpoints"):
                session.clusterHealth = self._cluster_health()
            try:
                if (method in ("executeQuery", "executeUpdate") and
                        session.connHash != getattr(self, "_statement_admission", None)):
                    with _admission.admit(
                        session.connHash, getattr(self, "_throttle_mode", "reactive"),
                        not getattr(self, "_autocommit", True),
                    ):
                        return call(endpoint)
                return call(endpoint)
            except grpc.RpcError as error:
                if (error.code() == grpc.StatusCode.NOT_FOUND and failover
                        and method in _POOL_RETRY_METHODS and not started() and not pool_retried):
                    pool_retried = True
                    try:
                        self._recover_pool(endpoint, request)
                    except grpc.RpcError as reconnect_error:
                        error = reconnect_error
                    else:
                        continue
                transport = _transport_failure(error)
                if transport:
                    self._mark_unhealthy(endpoint, error)
                alternatives = tuple(
                    item for item in getattr(self, "_healthy_endpoints", self._endpoints)
                    if item not in attempted
                )
                if not transport or not failover or started() or not alternatives or retries == 0:
                    raise from_rpc(error) from error
                retries -= 1
                time.sleep(getattr(self, "_retry_delay", 0.1))
                endpoint = self._choose_endpoint(alternatives)
                attempted.add(endpoint)

    def _query(self, request, receive, started):
        def call(endpoint):
            stream = self._stubs[endpoint].executeQuery(request, timeout=self._timeout)
            try:
                receive(stream, endpoint)
            finally:
                stream.cancel()

        self._execute_rpc("executeQuery", request, request.session, call, started)

    def _reconnect(self, endpoint: str) -> None:
        if self._is_xa:
            raise NotSupportedError("XA sessions cannot be recreated on another endpoint")
        details = self._details_for_health(self._cluster_health())
        response = self._stubs[endpoint].connect(details, timeout=self._timeout)
        if not response.connHash:
            raise OperationalError("server returned an empty connection identifier")
        self._apply_response(response, endpoint)
        self._pool_hash = self._session.connHash
        _cache_connection(self._connection_key, self._session, self._cluster_health())

    @staticmethod
    def _can_reconnect(session):
        return (
            session is not None
            and bool(session.connHash)
            and not session.sessionUUID
            and not session.targetServer
        )

    def _recover_pool(self, endpoint, request):
        session = request if isinstance(request, pb.SessionInfo) else request.session
        old_hash = session.connHash
        _invalidate_connection(old_hash)
        self._reconnect(endpoint)
        session.CopyFrom(self._session)

    def _apply_response(self, response, endpoint=None):
        previous_session = self._session.sessionUUID
        previous_target = self._session.targetServer
        if isinstance(response, pb.SessionInfo):
            self._session.CopyFrom(response)
        elif hasattr(response, "session") and response.HasField("session"):
            self._session.CopyFrom(response.session)
        else:
            response = None
        if response is not None:
            health = self._cluster_health() if hasattr(self, "_healthy_endpoints") else ""
            _admission.update(self._session, health)
        stubs = getattr(self, "_stubs", {})
        if self._session.sessionUUID and not self._session.targetServer:
            if self._session.sessionUUID == previous_session and previous_target:
                self._session.targetServer = previous_target
            elif endpoint in stubs:
                self._session.targetServer = endpoint
        target = self._session.targetServer
        if target:
            if target not in stubs:
                raise OperationalError(
                    f"session is bound to unconfigured OJP endpoint {target!r}"
                )
            self._set_endpoint(target)
        elif endpoint in stubs:
            self._set_endpoint(endpoint)

    def _call(self, resource, resource_uuid, call_type, name="", params=(), *,
              next_call=None, properties=()):
        target = pb.TargetCall(callType=call_type, resourceName=name, params=params)
        if next_call is not None:
            target.nextCall.CopyFrom(next_call)
        return self._invoke("callResource", pb.CallResourceRequest(
            session=self._session, resourceType=resource, resourceUUID=resource_uuid,
            target=target, properties=properties,
        ))

    def _scalar(self, resource, resource_uuid, call_type, name="", params=(), **kwargs):
        response = self._call(resource, resource_uuid, call_type, name, params, **kwargs)
        if len(response.values) != 1:
            raise OperationalError("server returned an invalid scalar response")
        return decode(response.values[0])

    def _hydrate_clob(self, reference: str) -> str:
        identifier = reference[len(_CLOB_PREFIX):]
        if not identifier:
            raise OperationalError("server returned an empty CLOB reference")
        length = self._scalar(pb.RES_LOB, identifier, pb.CALL_LENGTH)
        if isinstance(length, bool) or not isinstance(length, int) or length < 0 or length >= 2**31:
            raise NotSupportedError("CLOB is too large to materialize as a Python string")
        request = pb.ReadLobRequest(
            lobReference=pb.LobReference(
                session=self._session, uuid=identifier, lobType=pb.LT_CLOB,
            ),
            position=1,
            length=length,
        )
        chunks = []

        def read(endpoint):
            stream = self._stubs[endpoint].readLob(request, timeout=self._timeout)
            try:
                for block in stream:
                    self._apply_response(block, endpoint)
                    chunks.append(block.data)
            finally:
                stream.cancel()

        self._execute_rpc("readLob", request, request.lobReference.session, read)
        try:
            return b"".join(chunks).decode("utf-8")
        except UnicodeDecodeError as error:
            raise OperationalError("server returned invalid UTF-8 CLOB data") from error

    def _create_stream_parameter(self, stream):
        sample = stream.read(0)
        if isinstance(sample, str):
            is_text = True
        elif isinstance(sample, (bytes, bytearray, memoryview)):
            is_text = False
        else:
            raise NotSupportedError(
                "readable SQL parameters must return str or bytes from read(0)"
            )

        def chunks():
            while True:
                data = stream.read(_LOB_CHUNK_SIZE)
                if is_text and not isinstance(data, str):
                    raise DataError("text LOB streams must return str")
                if not is_text and not isinstance(data, (bytes, bytearray, memoryview)):
                    raise DataError("binary LOB streams must return bytes")
                if not data:
                    return
                for offset in range(0, len(data), _LOB_CHUNK_SIZE):
                    yield data[offset:offset + _LOB_CHUNK_SIZE]

        try:
            if is_text:
                value = "".join(chunks())
                value.encode("utf-8")
                return "CharacterReader", [pb.ParameterValue(string_value=value)]
            value = b"".join(bytes(chunk) for chunk in chunks())
            return "BinaryStream", [pb.ParameterValue(bytes_value=value)]
        except UnicodeEncodeError as error:
            raise DataError("text LOB stream contains invalid Unicode") from error

    def _begin(self):
        if self._is_xa:
            return
        if not self._autocommit and not self._transaction:
            self._invoke("startTransaction", self._session)
            self._transaction = True
        elif self._autocommit and not self._session.sessionUUID:
            # Acquire the session before prepare can fail, so even a first invalid
            # SQL statement leaves a known session that close() can release.
            self._call(pb.RES_CONNECTION, "", pb.CALL_SET, "AutoCommit",
                       [pb.ParameterValue(bool_value=True)])

    def cursor(self) -> "Cursor":
        self._check()
        cursor = Cursor(self)
        self._cursors.add(cursor)
        return cursor

    def commit(self) -> None:
        self._check()
        if self._transaction:
            self._invoke("commitTransaction", self._session)
            self._transaction = False
            self._transaction_generation += 1

    def rollback(self) -> None:
        self._check()
        if self._transaction:
            self._invoke("rollbackTransaction", self._session)
            self._transaction = False
            self._transaction_generation += 1

    @property
    def is_xa(self) -> bool:
        return self._is_xa

    def _check_xa(self):
        self._check()
        if not self._is_xa:
            raise ProgrammingError("XA operations require connect(..., xa=True)")

    @staticmethod
    def _xid_proto(xid: "Xid"):
        if not isinstance(xid, Xid):
            raise ProgrammingError("xid must be an ojp.Xid")
        return pb.XidProto(
            formatId=xid.format_id,
            globalTransactionId=xid.global_transaction_id,
            branchQualifier=xid.branch_qualifier,
        )

    @staticmethod
    def _check_xa_response(response):
        if not response.success:
            raise OperationalError(response.message or "XA operation failed")

    def xa_start(self, xid: "Xid", flags: int = 0) -> None:
        self._check_xa()
        response = self._invoke("xaStart", pb.XaStartRequest(
            session=self._session, xid=self._xid_proto(xid), flags=flags,
        ))
        self._check_xa_response(response)

    def xa_end(self, xid: "Xid", flags: int = 0) -> None:
        self._check_xa()
        response = self._invoke("xaEnd", pb.XaEndRequest(
            session=self._session, xid=self._xid_proto(xid), flags=flags,
        ))
        self._check_xa_response(response)

    def xa_prepare(self, xid: "Xid") -> int:
        self._check_xa()
        response = self._invoke("xaPrepare", pb.XaPrepareRequest(
            session=self._session, xid=self._xid_proto(xid),
        ))
        return response.result

    def xa_commit(self, xid: "Xid", one_phase: bool = False) -> None:
        self._check_xa()
        if not isinstance(one_phase, bool):
            raise ProgrammingError("one_phase must be a bool")
        response = self._invoke("xaCommit", pb.XaCommitRequest(
            session=self._session, xid=self._xid_proto(xid), onePhase=one_phase,
        ))
        self._check_xa_response(response)

    def xa_rollback(self, xid: "Xid") -> None:
        self._check_xa()
        response = self._invoke("xaRollback", pb.XaRollbackRequest(
            session=self._session, xid=self._xid_proto(xid),
        ))
        self._check_xa_response(response)

    def xa_recover(self, flag: int = 0) -> tuple["Xid", ...]:
        self._check_xa()
        response = self._invoke("xaRecover", pb.XaRecoverRequest(
            session=self._session, flag=flag,
        ))
        return tuple(Xid(item.formatId, item.globalTransactionId, item.branchQualifier)
                     for item in response.xids)

    def xa_forget(self, xid: "Xid") -> None:
        self._check_xa()
        response = self._invoke("xaForget", pb.XaForgetRequest(
            session=self._session, xid=self._xid_proto(xid),
        ))
        self._check_xa_response(response)

    def xa_set_transaction_timeout(self, seconds: int) -> bool:
        self._check_xa()
        if isinstance(seconds, bool) or not isinstance(seconds, int) or seconds < 0:
            raise ProgrammingError("XA timeout must be a nonnegative integer")
        response = self._invoke("xaSetTransactionTimeout",
                                pb.XaSetTransactionTimeoutRequest(
                                    session=self._session, seconds=seconds,
                                ))
        return response.success

    def xa_get_transaction_timeout(self) -> int:
        self._check_xa()
        response = self._invoke("xaGetTransactionTimeout",
                                pb.XaGetTransactionTimeoutRequest(session=self._session))
        return response.seconds

    def xa_is_same_rm(self, other: "Connection") -> bool:
        self._check_xa()
        if not isinstance(other, Connection) or not other._is_xa:
            raise ProgrammingError("resource manager comparison requires another XA connection")
        other._check()
        response = self._invoke("xaIsSameRM", pb.XaIsSameRMRequest(
            session1=self._session, session2=other._session,
        ))
        return response.isSame

    def set_transaction_isolation(self, level: int) -> None:
        self._check()
        if isinstance(level, bool) or not isinstance(level, int) or level not in _ISOLATION_LEVELS:
            raise ProgrammingError("unsupported transaction isolation level")
        self._call(
            pb.RES_CONNECTION, "", pb.CALL_SET, "TransactionIsolation",
            [pb.ParameterValue(int_value=level)],
        )

    def get_transaction_isolation(self) -> int:
        self._check()
        return self._scalar(pb.RES_CONNECTION, "", pb.CALL_GET, "TransactionIsolation")

    def savepoint(self, name: str | None = None) -> "Savepoint":
        self._check()
        if name is not None and not isinstance(name, str):
            raise ProgrammingError("savepoint name must be a string or None")
        self._begin()
        response = self._call(
            pb.RES_CONNECTION, "", pb.CALL_SET, "Savepoint",
            [] if name is None else [pb.ParameterValue(string_value=name)],
        )
        if len(response.values) != 1:
            raise OperationalError("server returned an empty savepoint identifier")
        identifier = decode(response.values[0])
        if not isinstance(identifier, str) or not identifier:
            raise OperationalError("server returned an invalid savepoint identifier")
        return Savepoint(self, identifier, self._transaction_generation)

    def rollback_to(self, savepoint: "Savepoint") -> None:
        self._check_savepoint(savepoint)
        self._call(
            pb.RES_CONNECTION, "", pb.CALL_ROLLBACK, "",
            [pb.ParameterValue(string_value=savepoint._identifier)],
        )

    def release_savepoint(self, savepoint: "Savepoint") -> None:
        self._check_savepoint(savepoint)
        self._call(
            pb.RES_CONNECTION, "", pb.CALL_RELEASE, "Savepoint",
            [pb.ParameterValue(string_value=savepoint._identifier)],
        )
        savepoint._released = True

    def _check_savepoint(self, savepoint):
        if not isinstance(savepoint, Savepoint) or savepoint._connection is not self:
            raise ProgrammingError("savepoint belongs to a different connection")
        if savepoint._released:
            raise ProgrammingError("savepoint has already been released")
        if savepoint._transaction_generation != self._transaction_generation:
            raise ProgrammingError("savepoint is no longer valid")

    def close(self) -> None:
        """Idempotent; roll back outstanding work, terminate the session, close the channel."""
        if self._closed:
            return
        failure = None
        try:
            try:
                self.rollback()
            except Exception as error:
                failure = error
            try:
                self._invoke("terminateSession", self._session)
            except Exception as error:
                if failure is None:
                    failure = error
        finally:
            self._closed = True
            self._health_stop.set()
            self._health_wakeup.set()
            for cursor in list(self._cursors):
                cursor._invalidate()
            if self._health_thread is not None:
                self._health_thread.join()
            for channel in self._channels.values():
                channel.close()
            self._release_endpoint()
        if failure is not None:
            raise failure

    def __enter__(self):
        self._check()
        return self

    def __exit__(self, exc_type, exc, traceback):
        try:
            if exc_type is None:
                self.commit()
            else:
                self.rollback()
        finally:
            self.close()
        return False


class Cursor:
    """Forward-only, fully buffered scalar result cursor."""

    def __init__(self, connection: Connection):
        self.connection = connection
        self.arraysize = 1
        self.description = None
        self.rowcount = -1
        self.lastrowid = None
        self._closed = False
        self._rows = []
        self._position = 0
        self.generated_keys = ()
        self._prefetched_metadata = None
        self._prefetched_result_uuid = None

    @property
    def closed(self) -> bool:
        return self._closed

    def _check(self):
        self.connection._check()
        if self._closed:
            raise InterfaceError("cursor is closed")

    def _reset(self):
        self.description = None
        self.rowcount = -1
        self.lastrowid = None
        self.generated_keys = ()
        self._rows = []
        self._position = 0
        self._prefetched_metadata = None
        self._prefetched_result_uuid = None

    def _invalidate(self):
        self._closed = True
        self._reset()

    def close(self) -> None:
        self._invalidate()
        self.connection._cursors.discard(self)

    def execute(self, operation: str, parameters=None, *, return_generated_keys=False) -> "Cursor":
        self._check()
        self._reset()
        if not isinstance(operation, str) or not operation.strip():
            raise ProgrammingError("operation must be nonempty SQL")
        if not isinstance(return_generated_keys, bool):
            raise ProgrammingError("return_generated_keys must be a bool")
        if return_generated_keys and _sql_route(operation) != "update":
            raise ProgrammingError("generated keys require an unambiguous update statement")
        if parameters is None:
            parameters = ()
        if not isinstance(parameters, Sequence) or isinstance(parameters, (str, bytes, bytearray, memoryview)):
            raise ProgrammingError("qmark parameters must be a sequence of scalar values")
        bindings = [
            None if callable(getattr(value, "read", None)) else parameter(value)
            for value in parameters
        ]
        connection = self.connection
        conn_hash = connection._session.connHash
        with _admission.admit(conn_hash, connection._throttle_mode, not connection.autocommit):
            previous = connection._statement_admission
            connection._statement_admission = conn_hash
            try:
                return self._execute(operation, parameters, bindings, return_generated_keys)
            finally:
                connection._statement_admission = previous

    def _execute(self, operation, parameters, bindings, return_generated_keys):
        connection = self.connection
        connection._begin()
        statement_uuid = ""
        result_uuid = ""
        generated_statement_uuid = ""
        generated_result_uuid = ""
        streamed_query = False
        failed = False
        try:
            route = _sql_route(operation)
            has_stream_inputs = any(binding is None for binding in bindings)
            if route is None and has_stream_inputs:
                raise NotSupportedError(
                    "stream parameters require a recognized query or update statement"
                )
            if connection._has_hydrated_clob and route == "update" and not has_stream_inputs:
                route = None
            sqlserver = connection._details.url.startswith("jdbc:sqlserver:")
            null_parameters = [
                index for index, binding in enumerate(bindings, 1)
                if binding is not None and binding[0] == "Null"
            ] if sqlserver else []
            # SQL Server's parameter discovery cannot describe local temporary tables.
            if not sqlserver or route is None or null_parameters:
                response = connection._call(
                    pb.RES_PREPARED_STATEMENT, "", pb.CALL_GET, "ParameterMetaData",
                    next_call=pb.TargetCall(callType=pb.CALL_GET, resourceName="ParameterCount"),
                    properties=[pb.PropertyEntry(key="PREPARED_STATEMENT_SQL_KEY", string_value=operation)],
                )
                statement_uuid = response.resourceUUID
                if not statement_uuid or len(response.values) != 1:
                    raise OperationalError("server returned an invalid prepared statement")
                if decode(response.values[0]) != len(bindings):
                    raise ProgrammingError("parameter count does not match SQL placeholders")
            for index in null_parameters:
                sql_type = connection._scalar(
                    pb.RES_PREPARED_STATEMENT, statement_uuid, pb.CALL_GET, "ParameterMetaData",
                    next_call=pb.TargetCall(
                        callType=pb.CALL_GET, resourceName="ParameterType",
                        params=[pb.ParameterValue(int_value=index)],
                    ),
                )
                if type(sql_type) is not int:
                    raise OperationalError("server returned an invalid JDBC parameter type")
                bindings[index - 1] = ("Null", [pb.ParameterValue(int_value=sql_type)])
            for index, binding in enumerate(bindings):
                if binding is None:
                    bindings[index] = connection._create_stream_parameter(parameters[index])
            typed_parameters = []
            for index, (setter, values) in enumerate(bindings, 1):
                parameter_type = {
                    "BigDecimal": pb.PT_BIG_DECIMAL,
                    "BinaryStream": pb.PT_BINARY_STREAM,
                    "CharacterReader": pb.PT_CHARACTER_READER,
                }.get(setter, getattr(pb, "PT_" + setter.upper(), None))
                if parameter_type is None:
                    raise NotSupportedError(f"unsupported typed parameter setter: {setter}")
                typed_parameters.append(pb.ParameterProto(
                    index=index,
                    type=parameter_type,
                    values=values,
                ))
            has_stream_bindings = any(
                setter in ("Blob", "Clob", "BinaryStream", "CharacterReader")
                for setter, _ in bindings
            )
            request = pb.StatementRequest(
                session=connection._session,
                sql=operation,
                statementUUID=(
                    "" if return_generated_keys or (not bindings and route in ("update", "update_result"))
                    else statement_uuid
                ),
                parameters=typed_parameters,
            )
            if return_generated_keys:
                request.properties.add(
                    key="STATEMENT_AUTO_GENERATED_KEYS_KEY",
                    int_value=1,
                )
            if route == "update_result":
                request.properties.add(
                    key="STATEMENT_EXECUTE_UPDATE_RESULT_SET_KEY",
                    bool_value=True,
                )
            if route == "query":
                streamed_query = True
                request.ClearField("statementUUID")
                buffered = []
                flags = set()

                def receive(stream, endpoint):
                    nonlocal result_uuid
                    for block in stream:
                        connection._apply_response(block, endpoint)
                        if block.WhichOneof("result") != "query_result":
                            raise OperationalError("server returned a non-query stream block")
                        identifier = block.query_result.resultSetUUID
                        if not identifier or (result_uuid and result_uuid != identifier):
                            raise OperationalError("server returned inconsistent result set identifiers")
                        result_uuid = identifier
                        if (self._prefetched_metadata is None
                                and block.query_result.column_metadata
                                and len(block.query_result.column_metadata) == len(block.query_result.labels)):
                            self._prefetched_result_uuid = identifier
                            self._prefetched_metadata = list(block.query_result.column_metadata)
                        flags.update(block.flag.split("|") if block.flag else ())
                        if flags.difference({_ROW_BY_ROW, _LAST_BLOCK}):
                            raise NotSupportedError(f"unsupported query stream mode: {block.flag}")
                        buffered.extend(block.query_result.rows)

                connection._query(request, receive, lambda: bool(result_uuid))
                if not result_uuid:
                    raise OperationalError("server returned an empty query stream")
                codes = self._read_description(result_uuid)
                self._rows = self._decode_rows(buffered, codes, result_uuid)
                if _ROW_BY_ROW in flags and _LAST_BLOCK not in flags and buffered:
                    self._rows.extend(self._fetch_result_rows(result_uuid, codes, size=1))
                self.rowcount = len(self._rows)
                return self
            if route == "update":
                response = connection._invoke("executeUpdate", request)
                if return_generated_keys:
                    generated_statement_uuid = response.uuid
                result_kind = response.WhichOneof("result")
                if result_kind == "int_value":
                    self.rowcount = response.int_value
                elif result_kind == "query_result":
                    result_uuid = response.query_result.resultSetUUID
                    if not result_uuid:
                        raise OperationalError("server returned an empty update result set")
                    codes = self._read_description(result_uuid)
                    self._rows = self._fetch_result_rows(result_uuid, codes, first_page=response)
                    self.rowcount = len(self._rows)
                else:
                    raise OperationalError("server returned an invalid update result")
                if return_generated_keys:
                    generated_result_uuid = self._read_generated_keys(generated_statement_uuid)
                    if generated_result_uuid:
                        self._buffer_generated_keys(generated_result_uuid)
                return self
            if route == "update_result":
                if connection._has_hydrated_clob and bindings and not has_stream_bindings:
                    for index, (setter, values) in enumerate(bindings, 1):
                        if setter == "Bytes":
                            raise NotSupportedError(
                                "binary parameters cannot be safely rebound after CLOB hydration"
                            )
                        connection._call(
                            pb.RES_PREPARED_STATEMENT, statement_uuid, pb.CALL_SET, setter,
                            [pb.ParameterValue(int_value=index), *values],
                        )
                    request.ClearField("parameters")
                response = connection._invoke("executeUpdate", request)
                if response.flag != "UPDATE_RESULT_SET" or not response.uuid:
                    raise OperationalError("server returned an invalid update result set")
                result_uuid = response.uuid
                self._read_result(result_uuid)
                return self
            if return_generated_keys:
                response = connection._invoke("executeUpdate", request)
                if response.WhichOneof("result") != "int_value":
                    raise OperationalError("server returned an invalid generated-key update result")
                self.rowcount = response.int_value
                generated_statement_uuid = response.uuid
                generated_result_uuid = self._read_generated_keys(generated_statement_uuid)
                if generated_result_uuid:
                    self._buffer_generated_keys(generated_result_uuid)
                return self
            if bindings:
                if connection._has_hydrated_clob:
                    for index, (setter, values) in enumerate(bindings, 1):
                        if setter == "Bytes":
                            raise NotSupportedError(
                                "binary parameters cannot be safely rebound after CLOB hydration"
                            )
                        connection._call(
                            pb.RES_PREPARED_STATEMENT, statement_uuid, pb.CALL_SET, setter,
                            [pb.ParameterValue(int_value=index), *values],
                        )
                else:
                    # Generic callResource setters cannot distinguish raw bytes from serialized
                    # containers. The typed addBatch operation binds without executing SQL;
                    # clearBatch removes the staged batch, retaining JDBC parameter values.
                    response = connection._invoke("executeUpdate", pb.StatementRequest(
                        session=connection._session, sql=operation, statementUUID=statement_uuid,
                        parameters=typed_parameters,
                        properties=[pb.PropertyEntry(key="PREPARED_STATEMENT_ADD_BATCH_FLAG", bool_value=True)],
                    ))
                    if response.type != pb.UUID_STRING or response.uuid_value != statement_uuid:
                        raise OperationalError("server did not acknowledge parameter staging")
                    connection._call(pb.RES_PREPARED_STATEMENT, statement_uuid, pb.CALL_CLEAR, "Batch")
            has_result = connection._scalar(pb.RES_PREPARED_STATEMENT, statement_uuid, pb.CALL_EXECUTE)
            if has_result:
                result_uuid = connection._scalar(pb.RES_PREPARED_STATEMENT, statement_uuid, pb.CALL_GET, "ResultSet")
                if not isinstance(result_uuid, str) or not result_uuid:
                    raise OperationalError("server returned an invalid result set identifier")
                self._read_result(result_uuid)
            else:
                self.rowcount = connection._scalar(pb.RES_PREPARED_STATEMENT, statement_uuid, pb.CALL_GET, "UpdateCount")
        except BaseException:
            failed = True
            self._reset()
            raise
        finally:
            cleanup_error = None
            if result_uuid and streamed_query:
                try:
                    connection._call(
                        pb.RES_RESULT_SET, result_uuid, pb.CALL_GET, "Statement",
                        next_call=pb.TargetCall(callType=pb.CALL_CLOSE),
                    )
                except Exception as error:
                    cleanup_error = error
            for resource, identifier in (
                (pb.RES_RESULT_SET, result_uuid),
                (pb.RES_RESULT_SET, generated_result_uuid),
                (pb.RES_PREPARED_STATEMENT, statement_uuid),
                (pb.RES_PREPARED_STATEMENT, generated_statement_uuid),
            ):
                if identifier:
                    try:
                        connection._call(resource, identifier, pb.CALL_CLOSE)
                    except Exception as error:
                        if cleanup_error is None:
                            cleanup_error = error
            if cleanup_error is not None and not failed:
                self._reset()
                raise cleanup_error
        return self

    def _read_generated_keys(self, statement_uuid):
        if not statement_uuid:
            raise OperationalError("server returned no generated-key statement")
        identifier = self.connection._scalar(
            pb.RES_PREPARED_STATEMENT, statement_uuid, pb.CALL_GET, "GeneratedKeys",
        )
        if identifier is None or identifier == "":
            self.generated_keys = ()
            return ""
        if not isinstance(identifier, str):
            raise OperationalError("server returned an invalid generated-key result set")
        return identifier

    def _buffer_generated_keys(self, identifier):
        reader = Cursor(self.connection)
        try:
            reader._read_result(identifier)
            self.generated_keys = tuple(reader._rows)
            self.lastrowid = self.generated_keys[0][0] if self.generated_keys else None
        finally:
            reader._invalidate()

    def _metadata(self, identifier, name, index=None, *, call_type=pb.CALL_GET):
        if identifier == self._prefetched_result_uuid and self._prefetched_metadata is not None:
            if name == "ColumnCount" and index is None:
                return len(self._prefetched_metadata)
            fields = {
                "ColumnLabel": "label", "ColumnName": "name", "ColumnType": "jdbc_type",
                "ColumnTypeName": "type_name", "ColumnDisplaySize": "display_size",
                "Precision": "precision", "Scale": "scale", "Nullable": "nullable",
                "ReadOnly": "read_only",
            }
            field = fields.get(name)
            if field and index is not None and 1 <= index <= len(self._prefetched_metadata):
                column = self._prefetched_metadata[index - 1]
                if column.HasField(field):
                    return getattr(column, field)
        params = [] if index is None else [pb.ParameterValue(int_value=index)]
        return self.connection._scalar(
            pb.RES_RESULT_SET, identifier, pb.CALL_GET, "MetaData",
            next_call=pb.TargetCall(callType=call_type, resourceName=name, params=params),
        )

    def _read_description(self, identifier):
        count = self._metadata(identifier, "ColumnCount")
        columns = []
        codes = []
        for index in range(1, count + 1):
            code = self._metadata(identifier, "ColumnType", index)
            if code not in _SCALAR_TYPES:
                raise NotSupportedError(f"unsupported JDBC result type: {code}")
            nullable = self._metadata(identifier, "Nullable", index, call_type=pb.CALL_IS)
            columns.append((
                self._metadata(identifier, "ColumnLabel", index), code,
                self._metadata(identifier, "ColumnDisplaySize", index), None,
                self._metadata(identifier, "Precision", index),
                self._metadata(identifier, "Scale", index),
                None if nullable == 2 else bool(nullable),
            ))
            codes.append(code)
        self.description = tuple(columns)
        return codes

    def _decode_rows(self, rows, codes, identifier):
        decoded_rows = []
        clob_columns = {}
        mysql_text_refs = self.connection._details.url.startswith(("jdbc:mysql:", "jdbc:mariadb:"))
        for row in rows:
            columns = row.columns if hasattr(row, "columns") else row
            if len(columns) != len(codes):
                raise OperationalError("server returned an invalid row width")
            values = []
            for index, (value, code) in enumerate(zip(columns, codes), 1):
                decoded = decode_column(value, code)
                if isinstance(decoded, str) and decoded.startswith(_CLOB_PREFIX):
                    if index not in clob_columns:
                        clob_columns[index] = code in (2005, 2011) or (
                            mysql_text_refs and code in (-1, 12) and
                            self._metadata(identifier, "ColumnTypeName", index).upper() in _MYSQL_TEXT_TYPES
                        )
                    if clob_columns[index]:
                        decoded = self.connection._hydrate_clob(decoded)
                        self.connection._has_hydrated_clob = True
                values.append(decoded)
            decoded_rows.append(tuple(values))
        return decoded_rows

    def _fetch_result_rows(self, identifier, codes, *, first_page=None, size=100):
        rows = []
        page = first_page
        while True:
            if page is None:
                page = self.connection._invoke("fetchNextRows", pb.ResultSetFetchRequest(
                    session=self.connection._session, resultSetUUID=identifier, size=size,
                ))
            if page.WhichOneof("result") != "query_result":
                raise OperationalError("server returned an invalid result-set page")
            rows.extend(self._decode_rows(page.query_result.rows, codes, identifier))
            flags = page.flag.split("|")
            if _LAST_BLOCK in flags or (page is not first_page and not page.query_result.rows):
                return rows
            if _ROW_BY_ROW in flags:
                size = 1
            page = None

    def _read_result(self, identifier):
        codes = self._read_description(identifier)
        self._rows = self._fetch_result_rows(identifier, codes)
        self.rowcount = len(self._rows)

    def executemany(self, operation: str, seq_of_parameters) -> "Cursor":
        self._check()
        self._reset()
        total = 0
        for parameters in seq_of_parameters:
            self.execute(operation, parameters)
            if self.description is not None:
                self._reset()
                raise NotSupportedError("executemany does not support statements returning rows")
            if self.rowcount < 0:
                total = -1
            elif total >= 0:
                total += self.rowcount
        self.rowcount = total
        return self

    def _check_result(self):
        self._check()
        if self.description is None:
            raise ProgrammingError("no query result is available")

    def fetchone(self):
        self._check_result()
        if self._position >= len(self._rows):
            return None
        row = self._rows[self._position]
        self._position += 1
        return row

    def fetchmany(self, size=None):
        self._check_result()
        size = self.arraysize if size is None else size
        if isinstance(size, bool) or not isinstance(size, int) or size < 0:
            raise ProgrammingError("fetch size must be a nonnegative integer")
        end = min(len(self._rows), self._position + size)
        rows = self._rows[self._position:end]
        self._position = end
        return rows

    def fetchall(self):
        self._check_result()
        rows = self._rows[self._position:]
        self._position = len(self._rows)
        return rows

    def callproc(self, procname, parameters=()):
        self._check()
        raise NotSupportedError("stored procedures are not supported")

    def nextset(self):
        self._check()
        raise NotSupportedError("multiple result sets are not supported")

    def setinputsizes(self, sizes):
        self._check()

    def setoutputsize(self, size, column=None):
        self._check()

    def __iter__(self):
        self._check_result()
        return self

    def __next__(self):
        row = self.fetchone()
        if row is None:
            raise StopIteration
        return row

    def __enter__(self):
        self._check()
        return self

    def __exit__(self, exc_type, exc, traceback):
        self.close()
        return False


class Savepoint:
    """A savepoint handle associated with one connection."""

    def __init__(self, connection: Connection, identifier: str, transaction_generation: int):
        self._connection = connection
        self._identifier = identifier
        self._transaction_generation = transaction_generation
        self._released = False


@dataclass(frozen=True)
class Xid:
    """Portable XA transaction identifier."""

    format_id: int
    global_transaction_id: bytes
    branch_qualifier: bytes = b""

    def __post_init__(self):
        if isinstance(self.format_id, bool) or not isinstance(self.format_id, int):
            raise TypeError("format_id must be an integer")
        for field, value in (("global_transaction_id", self.global_transaction_id),
                             ("branch_qualifier", self.branch_qualifier)):
            if not isinstance(value, bytes):
                raise TypeError(f"{field} must be bytes")
            if len(value) > 64:
                raise ValueError(f"{field} exceeds the 64-byte XA limit")
