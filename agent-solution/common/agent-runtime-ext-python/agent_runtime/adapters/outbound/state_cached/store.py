# coding: utf-8

"""缓存回源的状态存储：读优先命中缓存，未命中回源数据库并回填。

## 缓存侧失败一律不改变数据库侧结果

刷新、回填、删除三处的失败都只记警告。缓存是**派生态**——
它错了下次读回源就好，而让它把数据库侧已经成功的结果变成失败，
等于用一个可重建的东西否决一个持久的事实。

## 副作用顺序：先数据库后缓存

写与删都是这个顺序，与存量一致。反过来（先删缓存后删库）会在两步之间
留一个窗口：此时读会回源到还没删的库并把它回填进缓存，删除等于没发生。
"""
from __future__ import annotations

import logging
from typing import Any, Optional

from agent_runtime.adapters.outbound.state_cached.fallback import CacheVerdict, decide
from agent_runtime.ports.json_cache import JsonCachePort
from agent_runtime.ports.state_store import StateRecord, StateStorePort

_logger = logging.getLogger(__name__)

#: 缓存键前缀的默认值，与存量一致。
DEFAULT_KEY_PREFIX = "runtime"


class CachedStateStore:
    """把数据库存储与缓存组合成一个读写面。"""

    def __init__(
        self,
        *,
        db_store: StateStorePort,
        cache_store: JsonCachePort,
        key_prefix: str = DEFAULT_KEY_PREFIX,
    ) -> None:
        self._db = db_store
        self._cache = cache_store
        self._prefix = key_prefix

    def _cache_key(self, namespace: str, key: str) -> str:
        return f"{self._prefix}:{namespace}:{key}"

    async def write(
        self,
        namespace: str,
        key: str,
        value: dict[str, Any],
        ttl_seconds: Optional[int] = None,
        metadata: Optional[dict[str, Any]] = None,
    ) -> None:
        await self._db.write(namespace, key, value, ttl_seconds=ttl_seconds, metadata=metadata)
        try:
            await self._cache.set_json(self._cache_key(namespace, key), value, ex=ttl_seconds)
        except Exception as exc:
            _logger.warning(
                "缓存刷新失败，数据库侧已写入：namespace=%s key=%s err=%s", namespace, key, exc
            )

    async def read(self, namespace: str, key: str) -> Optional[StateRecord]:
        cache_key = self._cache_key(namespace, key)
        try:
            decision = decide(await self._cache.get_json(cache_key))
            if decision.verdict in (CacheVerdict.HIT_LEGACY_WRAPPED, CacheVerdict.HIT_PLAIN):
                return StateRecord(
                    namespace=namespace,
                    key=key,
                    value=decision.value or {},
                    metadata=decision.metadata,
                )
            if decision.verdict is CacheVerdict.UNEXPECTED_SHAPE:
                _logger.warning(
                    "缓存载荷形态非预期，回源数据库：namespace=%s key=%s", namespace, key
                )
        except Exception as exc:
            # **吞掉而不是上抛**：缓存读失败时数据库仍是可用的真相来源。
            _logger.warning("缓存读失败，回源数据库：namespace=%s key=%s err=%s", namespace, key, exc)

        record = await self._db.read(namespace, key)
        if record is None:
            return None
        try:
            await self._cache.set_json(cache_key, record.value, ex=record.ttl_seconds)
        except Exception as exc:
            _logger.warning(
                "缓存回填失败，仍返回数据库结果：namespace=%s key=%s err=%s", namespace, key, exc
            )
        return record

    async def remove(self, namespace: str, key: str) -> None:
        await self._db.remove(namespace, key)
        try:
            await self._cache.delete(self._cache_key(namespace, key))
        except Exception as exc:
            _logger.warning(
                "缓存删除失败，数据库侧已删除：namespace=%s key=%s err=%s", namespace, key, exc
            )
