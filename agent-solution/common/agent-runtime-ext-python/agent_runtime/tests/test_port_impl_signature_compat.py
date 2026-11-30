# coding: utf-8

"""端口契约与其实现的**签名兼容性**判据。

## 这条判据防的是哪一类失效

端口是结构化子类型协议——实现方不继承、不 import 本包，方法面对上即可。代价是
**签名分叉不会在导入期报错**：实现少一个关键字参数，照端口契约写的调用方一路通过
类型检查与单测，直到运行时抛 `TypeError`。

已实证一例：条件写入的过期参数在容错装饰器上被漏掉，而生产装配一律裹该装饰器、
唯一的调用方按契约传了它——「到期转终态领取」整条路径在真实存储装配下 100% 失败，
而全仓测试无一转红（单测直接用未裹装饰器的实现）。

## 为什么不靠类型检查

类型检查确实报了这处，但它落在「已知问题」清单里被长期挂起，且检查器未接进交付门禁。
**登记在清单里的问题不会自己变红**——它需要一条会失败的判据。

## 判据形态

对每个端口方法，逐个比对实现的签名：实现必须能接受端口声明的全部参数。
不要求参数名顺序完全一致（实现可以更宽松），但**端口有的关键字参数，实现必须有**。
"""
from __future__ import annotations

import inspect

import pytest

from agent_runtime.adapters.outbound.cache_redis.customer import CustomerRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.resilient import ResilientRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient
from agent_runtime.ports.cache import RuntimeRedisClient

#: 待核的实现。新增实现时加进来——**漏加等于该实现不受本判据保护**。
IMPLEMENTATIONS = [
    StandaloneRuntimeRedisClient,
    ResilientRuntimeRedisClient,
    CustomerRuntimeRedisClient,
]


def _port_methods() -> list[str]:
    return [
        name for name, obj in inspect.getmembers(RuntimeRedisClient, inspect.isfunction)
        if not name.startswith("_")
    ]


def _keyword_params(func) -> set[str]:
    """取一个可调用对象接受的关键字参数名（不含 self）。"""
    sig = inspect.signature(func)
    return {
        n for n, p in sig.parameters.items()
        if n != "self" and p.kind in (p.KEYWORD_ONLY, p.POSITIONAL_OR_KEYWORD)
    }


@pytest.mark.parametrize("impl", IMPLEMENTATIONS, ids=lambda c: c.__name__)
def test_impl_accepts_every_parameter_the_port_declares(impl) -> None:
    """实现必须接受端口声明的全部参数。

    **这条判据能失败**：把任一实现的某个关键字参数删掉立刻转红——而那正是
    条件写入的过期参数此前的形态。
    """
    missing: list[str] = []
    for name in _port_methods():
        port_fn = getattr(RuntimeRedisClient, name, None)
        impl_fn = getattr(impl, name, None)
        if port_fn is None or impl_fn is None:
            continue
        gap = _keyword_params(port_fn) - _keyword_params(impl_fn)
        if gap:
            missing.append(f"{name}() 缺 {sorted(gap)}")
    assert not missing, (
        f"{impl.__name__} 与端口契约签名分叉：{'；'.join(missing)}。"
        "结构化子类型不会在导入期报错，这类分叉只在运行时以 TypeError 显形"
    )


@pytest.mark.parametrize("impl", IMPLEMENTATIONS, ids=lambda c: c.__name__)
def test_impl_implements_every_port_method(impl) -> None:
    """实现必须具备端口的全部方法——少一个同样只在运行时才显形。"""
    absent = [n for n in _port_methods() if not hasattr(impl, n)]
    assert not absent, f"{impl.__name__} 缺端口方法：{absent}"


def test_the_guard_itself_reads_a_nonempty_port_surface() -> None:
    """守卫自身的阴性对照：端口方法面不得为空。

    若上面两条判据在方法面为空时也「通过」，它们就退化成了恒真——
    本项目已实证过多条这样的判据（扫描不存在的目录、空集恒真）。
    """
    methods = _port_methods()
    assert len(methods) >= 4, f"端口方法面读数异常（{methods}），上面两条判据可能在空集上恒真"
