from __future__ import annotations

import pytest

from intent_ingestion import InputIssue
from intent_ingestion.principles import (
    load_default_layer_principles,
    parse_layer_principles,
)


def _principles(*names: str) -> str:
    rows = "\n".join(f"| L{index} | {name} | {name}的职责 |" for index, name in enumerate(names, start=1))
    return f"| 层级 | 名称 | 定义 |\n| --- | --- | --- |\n{rows}\n"


def test_default_principles_define_0_1_0_three_levels() -> None:
    principles = load_default_layer_principles()

    assert principles.source == "builtin://intent-ingestion/layer-principles/0.1.0"
    assert principles.depth == 3
    assert [level.name for level in principles.levels] == [
        "业务领域",
        "业务主题",
        "用户意图",
    ]
    assert all(level.definition for level in principles.levels)


@pytest.mark.parametrize(
    "names",
    [
        ("领域", "用户意图"),
        ("领域", "主题", "用户意图"),
        ("领域", "价值流", "活动", "用户意图"),
    ],
)
def test_custom_principles_support_two_to_four_levels(
    names: tuple[str, ...],
) -> None:
    parsed = parse_layer_principles(_principles(*names), source="custom.md")

    assert parsed.depth == len(names)
    assert [level.name for level in parsed.levels] == list(names)


@pytest.mark.parametrize(
    ("text", "reason", "action"),
    [
        (
            "| 级别 | 名称 | 定义 |\n| --- | --- | --- |\n| L1 | 领域 | 范围 |\n",
            "missing required columns",
            "层级",
        ),
        (
            "| 层级 | 名称 | 定义 |\n| --- | --- | --- |\n| L1 | 领域 | 范围 |\n| L3 | 意图 | 目标 |\n",
            "expected L2",
            "L2",
        ),
        (
            "| 层级 | 名称 | 定义 |\n| --- | --- | --- |\n| L1 | 领域 | 范围 |\n| L2 | 领域 | 目标 |\n",
            "duplicate layer name",
            "different name",
        ),
        (
            "| 层级 | 名称 | 定义 |\n| --- | --- | --- |\n| L1 | 领域 |  |\n",
            "definition is empty",
            "describe",
        ),
    ],
)
def test_invalid_principles_are_actionable(
    text: str,
    reason: str,
    action: str,
) -> None:
    with pytest.raises(InputIssue) as caught:
        parse_layer_principles(text, source="custom.md")

    assert reason in caught.value.reason
    assert caught.value.location == "custom.md"
    assert action in caught.value.action
