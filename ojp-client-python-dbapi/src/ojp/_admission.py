"""Process-wide admission budgets for server-side connection pools."""

import threading
from contextlib import contextmanager

import grpc

from .errors import OperationalError

MODES = ("off", "proactive", "reactive", "combined")
_pools = {}
_lock = threading.Lock()


class _Budget:
    def __init__(self):
        self.limits = {}
        self.in_flight = 0
        self.lock = threading.Lock()

    def update(self, session, cluster_health):
        clients = max(1, session.clientCount)
        nodes = max(1, sum(
            part.endswith("(UP)") for part in (session.clusterHealth or cluster_health).split(";")
        ))

        def limit(signal):
            return max(1, ((signal + clients - 1) // clients) * nodes * 9 // 10)

        proactive = limit(session.maxAdmission)
        reactive = limit(session.observedPeak or session.maxAdmission)
        with self.lock:
            for mode, value in (
                ("proactive", proactive), ("reactive", reactive),
                ("combined", min(proactive, reactive)),
            ):
                self.limits[mode] = min(value, self.limits.get(mode, value) + 1)


def _budget(conn_hash):
    with _lock:
        if conn_hash not in _pools:
            _pools[conn_hash] = _Budget()
        return _pools[conn_hash]


def update(session, cluster_health=""):
    if session.connHash and session.maxAdmission > 0:
        _budget(session.connHash).update(session, cluster_health)


@contextmanager
def admit(conn_hash, mode, in_transaction):
    if not conn_hash or mode == "off" or in_transaction:
        yield
        return
    budget = _budget(conn_hash)
    # Python's lock makes the compare and increment atomic; never wait for capacity.
    with budget.lock:
        limit = budget.limits.get(mode)
        if limit is not None and budget.in_flight >= limit:
            raise OperationalError(
                "OJP database overloaded: client admission limit reached",
                grpc_status=grpc.StatusCode.RESOURCE_EXHAUSTED,
            )
        budget.in_flight += 1
    try:
        yield
    finally:
        with budget.lock:
            budget.in_flight -= 1
