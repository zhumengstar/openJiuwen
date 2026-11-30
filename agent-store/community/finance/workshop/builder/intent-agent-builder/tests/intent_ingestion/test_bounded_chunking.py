from __future__ import annotations

import asyncio
import json

from test_chunked_revision import (
    OpenJiuwenCatalogReviser,
    _analysis,
    _finding,
)

from intent_ingestion.models import IntentRecord
from intent_ingestion.revision import apply_catalog_revision


class _ContentKeyedModel:
    """按提示词中 confirmed_findings 材料逐 finding 出分析（analyses 契约）。"""

    def __init__(self, rows, findings, *, first_call_ineffective=False):
        self.rows = rows
        self.findings = findings
        self.first_call_ineffective = first_call_ineffective
        self.calls = []

    async def invoke(self, messages, **kwargs):
        content = messages[0]["content"]
        self.calls.append(content)
        # 忠实模拟真实契约：只处理提示词 confirmed_findings 材料里的 finding
        material = json.loads(content.split("材料：\n", 1)[1])
        analyses = []
        for item in material["confirmed_findings"]:
            finding = next(f for f in self.findings if f.finding_id == item["finding_id"])
            row = next(r for r in self.rows if r.layer == finding.locations[0])
            effective = not (self.first_call_ineffective and len(self.calls) == 1)
            analyses.append(_analysis(row, effective=effective))
        response = type("R", (), {"parser_content": {"analyses": analyses}})
        return response()


# 意图名使用天干地支等互不为前缀的 token
NAMES = [
    "甲类",
    "乙类",
    "丙类",
    "丁类",
    "戊类",
    "己类",
    "庚类",
    "辛类",
    "壬类",
    "癸类",
    "子类",
    "丑类",
    "寅类",
    "卯类",
    "辰类",
]
CHUNK = 4


def test_fourteen_independent_findings_bounded_calls() -> None:
    """14 条互不重叠：调用次数 = ceil(14/4) = 4，材料互不串块。"""
    rows = [IntentRecord(NAMES[i], f"服务{i}", f"路径{i}号") for i in range(14)]
    findings = tuple(_finding(i, f"路径{i}号") for i in range(14))
    model = _ContentKeyedModel(rows, findings)
    proposal = asyncio.run(OpenJiuwenCatalogReviser(model).propose(rows, findings, source_version=3, source_baseline=1))

    assert len(model.calls) == 4  # ceil(14/4)
    # 每条 finding 名称只出现在一次调用里（材料互不串块）
    for finding in findings:
        name = finding.affected_intents[0]
        appear = sum(name in call for call in model.calls)
        assert appear == 1, f"{name} 出现在 {appear} 次调用中"
    assert len(proposal.changes) == 14


def test_fourteen_chain_findings_bounded_and_single_writer() -> None:
    """14 条链式重叠（F_i 与 F_{i+1} 共享节点）：4 次有界调用、行单写、 合并提案通过整体守卫（全部 finding 显式覆盖）。"""
    rows = [IntentRecord(NAMES[i], f"服务{i}", f"路径{i}号") for i in range(15)]
    findings = tuple(_finding(i, f"路径{i}号", f"路径{i + 1}号") for i in range(14))
    model = _ContentKeyedModel(rows, findings)
    proposal = asyncio.run(OpenJiuwenCatalogReviser(model).propose(rows, findings, source_version=3, source_baseline=1))

    assert len(model.calls) == 4  # ceil(14/4)
    # 行单写：每条证据行至多被一个 change 修改
    layers = [change.before.layer for change in proposal.changes]
    assert len(layers) == len(set(layers)) == 14
    # 合并提案整体通过守卫（14 条语义 finding 全部显式覆盖、before 一致）
    findings_map = {item.finding_id: item for item in findings}
    apply_catalog_revision(rows, proposal, findings_map)
