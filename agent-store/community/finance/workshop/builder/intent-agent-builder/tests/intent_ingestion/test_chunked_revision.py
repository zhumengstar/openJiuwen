from __future__ import annotations

import asyncio
from dataclasses import dataclass

from intent_ingestion.feedback import FindingFeedback
from intent_ingestion.intelligence.openjiuwen_model import OpenJiuwenCatalogReviser
from intent_ingestion.models import IntentRecord


@dataclass
class _Response:
    parser_content: dict


def _rows():
    return [
        IntentRecord("信用卡", "信用卡服务", "信用卡"),
        IntentRecord("理财", "理财服务", "理财"),
        IntentRecord("基金", "基金服务", "基金"),
        IntentRecord("存款", "存款服务", "存款"),
        IntentRecord("贷款", "贷款服务", "贷款"),
    ]


def _finding(index: int, *locations: str) -> FindingFeedback:
    return FindingFeedback(
        finding_id=f"semantic-{index:016x}",
        finding_kind="description_boundary_overlap",
        status="conflict",
        affected_intents=locations,
        locations=tuple(locations),
        evidence=("描述边界重叠",),
        reason="边界重叠",
        suggestion=None,
        user_action_required="已确认，可生成修订草案",
    )


def _analysis(row: IntentRecord, *, effective: bool = True) -> dict:
    """一行 replace 分析：effective=False 时新值与当前相同（会被丢弃）。"""
    return {
        "target_layer": row.layer,
        "action": "replace",
        "new_intent_name": row.intent_name,
        "new_description": (
            row.intent_description + "；边界已按 finding 澄清" if effective else row.intent_description
        ),
        "reason": "按证据行澄清描述边界",
    }


class _ContentKeyedModel:
    """按提示词中出现的行名/意图名出分析——对任何分块/装箱策略都成立。

    每个命中的 finding 出一条分析，目标行取其首个证据行；同簇多条
    finding 的证据行互不相同时互不冲突。first_call_ineffective 用于
    模拟首轮全无效果分析的块级重试路径。
    """

    def __init__(self, rows, findings, *, first_call_ineffective: bool = False):
        self.rows = rows
        self.findings = findings
        self.first_call_ineffective = first_call_ineffective
        self.calls = []

    async def invoke(self, messages, **kwargs):
        content = messages[0]["content"]
        self.calls.append(content)
        analyses = []
        for finding in self.findings:
            hit = any(loc in content for loc in finding.locations) or any(
                name in content for name in finding.affected_intents
            )
            if not hit:
                continue
            row = self._row_of(finding)
            effective = not (self.first_call_ineffective and len(self.calls) == 1)
            analyses.append(_analysis(row, effective=effective))
        return _Response({"analyses": analyses})

    def _row_of(self, finding):
        return next(row for row in self.rows if row.layer == finding.locations[0])


def test_propose_clusters_by_evidence_overlap() -> None:
    """证据行重叠的 finding 归入同簇；翻译后逐 finding 有效覆盖。

    f0=（信用卡，理财）与 f1=（理财，基金）共享「理财」归同簇，翻译层
    对中间行「理财」优先绑定未被寻址的 f1，两条语义 finding 都有 change。
    """
    rows = _rows()
    findings = (
        _finding(0, "信用卡", "理财"),
        _finding(1, "理财", "基金"),
        _finding(2, "存款"),
        _finding(3, "贷款"),
    )
    model = _ContentKeyedModel(rows, findings)
    proposal = asyncio.run(OpenJiuwenCatalogReviser(model).propose(rows, findings, source_version=3, source_baseline=1))

    # f0/f1 同簇；f2、f3 装箱进同一批——合并为一次调用
    assert len(model.calls) == 1
    assert len(proposal.changes) == 4
    covered_ids = {change.finding_id for change in proposal.changes}
    assert covered_ids == {finding.finding_id for finding in findings}
    assert all(change.after is not None and change.after != change.before for change in proposal.changes)


def test_propose_chunk_retry_is_per_chunk() -> None:
    """首轮全无效果分析触发块级拒绝原因回灌，第二次调用全部有效。"""
    rows = _rows()
    findings = (
        _finding(0, "信用卡"),
        _finding(1, "理财"),
        _finding(2, "基金"),
    )
    model = _ContentKeyedModel(rows, findings, first_call_ineffective=True)
    proposal = asyncio.run(OpenJiuwenCatalogReviser(model).propose(rows, findings, source_version=3, source_baseline=1))

    assert len(model.calls) == 2
    assert "analysis produced no applicable change" in model.calls[1]
    assert len(proposal.changes) == 3
    assert all(change.after is not None and change.after != change.before for change in proposal.changes)
