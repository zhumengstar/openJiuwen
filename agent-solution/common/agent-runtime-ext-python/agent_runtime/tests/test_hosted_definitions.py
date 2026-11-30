# coding: utf-8

"""Feat-Func-037b 托管实例声明：构建期校验与不可变性（§12 用例 T01–T09）。

期望值全部取自详设 §2.3/§4.2 的字面契约（异常类型与文案、登记次序、默认规则、
身份判重），不由实现推出。
"""
from __future__ import annotations

import pytest

from agent_runtime.ports.hosting import (
    HostedAgentDefinitions,
    HostedAgentEntry,
)
from agent_runtime.tests.doubles import ConformingHandler


def _make_definitions():
    """T01 的登记形态：a、b 两个处理器，默认为 b。"""
    h1 = ConformingHandler()
    h2 = ConformingHandler()
    return (
        HostedAgentDefinitions.builder()
        .add("a", h1)
        .add("b", h2)
        .default_agent("b")
        .build(),
        h1,
        h2,
    )


def test_t01_entries_keep_registration_order_and_default() -> None:
    """T01：登记顺序 a、b；默认 b；entries 是元组（不可变）。"""
    defs, h1, h2 = _make_definitions()
    assert [entry.agent_id for entry in defs.entries] == ["a", "b"]
    assert defs.default_agent_id == "b"
    assert isinstance(defs.entries, tuple)
    assert defs.entries[0].handler is h1
    assert defs.entries[1].handler is h2


def test_t02_default_falls_back_to_first_entry() -> None:
    """T02：不指定默认 → 登记首项。"""
    defs = HostedAgentDefinitions.builder().add("a", ConformingHandler()).build()
    assert defs.default_agent_id == "a"


@pytest.mark.parametrize(
    "bad_name",
    ["bad/id", "", "-x", "a b", None, 1],
    ids=["slash", "empty", "leading-hyphen", "space", "none", "int"],
)
def test_t03_invalid_registration_ids_rejected(bad_name: object) -> None:
    """T03：非法名（含非字符串）全部 ValueError("Invalid hosted agent ID")。"""
    builder = HostedAgentDefinitions.builder()
    with pytest.raises(ValueError, match="Invalid hosted agent ID"):
        builder.add(bad_name, ConformingHandler())  # type: ignore[arg-type]
    # 失败不改变已登记状态：再加一个合法条目可以 build 成功
    defs = builder.add("ok", ConformingHandler()).build()
    assert [entry.agent_id for entry in defs.entries] == ["ok"]


def test_t04_duplicate_name_rejected_without_state_change() -> None:
    """T04：重名 → ValueError("Duplicate hosted agent ID: a")；原项未变。"""
    h1 = ConformingHandler()
    h3 = ConformingHandler()
    builder = HostedAgentDefinitions.builder().add("a", h1)
    with pytest.raises(ValueError, match="Duplicate hosted agent ID: a"):
        builder.add("a", h3)
    defs = builder.build()
    assert [entry.agent_id for entry in defs.entries] == ["a"]
    assert defs.entries[0].handler is h1


class _EqualHandlers(ConformingHandler):
    """相等但不同一的两个处理器对象（T05 的对照组）。"""

    def __eq__(self, other: object) -> bool:
        return isinstance(other, _EqualHandlers)


def test_t05_same_object_twice_rejected_but_equal_objects_allowed() -> None:
    """T05：同一对象登两名 → ValueError("Handler already registered as: a")；
    两个相等但不同一的对象可以同时登记。
    """
    h1 = ConformingHandler()
    builder = HostedAgentDefinitions.builder().add("a", h1)
    with pytest.raises(ValueError, match="Handler already registered as: a"):
        builder.add("c", h1)

    e1 = _EqualHandlers()
    e2 = _EqualHandlers()
    assert e1 == e2 and e1 is not e2
    defs = HostedAgentDefinitions.builder().add("a", e1).add("c", e2).build()
    assert [entry.agent_id for entry in defs.entries] == ["a", "c"]


@pytest.mark.parametrize("bad_handler", [None, object()], ids=["none", "object"])
def test_t06_handler_port_mismatch_rejected(bad_handler: object) -> None:
    """T06：处理器不满足 AgentHandler 端口 → TypeError("Hosted agent handler is required")。"""
    builder = HostedAgentDefinitions.builder()
    with pytest.raises(TypeError, match="Hosted agent handler is required"):
        builder.add("a", bad_handler)  # type: ignore[arg-type]


def test_t07_empty_builder_fails() -> None:
    """T07：空 builder → ValueError("At least one hosted agent is required")。"""
    with pytest.raises(ValueError, match="At least one hosted agent is required"):
        HostedAgentDefinitions.builder().build()


def test_t08_default_not_registered_or_invalid() -> None:
    """T08：默认未登记 → ValueError("Default hosted agent is not registered: x")；
    默认语法非法 → ValueError("Invalid default hosted agent ID")（立即失败）。
    """
    with pytest.raises(ValueError, match="Invalid default hosted agent ID"):
        HostedAgentDefinitions.builder().default_agent("bad/")

    with pytest.raises(ValueError, match="Default hosted agent is not registered: x"):
        HostedAgentDefinitions.builder().add("a", ConformingHandler()).default_agent("x").build()


def test_t09_build_is_a_snapshot_builder_stays_live() -> None:
    """T09：build 之后再 add、再 build——先前结果不受影响，新结果含后加的项。"""
    added = ConformingHandler()
    builder = HostedAgentDefinitions.builder().add("a", ConformingHandler())
    built = builder.build()
    builder.add("z", added)
    rebuilt = builder.build()
    assert [entry.agent_id for entry in built.entries] == ["a"]
    assert [entry.agent_id for entry in rebuilt.entries] == ["a", "z"]
    assert built.entries[0].handler is not added
    assert rebuilt.entries[1].handler is added
    # 已构建结果对后续变化免疫（冻结数据类 + 元组）
    assert len(built.entries) == 1


def test_entry_validation_order_name_before_handler() -> None:
    """条目校验次序（§4.2 数据注释）：名字与处理器都不合法时报名字错误。"""
    with pytest.raises(ValueError, match="Invalid hosted agent ID"):
        HostedAgentEntry("bad/id", None)  # type: ignore[arg-type]


def test_definitions_invariants_hold_on_direct_construction() -> None:
    """直接构造同样受不变量约束（§4.2 数据表：名字互异、对象互异、默认在集内）。"""
    h1 = ConformingHandler()
    entry = HostedAgentEntry("a", h1)
    with pytest.raises(ValueError, match="Duplicate hosted agent ID: a"):
        HostedAgentDefinitions(entries=(entry, entry), default_agent_id="a")
    with pytest.raises(ValueError, match="Handler already registered as: a"):
        HostedAgentDefinitions(
            entries=(entry, HostedAgentEntry("b", h1)), default_agent_id="a"
        )
    with pytest.raises(ValueError, match="Default hosted agent is not registered: x"):
        HostedAgentDefinitions(entries=(entry,), default_agent_id="x")
    with pytest.raises(ValueError, match="At least one hosted agent is required"):
        HostedAgentDefinitions(entries=(), default_agent_id="a")
