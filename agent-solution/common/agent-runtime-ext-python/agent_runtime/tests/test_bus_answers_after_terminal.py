# coding: utf-8
# 判据经装配产物取消费者与投递端（`lifecycle._consumer`、`_delivery`），驱动受理点确认那条真路径。
# pylint: disable=protected-access

"""终态后投影严格对齐 Java，包括用户明确要求保留的重投问题。

装配照参考宿主（`test_bus_bridge_request_fidelity._Bus`：真协议库处理器、真桥、`build_bus_consumer`、真状态投影器），
准入与投影记录进程内与 Redis 两版都跑。期望值来源写在各判据文档串里，不取自被测代码。
"""
from __future__ import annotations

from typing import Any

import pytest

pytestmark = pytest.mark.anyio


def _stores(kind: str) -> dict[str, Any]:
    if kind == "memory":
        return {}
    from agent_runtime.adapters.outbound.bus.redis_admission import (
        RedisAdmissionStore,
        RedisProjectionStore,
    )
    from agent_runtime.tests.doubles import ConformingCache

    cache = ConformingCache()
    return {
        "admission_store": RedisAdmissionStore(cache, ttl_s=604800),  # type: ignore[arg-type]
        "projection_store": RedisProjectionStore(cache, ttl_s=604800),  # type: ignore[arg-type]
    }
