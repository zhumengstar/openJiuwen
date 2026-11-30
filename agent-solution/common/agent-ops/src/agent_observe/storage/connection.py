"""连接管理与驱动适配：懒加载驱动、连接池、健康检查与失败重连。"""

from __future__ import annotations

import time
from contextlib import contextmanager, suppress
from queue import Empty, LifoQueue
from threading import BoundedSemaphore
from typing import Any, Iterator, Mapping, Protocol, runtime_checkable

from ..common.config import DataSourceSettings
from ..common.errors import ErrorCode, ObserveError


@runtime_checkable
class Connection(Protocol):
    """一条物理连接（由驱动适配器提供）。"""

    def command(
        self,
        sql: str,
        params: Mapping[str, Any] | None = None,
    ) -> Any:
        ...

    def query(
        self,
        sql: str,
        params: Mapping[str, Any] | None = None,
    ) -> list[dict[str, Any]]:
        ...

    def ping(self) -> bool:
        ...

    def close(self) -> None:
        ...


@runtime_checkable
class DriverAdapter(Protocol):
    """驱动适配器：把统一配置翻译成具体客户端。"""

    name: str

    def connect(self, settings: DataSourceSettings) -> Connection:
        ...


_ADAPTERS: dict[str, DriverAdapter] = {}


def register_adapter(adapter: DriverAdapter) -> None:
    if not getattr(adapter, "name", ""):
        raise ObserveError(ErrorCode.INVALID_ARGUMENT, "适配器必须声明 name")
    _ADAPTERS[adapter.name] = adapter


def available_adapters() -> tuple[str, ...]:
    return tuple(sorted(_ADAPTERS))


def get_adapter(name: str) -> DriverAdapter:
    key = str(name).strip().lower()
    try:
        return _ADAPTERS[key]
    except KeyError as exc:
        raise ObserveError(
            ErrorCode.STORAGE_DRIVER_MISSING,
            f"未注册的存储驱动: {name!r}",
            detail={"registered": list(available_adapters())},
        ) from exc


_CONNECT_ERROR: dict[str, ErrorCode] = {
    "clickhouse": ErrorCode.CLICKHOUSE_CONNECT_FAILED,
    "doris": ErrorCode.DORIS_CONNECT_FAILED,
    "mysql": ErrorCode.MYSQL_CONNECT_FAILED,
    "postgresql": ErrorCode.POSTGRESQL_CONNECT_FAILED,
    "gaussdb": ErrorCode.GAUSSDB_CONNECT_FAILED,
}


class ConnectionPool:
    """轻量连接池：LIFO 空闲队列 + 信号量限流 + ping 健康检查。

    - 取连接时优先复用空闲连接，ping 失败则丢弃重建；
    - 建连失败按 connect_retries 指数退避重试；
    - 查询类异常（ObserveError）归还连接，连接级异常则销毁。
    """

    def __init__(
        self,
        settings: DataSourceSettings,
        *,
        adapter: DriverAdapter | None = None,
        max_size: int | None = None,
    ) -> None:
        self._settings = settings
        self._adapter = adapter or get_adapter(settings.dialect)
        self._max_size = max_size if max_size is not None else settings.pool_size
        if self._max_size <= 0:
            raise ObserveError(ErrorCode.INVALID_ARGUMENT, f"连接池大小必须为正: {self._max_size}")
        self._idle: LifoQueue[Connection] = LifoQueue()
        self._semaphore = BoundedSemaphore(self._max_size)
        self._created = 0
        self._closed = False

    # ---- 只读属性 ----
    @property
    def dialect(self) -> str:
        return self._settings.dialect

    @property
    def size(self) -> int:
        return self._created

    @property
    def idle(self) -> int:
        return self._idle.qsize()

    @property
    def closed(self) -> bool:
        return self._closed

    # ---- 内部 ----
    def _connect(self) -> Connection:
        attempts = max(1, self._settings.connect_retries + 1)
        last: ObserveError | None = None
        for attempt in range(attempts):
            try:
                conn = self._adapter.connect(self._settings)
            except ObserveError as exc:
                last = exc
            except Exception as exc:  # 驱动抛出的非平台异常
                last = ObserveError(
                    _CONNECT_ERROR.get(self.dialect, ErrorCode.UNKNOWN),
                    f"连接 {self.dialect} 失败: {exc}",
                    detail={"host": self._settings.host, "port": self._settings.port},
                )
            else:
                self._created += 1
                return conn
            if attempt + 1 < attempts:
                time.sleep(min(0.05 * (2**attempt), 1.0))
        if last is None:
            raise ObserveError(
                _CONNECT_ERROR.get(self.dialect, ErrorCode.UNKNOWN),
                f"连接 {self.dialect} 失败（未产生异常信息）",
            )
        raise last

    def _discard(self, conn: Connection) -> None:
        self._created = max(0, self._created - 1)
        with suppress(Exception):
            conn.close()

    def _release(self, conn: Connection) -> None:
        """归还连接：池已关闭时直接销毁，避免关闭后仍回收到空闲队列。"""
        if self._closed:
            self._discard(conn)
        else:
            self._idle.put(conn)

    def _borrow(self) -> Connection:
        try:
            conn = self._idle.get_nowait()
        except Empty:
            return self._connect()
        try:
            healthy = conn.ping()
        except Exception:
            healthy = False
        if healthy:
            return conn
        self._discard(conn)
        return self._connect()

    @contextmanager
    def acquire(self) -> Iterator[Connection]:
        if self._closed:
            raise ObserveError(ErrorCode.UNSUPPORTED_OPERATION, "连接池已关闭")
        if not self._semaphore.acquire(timeout=self._settings.acquire_timeout):
            raise ObserveError(
                ErrorCode.STORAGE_POOL_EXHAUSTED,
                f"获取 {self.dialect} 连接超时（pool_size={self._max_size}）",
                detail={"timeout": self._settings.acquire_timeout},
            )

        conn: Connection | None = None
        try:
            conn = self._borrow()
            yield conn
        except ObserveError:
            # 查询/参数类异常不销毁连接
            if conn is not None:
                self._release(conn)
                conn = None
            raise
        except BaseException:
            if conn is not None:
                self._discard(conn)
                conn = None
            raise
        finally:
            if conn is not None:
                self._release(conn)
            self._semaphore.release()

    def close(self) -> None:
        self._closed = True
        while True:
            try:
                conn = self._idle.get_nowait()
            except Empty:
                break
            self._discard(conn)

    def __repr__(self) -> str:
        return (
            f"ConnectionPool(dialect={self.dialect!r}, max_size={self._max_size}, "
            f"created={self.size}, idle={self.idle})"
        )


__all__ = [
    "Connection",
    "ConnectionPool",
    "DriverAdapter",
    "available_adapters",
    "get_adapter",
    "register_adapter",
]
