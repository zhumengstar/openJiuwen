"""FEAT-014 frozen, public-safe knowledge-build demonstration data."""

from __future__ import annotations

import json
import re
from copy import deepcopy
from pathlib import Path

TRACE_PATH = Path(__file__).with_name("knowledge-build-trace.json")
STAGES = ("source", "profile", "mapping", "validation", "materialization", "snapshot", "provenance", "probe")
WINDOWS_PATH = re.compile(r"[A-Za-z]:[\\/]")


class TraceError(ValueError):
    """A public-safe frozen trace validation error."""


def _assert_public_safe(value: object) -> None:
    text = json.dumps(value, ensure_ascii=False)
    credential_markers = ("api" + "_" + "key", "bear" + "er ")
    if WINDOWS_PATH.search(text) or any(
        marker in text.lower() for marker in credential_markers
    ):
        raise TraceError("演示轨迹包含不允许公开的本机路径或凭据信息")


def validate_trace(trace: dict) -> None:
    if trace.get("schema_version") != "knowledge-build-trace/v1":
        raise TraceError("演示轨迹版本不受支持")
    sheets = trace.get("source", {}).get("sheets", [])
    if len(sheets) != 6 or sum(bool(item.get("included")) for item in sheets) != 5:
        raise TraceError("演示轨迹的 Sheet 角色不完整")
    if tuple(item.get("id") for item in trace.get("stages", [])) != STAGES:
        raise TraceError("演示轨迹阶段顺序不正确")
    metrics = trace.get("metrics", {})
    if metrics.get("nodes") != 251 or metrics.get("node_types") != {"PERSON": 200, "ORG_UNIT": 51}:
        raise TraceError("演示轨迹节点统计不一致")
    if metrics.get("edges") != 679 or metrics.get("edge_types") != {
        "MEMBER_OF": 379,
        "REPORTS_TO": 199,
        "LEADS": 51,
        "PART_OF": 50,
    }:
        raise TraceError("演示轨迹关系统计不一致")
    for item in [*trace.get("graph", {}).get("nodes", []), *trace.get("graph", {}).get("edges", [])]:
        if not item.get("sources"):
            raise TraceError("图谱元素缺少可定位的来源引用")
        for ref in item["sources"]:
            if not all(ref.get(field) for field in ("sheet", "record", "rule")):
                raise TraceError("图谱元素缺少可定位的来源引用")
    if trace.get("failure", {}).get("stage") != "validation":
        raise TraceError("失败演示必须停在 Validation")
    employee_014 = next(
        (item for item in trace.get("graph", {}).get("nodes", []) if item.get("id") == "P015"),
        None,
    )
    if not employee_014 or employee_014.get("label") != "员工014" or len(employee_014.get("sources", [])) < 2:
        raise TraceError("员工014示例缺少人物或多来源证据")
    expected_probe = next(
        (item for item in trace.get("probes", []) if item.get("question") == "算法工程部负责人是谁？"),
        None,
    )
    if not expected_probe or expected_probe.get("answer") != "员工014":
        raise TraceError("固定 Probe 结果不正确")
    _assert_public_safe(trace)


def load_trace() -> dict:
    try:
        trace = json.loads(TRACE_PATH.read_text(encoding="utf-8"))
        validate_trace(trace)
    except (OSError, json.JSONDecodeError) as exc:
        raise TraceError("演示轨迹暂时不可用") from exc
    return deepcopy(trace)


def run_probe(question: str) -> dict:
    normalized = question.strip()
    for probe in load_trace()["probes"]:
        if probe["question"] == normalized:
            return deepcopy(probe)
    return {"question": normalized, "status": "empty", "answer": "未找到匹配的图谱知识。", "focus": []}
