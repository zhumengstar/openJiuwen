"""插件注册表：名称到实现的统一映射，供 processing / metrics / evaluation 复用。"""

from __future__ import annotations

import re
import threading
from collections.abc import Iterator, Mapping
from types import MappingProxyType
from typing import Generic, TypeVar

from .errors import ErrorCode, ObserveError

T = TypeVar("T")

_NAME = re.compile(r"^[a-z0-9][a-z0-9_.-]*$")


class Registry(Generic[T]):
    """线程安全的具名注册表；名称统一去空格并转小写。"""

    def __init__(self, name: str) -> None:
        self.name = name
        self._items: dict[str, T] = {}
        self._lock = threading.RLock()

    def _key(self, value: str) -> str:
        if not isinstance(value, str):
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT,
                f"{self.name} 名称必须是字符串",
                detail={"name": repr(value)},
            )
        key = value.strip().lower()
        if not _NAME.match(key):
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT,
                f"{self.name} 名称非法: {value!r}",
                detail={"pattern": _NAME.pattern},
            )
        return key

    def register(self, name: str, item: T) -> T:
        """注册实现；重名直接报错，避免加载顺序造成静默覆盖。"""

        key = self._key(name)
        with self._lock:
            if key in self._items:
                raise ObserveError(
                    ErrorCode.CONFLICT,
                    f"{self.name} 已注册: {key}",
                    detail={"name": key},
                )
            self._items[key] = item
        return item

    def get(self, name: str) -> T:
        key = self._key(name)
        with self._lock:
            item = self._items.get(key)
        if item is None:
            raise ObserveError(
                ErrorCode.NOT_FOUND,
                f"{self.name} 不存在: {key}",
                detail={"name": key, "available": list(self.names())},
            )
        return item

    def try_get(self, name: str) -> T | None:
        key = self._key(name)
        with self._lock:
            return self._items.get(key)

    def unregister(self, name: str) -> T:
        key = self._key(name)
        with self._lock:
            item = self._items.pop(key, None)
        if item is None:
            raise ObserveError(
                ErrorCode.NOT_FOUND, f"{self.name} 不存在: {key}", detail={"name": key}
            )
        return item

    def names(self) -> tuple[str, ...]:
        with self._lock:
            return tuple(sorted(self._items))

    def snapshot(self) -> Mapping[str, T]:
        """只读快照，用于遍历/展示而不暴露内部字典。"""

        with self._lock:
            return MappingProxyType(dict(self._items))

    def __contains__(self, name: object) -> bool:
        if not isinstance(name, str):
            return False
        try:
            key = self._key(name)
        except ObserveError:
            return False
        with self._lock:
            return key in self._items

    def __iter__(self) -> Iterator[str]:
        return iter(self.names())

    def __len__(self) -> int:
        with self._lock:
            return len(self._items)


__all__ = ["Registry"]
