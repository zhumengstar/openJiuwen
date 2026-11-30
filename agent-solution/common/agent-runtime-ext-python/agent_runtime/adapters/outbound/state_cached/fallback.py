# coding: utf-8

"""缓存读判定：一个缓存载荷该被当成命中、当成异常形态，还是回源。

## 三种结局，判定顺序不可换

| 缓存载荷 | 结局 | 理由 |
|---|---|---|
| 字典且 `value` 键是字典 | **历史包装格式命中** | 早期写入是 `{value, metadata}` 包装；先判它，否则会被下一条当成裸字典 |
| 字典 | **裸字典命中** | 当前写入格式 |
| 非空的其它类型 | **形态非预期** | 记警告并回源；不当成命中，也不当成没有 |
| 空 | **未命中** | 回源 |

本模块在适配层而非领域层：缓存载荷形状是**缓存这一侧的实现事实**，
换掉缓存就不存在，不构成领域概念（根设计的领域层是封闭清单）。

**第一条必须排在第二条前面**：包装格式本身也是字典，顺序颠倒会把
`{"value": {...}, "metadata": ...}` 整个当成业务值返回，多包一层。
"""
from __future__ import annotations

import enum
from typing import Any, NamedTuple, Optional


class CacheVerdict(enum.Enum):
    """缓存读的四种结局。"""

    HIT_LEGACY_WRAPPED = "hit_legacy_wrapped"
    HIT_PLAIN = "hit_plain"
    UNEXPECTED_SHAPE = "unexpected_shape"
    MISS = "miss"


class CacheDecision(NamedTuple):
    """判定结果。命中时带出业务值与元数据，其余两项为空。"""

    verdict: CacheVerdict
    value: Optional[dict[str, Any]] = None
    metadata: Optional[dict[str, Any]] = None


def decide(cached: Any) -> CacheDecision:
    """按缓存载荷判结局。纯函数，不记日志、不抛异常——日志归适配层。"""
    if isinstance(cached, dict) and isinstance(cached.get("value"), dict):
        return CacheDecision(
            CacheVerdict.HIT_LEGACY_WRAPPED,
            value=cached["value"],
            metadata=cached.get("metadata"),
        )
    if isinstance(cached, dict):
        return CacheDecision(CacheVerdict.HIT_PLAIN, value=cached, metadata=None)
    if cached is not None:
        return CacheDecision(CacheVerdict.UNEXPECTED_SHAPE)
    return CacheDecision(CacheVerdict.MISS)
