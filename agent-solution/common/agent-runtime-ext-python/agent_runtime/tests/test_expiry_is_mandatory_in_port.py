# coding: utf-8

"""「所有写入一律带过期、无例外键」的端口层守门判据。

## 判什么

`RuntimeRedisClient` 端口及其全部实现的写入方法，过期参数必须是**必填**的——
不得带默认值、不得是 `Optional`。

## 期望值来源

数据架构视图 §2.1「统一过期时间」：「所有 Redis 写入一律带过期时间，无任何例外键」，
并声明这是**端口层面的结构性保证**而非调用方自律。总体设计 §4 该端口的注给出收窄
理由：权威 `Technical-AF/docs/develop/02-features/FEAT-003-agent-task-state-cache.md` §3
把方法面交给 L2 设计，本设计据此不保留无过期的通用写入形态。

**期望值不由被测代码推出**——它来自设计文档的条文。

## 怎样才会失败

把任一写入方法的过期参数改回 `ttl_s: Optional[int] = None` 立刻转红。

## 为什么必须有这条判据

可选参数拦不住任何人：省略一个默认参数不会报错、不会被类型检查拦下、评审时也看不出来，
而它写出的键永不过期。本仓实际发生过——中断续接的等待点键就是这样混进去的，它是当时
生产代码里唯一一处无过期写入，直到删除该模块才消失。**文档声称「端口层面不可违反」而
签名是可选参数，这个缺口存在了整个开发期都没有任何东西报警。**
"""
from __future__ import annotations

import inspect
from typing import Any, get_args, get_origin

import pytest

from agent_runtime.ports.cache import RuntimeRedisClient

#: 必须强制带过期的写入方法。`setex` 的过期是位置参数，天然必填，不在此列。
#: FEAT-003-STRUCT：三个结构化写命令同口径（详设 §2.3.1：`ttl_s` 必填、正整数）。
_MANDATORY_TTL_METHODS = ("set", "setnx", "hset", "sadd", "hincrby")


def _ttl_param(func: Any) -> inspect.Parameter:
    params = inspect.signature(func).parameters
    assert "ttl_s" in params, f"{func.__qualname__} 没有过期参数"
    return params["ttl_s"]


def _is_optional(annotation: Any) -> bool:
    """判断注解是否为 Optional[...]，即联合类型里含 None。"""
    if get_origin(annotation) is None:
        return False
    return type(None) in get_args(annotation)


@pytest.mark.parametrize("method_name", _MANDATORY_TTL_METHODS)
def test_port_write_methods_require_ttl(method_name: str) -> None:
    """端口协议本身的写入方法必须要求过期参数。

    **这条判据能失败**：把 `ttl_s` 改回 `Optional[int] = None` 立刻转红。
    """
    param = _ttl_param(getattr(RuntimeRedisClient, method_name))

    assert param.default is inspect.Parameter.empty, (
        f"端口 {method_name} 的过期参数有默认值 {param.default!r}——"
        "省略它就写出永不过期的键，而省略不会报错。"
        "数据架构视图 §2.1 声称这是端口层面的结构性保证，默认值让该声称失效"
    )
    assert not _is_optional(param.annotation), (
        f"端口 {method_name} 的过期参数标注为 {param.annotation!r}，可接受 None。"
        "允许 None 等于允许无过期写入"
    )


@pytest.mark.parametrize("method_name", _MANDATORY_TTL_METHODS)
def test_all_implementations_require_ttl(method_name: str) -> None:
    """三种数据源形态的实现都必须与端口一致。

    端口收紧而某个实现仍留着默认值时，调用方拿到的是该实现的具体类型就绕过了约束。

    **这条判据能失败**：任一实现把 `ttl_s` 改回可选立刻转红。
    """
    pytest.importorskip("redis")

    from agent_runtime.adapters.outbound.cache_redis.cluster import (  # noqa: E402
        ClusterRuntimeRedisClient,
    )
    from agent_runtime.adapters.outbound.cache_redis.customer import (  # noqa: E402
        CustomerRuntimeRedisClient,
    )
    from agent_runtime.adapters.outbound.cache_redis.resilient import (  # noqa: E402
        ResilientRuntimeRedisClient,
    )
    from agent_runtime.adapters.outbound.cache_redis.standalone import (  # noqa: E402
        StandaloneRuntimeRedisClient,
    )

    impls = [
        StandaloneRuntimeRedisClient,
        ClusterRuntimeRedisClient,
        CustomerRuntimeRedisClient,
        ResilientRuntimeRedisClient,
    ]

    offending = []
    for impl in impls:
        func = getattr(impl, method_name, None)
        if func is None:
            continue  # 继承自基类的走端口那条判据
        param = inspect.signature(func).parameters.get("ttl_s")
        if param is None:
            offending.append(f"{impl.__name__}: 无过期参数")
        elif param.default is not inspect.Parameter.empty or _is_optional(param.annotation):
            offending.append(f"{impl.__name__}: {param}")

    assert not offending, (
        f"以下实现的 {method_name} 允许省略过期参数：{offending}。"
        "端口收紧了而实现没跟上，调用方持具体类型即可绕过"
    )


def test_named_governance_write_is_the_only_expiry_free_path() -> None:
    """无过期写入只允许存在于一个具名的外部治理方法上。

    数据架构视图 §2.1「管辖范围须划清」：端口另有一个具名的外部治理写入方法，
    仅供注入给 agent-core 的存储对象（DeepAgent Todolist）使用，其键不归本设计治理——
    依据权威 `FEAT-003` §5.1.4：Todolist 存储不自行设置过期时间，由外部统一管理。

    **本判据锁的是「这条豁免只有一个出口」**：通用写入不得再出现无过期形态。
    它能失败——给端口新增一个不带过期参数的通用写入方法即转红。
    """
    write_like = [
        name
        for name, member in inspect.getmembers(RuntimeRedisClient, inspect.isfunction)
        if name.startswith("set") and name not in ("setex",)
    ]

    expiry_free = []
    for name in write_like:
        params = inspect.signature(getattr(RuntimeRedisClient, name)).parameters
        ttl = params.get("ttl_s")
        if ttl is None or ttl.default is not inspect.Parameter.empty:
            expiry_free.append(name)

    assert expiry_free == [], (
        f"端口出现了可以不带过期的通用写入：{expiry_free}。"
        "无过期写入的唯一合法出口是具名的外部治理方法，通用写入面不得有第二个"
    )
