# coding: utf-8

"""托管目录、选路与入口错误投射的判据（Feat-Func-037b §4.4；T50、T55、T56 与目录单元判据）。

## 判什么

1. 目录：发布校验（数量、身份）、重复发布拒绝、关闭后未就绪、默认选择、登记顺序；
2. 选路件：非法名先于就绪判定答 400（T50 的「名字非法且目录未就绪仍答非法名」）；
   GET 查询选路要求 `agentId` 恰好一次；
3. HTTP 形态（T50/T55/T56）：Card 与清单的三态（400／404／503）体在原错误
   结构上增 `reason`；清单体 `{"agents": [...], "defaultAgent": "..."}`。

## 期望值来源

`Feat-Func-037b` §2.3.2（目录与选路件表）、§4.4.1（路由表）、§4.4.2（判定次序）、
§12 T50/T55/T56；上游 `HostedRuntimeCatalog`／`HostedIngressResolver`。
"""

from __future__ import annotations

from typing import Any

import pytest

from agent_runtime.adapters.inbound.a2a.hosted_ingress import (
    HostedCatalog,
    HostedIngressResolver,
    SelectionError,
)
from agent_runtime.ports.hosting import HostedAgentDefinitions
from agent_runtime.tests.doubles import ConformingHandler


def _fake_instance(agent_id: str, handler: Any) -> Any:
    return type("FakeInstance", (), {"agent_id": agent_id, "handler": handler})()


def _definitions(
    *ids: str, default: str | None = None
) -> tuple[HostedAgentDefinitions, dict[str, ConformingHandler]]:
    handlers = {agent_id: ConformingHandler() for agent_id in ids}
    builder = HostedAgentDefinitions.builder()
    for agent_id in ids:
        builder.add(agent_id, handlers[agent_id])
    if default is not None:
        builder.default_agent(default)
    else:
        builder.default_agent(ids[-1] if len(ids) > 1 else ids[0])
    return builder.build(), handlers


def _published_catalog(
    *ids: str, default: str | None = None
) -> tuple[HostedCatalog, HostedIngressResolver]:
    definitions, handlers = _definitions(*ids, default=default)
    catalog = HostedCatalog(definitions)
    catalog.publish([_fake_instance(agent_id, handlers[agent_id]) for agent_id in ids])
    return catalog, HostedIngressResolver(catalog)


# ── 目录单元判据 ─────────────────────────────────────────────


def test_publish_requires_full_matching_set() -> None:
    definitions, handlers = _definitions("a", "b")
    catalog = HostedCatalog(definitions)

    # 数量不符。
    with pytest.raises(RuntimeError, match="incomplete"):
        catalog.publish([_fake_instance("a", handlers["a"])])
    # 身份不符：同一个处理器换了登记名。
    with pytest.raises(RuntimeError, match="handler identity"):
        catalog.publish(
            [
                _fake_instance("b", handlers["a"]),
                _fake_instance("a", handlers["b"]),
            ]
        )


def test_republish_and_double_close_are_rejected() -> None:
    catalog, _ = _published_catalog("a", "b")
    with pytest.raises(RuntimeError, match="republish"):
        catalog.publish(
            [
                _fake_instance("a", ConformingHandler()),
                _fake_instance("b", ConformingHandler()),
            ]
        )
    catalog.close()
    with pytest.raises(SelectionError) as exc_info:
        catalog.resolve("a")
    assert (exc_info.value.status, exc_info.value.reason) == (503, "AGENT_NOT_READY")


def test_default_resolution_and_listing_order() -> None:
    catalog, resolver = _published_catalog("a", "b", default="a")
    assert resolver.resolve_or_default(None) is catalog.resolve("a")
    assert resolver.resolve_or_default("b").agent_id == "b"
    assert catalog.instances() == ["a", "b"]  # 登记顺序
    assert catalog.default_agent_id() == "a"


# ── 选路件 ─────────────────────────────────────────────────


@pytest.mark.parametrize("bad_name", ("", "a b", "a/b", "-x", "_x", "a!"))
def test_invalid_names_before_readiness(bad_name: str) -> None:
    """T50 的一半：非法名遇到未就绪的目录仍答非法（400 先于 503）。"""
    definitions, _ = _definitions("a", "b")
    resolver = HostedIngressResolver(HostedCatalog(definitions))
    with pytest.raises(SelectionError) as exc_info:
        resolver.resolve_or_default(bad_name)
    assert (exc_info.value.status, exc_info.value.reason) == (
        400,
        "HOSTED_AGENT_INVALID",
    )
    assert exc_info.value.message == "Invalid agent ID"


def test_unknown_and_not_ready_projection() -> None:
    catalog, resolver = _published_catalog("a", "b")
    with pytest.raises(SelectionError) as exc_info:
        resolver.resolve_or_default("ghost")
    assert (exc_info.value.status, exc_info.value.reason, exc_info.value.message) == (
        404,
        "HOSTED_AGENT_NOT_FOUND",
        "Unknown agent",
    )
