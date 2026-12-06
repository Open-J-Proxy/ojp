"""OJP DB-API 2.0 client for JDBC-backed databases."""

from .errors import (
    Warning, Error, InterfaceError, DatabaseError, DataError, OperationalError,
    IntegrityError, InternalError, ProgrammingError, NotSupportedError,
)
from ._types import (
    Date, Time, Timestamp, Binary, DateFromTicks, TimeFromTicks,
    TimestampFromTicks, STRING, BINARY, NUMBER, DATETIME, ROWID,
)
from .dbapi import Connection, Cursor, Savepoint, Xid, connect

apilevel = "2.0"
threadsafety = 1
paramstyle = "qmark"

__all__ = [
    "connect", "Connection", "Cursor", "Savepoint", "Xid", "apilevel", "threadsafety", "paramstyle",
    "Warning", "Error", "InterfaceError", "DatabaseError", "DataError",
    "OperationalError", "IntegrityError", "InternalError", "ProgrammingError",
    "NotSupportedError", "Date", "Time", "Timestamp", "Binary", "DateFromTicks",
    "TimeFromTicks", "TimestampFromTicks", "STRING", "BINARY", "NUMBER",
    "DATETIME", "ROWID",
]
