from __future__ import annotations

import csv
from pathlib import Path

import pytest

from intent_ingestion import InputIssue, IntentIngestionService


def _write_intents(path: Path, rows: list[tuple[str, str, str]]) -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["intent_name", "intent_description", "layer"])
        writer.writerows(rows)
    return path


def _write_principles(path: Path, levels: list[tuple[str, str]]) -> Path:
    rows = "\n".join(
        f"| L{index} | {name} | {definition} |" for index, (name, definition) in enumerate(levels, start=1)
    )
    path.write_text(
        f"| 层级 | 名称 | 定义 |\n| --- | --- | --- |\n{rows}\n",
        encoding="utf-8",
    )
    return path


def test_default_principles_build_multiple_business_roots(
    tmp_path: Path,
) -> None:
    source = _write_intents(
        tmp_path / "intents.csv",
        [
            ("银行业务", "银行服务", "银行业务"),
            ("银行卡业务", "银行卡服务", "银行业务.银行卡业务"),
            ("信用卡挂失", "办理信用卡挂失", "银行业务.银行卡业务.信用卡挂失"),
            ("保险业务", "保险服务", "保险业务"),
            ("理赔业务", "保险理赔", "保险业务.理赔业务"),
            ("车险理赔", "办理车险理赔", "保险业务.理赔业务.车险理赔"),
        ],
    )
    agent = IntentIngestionService(tmp_path / "state")
    task = agent.create_task(source)

    result = agent.check_structure(task.work_id)

    assert result.passed
    assert result.principles.source.startswith("builtin://")
    assert result.summary.implicit_root is True
    assert result.summary.root_paths == ("保险业务", "银行业务")
    assert result.summary.nodes_by_level == (2, 2, 2)
    assert all(root.intent_name != "任务根" for root in result.roots)


@pytest.mark.parametrize("depth", [2, 3, 4])
def test_custom_principles_control_allowed_depth(
    tmp_path: Path,
    depth: int,
) -> None:
    segments = [f"节点{index}" for index in range(1, depth + 1)]
    intents = [
        (
            segments[index - 1],
            f"第 {index} 层",
            ".".join(segments[:index]),
        )
        for index in range(1, depth + 1)
    ]
    source = _write_intents(tmp_path / f"intents-{depth}.csv", intents)
    principles = _write_principles(
        tmp_path / f"principles-{depth}.md",
        [(f"层{index}", f"第 {index} 层职责") for index in range(1, depth + 1)],
    )
    agent = IntentIngestionService(tmp_path / f"state-{depth}")
    task = agent.create_task(source, layer_principles=principles)

    result = agent.check_structure(task.work_id)

    assert result.passed
    assert result.principles.depth == depth
    assert result.principles.source.endswith("layer-principles.md")


def test_invalid_custom_principles_do_not_fall_back_to_default(
    tmp_path: Path,
) -> None:
    source = _write_intents(
        tmp_path / "intents.csv",
        [("银行业务", "银行服务", "银行业务")],
    )
    principles = tmp_path / "principles.md"
    principles.write_text(
        "| 层级 | 名称 | 定义 |\n| --- | --- | --- |\n| L2 | 业务主题 | 业务主题定义 |\n",
        encoding="utf-8",
    )
    agent = IntentIngestionService(tmp_path / "state")
    task = agent.create_task(source, layer_principles=principles)

    with pytest.raises(InputIssue, match="expected L1") as caught:
        agent.check_structure(task.work_id)

    assert caught.value.location.endswith("layer-principles.md")


def test_structure_findings_are_specific_and_deterministic(
    tmp_path: Path,
) -> None:
    source = _write_intents(
        tmp_path / "intents.csv",
        [
            ("银行业务", "银行服务", "银行业务"),
            ("银行卡业务", "银行卡服务", "银行业务.银行卡业务"),
            ("信用卡业务", "信用卡服务", "银行业务.信用卡业务"),
            ("共同名称", "第一处", "银行业务.银行卡业务.共同名称"),
            ("共同名称", "第二处", "银行业务.信用卡业务.共同名称"),
            ("空段", "路径有空段", "银行业务..空段"),
            ("超深", "路径超过三层", "银行业务.银行卡业务.子类.超深"),
            ("缺父", "父路径不存在", "保险业务.理赔业务"),
        ],
    )
    agent = IntentIngestionService(tmp_path / "state")
    task = agent.create_task(source)

    first = agent.check_structure(task.work_id)
    second = agent.check_structure(task.work_id)

    assert first == second
    assert not first.passed
    assert {finding.code for finding in first.findings} == {
        "empty_path_segment",
        "missing_parent",
        "path_too_deep",
        "same_intent_multiple_paths",
    }
    assert all(finding.intent_name for finding in first.findings)
    assert all(finding.layer for finding in first.findings)
    assert all(finding.requirement for finding in first.findings)
    assert all(finding.evidence for finding in first.findings)


def test_semantic_overlap_is_not_reported_as_a_structure_problem(
    tmp_path: Path,
) -> None:
    source = _write_intents(
        tmp_path / "intents.csv",
        [
            ("卡业务", "处理各种卡相关请求", "卡业务"),
            ("信用卡挂失", "处理卡挂失", "卡业务.信用卡挂失"),
            ("储蓄卡挂失", "同样处理卡挂失", "卡业务.储蓄卡挂失"),
        ],
    )
    principles = _write_principles(
        tmp_path / "principles.md",
        [("业务主题", "组织业务对象"), ("用户意图", "明确的用户目标")],
    )
    agent = IntentIngestionService(tmp_path / "state")
    task = agent.create_task(source, layer_principles=principles)

    result = agent.check_structure(task.work_id)

    assert result.passed
    assert result.findings == ()


def test_two_intents_cannot_share_the_same_complete_layer_path(
    tmp_path: Path,
) -> None:
    source = _write_intents(
        tmp_path / "intents.csv",
        [
            ("银行业务", "银行服务", "银行业务"),
            ("信用卡挂失", "信用卡丢失", "银行业务.卡挂失"),
            ("储蓄卡挂失", "储蓄卡丢失", "银行业务.卡挂失"),
        ],
    )
    principles = _write_principles(
        tmp_path / "principles.md",
        [("业务主题", "组织业务对象"), ("用户意图", "明确的用户目标")],
    )
    agent = IntentIngestionService(tmp_path / "state")
    task = agent.create_task(source, layer_principles=principles)

    result = agent.check_structure(task.work_id)

    assert not result.passed
    assert "duplicate_layer_path" in {item.code for item in result.findings}
    assert result.summary.node_count == 2
