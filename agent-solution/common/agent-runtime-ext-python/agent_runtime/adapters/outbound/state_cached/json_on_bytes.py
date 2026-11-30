# coding: utf-8

"""把 JSON 面的缓存端口架在既有的字节面缓存客户端上。

## 为什么要这一层，而不是让状态存储直接用字节面

状态存储存取的是业务字典。**编解码若落在存储实现里，同一份载荷会在写与读两处
各写一遍序列化**，两处一旦不一致，写进去的东西读不回来。收在本适配里只有一处。

## 编码约定

`ensure_ascii=False` 且不排序键——**与存量的 JSON 写入逐字节一致**。
排序键会改变字节序列，而存量的消费方按它当前的形态取值。
"""
from __future__ import annotations

import json
import logging
from typing import Optional

from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)


class JsonCacheOnBytes:
    """字节面缓存 → JSON 面缓存。"""

    def __init__(self, client: RuntimeRedisClient) -> None:
        self._client = client

    async def get_json(self, key: str) -> Optional[object]:
        """读并反序列化。**读不回来时返回空而不是抛异常**——

        缓存里出现坏字节是可能的（写入方换过版本、值被外部改过），
        而缓存是派生态：解不开就当没命中，回源即可。抛异常会让一条坏记录
        堵死整条读路径。
        """
        raw = await self._client.get(key)
        if raw is None:
            return None
        try:
            return json.loads(raw)
        except (ValueError, TypeError) as exc:
            _logger.warning("缓存载荷解不开，按未命中处理：key=%s err=%s", key, exc)
            return None

    async def set_json(self, key: str, value: object, ex: Optional[int] = None) -> None:
        """序列化并写入。

        **未给过期时间时走「外部治理」那条写入**：本端口不替调用方编一个默认过期，
        编出来的值会与调用方以为的不一致，而那种不一致要等到数据提前消失才被发现。
        """
        payload = json.dumps(value, ensure_ascii=False).encode("utf-8")
        if ex is None:
            await self._client.write_externally_governed(key, payload)
            return
        await self._client.setex(key, ex, payload)

    async def delete(self, *keys: str) -> None:
        """删除。逐个删——字节面端口是单键面，不引入批量语义。"""
        for key in keys:
            await self._client.delete(key)
