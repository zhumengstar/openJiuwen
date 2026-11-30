from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass

import pytest

from intent_ingestion.feedback import FindingFeedback
from intent_ingestion.intelligence.openjiuwen_model import (
    OpenJiuwenCandidateDiscoverer,
    OpenJiuwenCatalogReviser,
    OpenJiuwenConflictReviewer,
)
from intent_ingestion.models import IntentRecord
from intent_ingestion.principles import LayerDefinition, LayerPrinciples
from intent_ingestion.validation import check_intent_structure
from intent_ingestion.validation.semantic.models import SemanticCandidate


@dataclass
class Response:
    parser_content: dict


class FakeModel:
    def __init__(self, responses: list[dict]) -> None:
        self.responses = list(responses)
        self.calls = []

    async def invoke(self, messages, **kwargs):
        self.calls.append((messages, kwargs))
        return Response(self.responses.pop(0))


def _material():
    intents = (
        IntentRecord("卡业务", "卡片相关服务", "卡业务"),
        IntentRecord("信用卡挂失", "处理卡挂失", "卡业务.信用卡挂失"),
        IntentRecord("储蓄卡挂失", "处理卡挂失", "卡业务.储蓄卡挂失"),
    )
    principles = LayerPrinciples(
        "test",
        (
            LayerDefinition(1, "领域", "业务范围"),
            LayerDefinition(2, "意图", "用户目标"),
        ),
    )
    return intents, check_intent_structure(intents, principles)


def test_openjiuwen_model_drives_both_semantic_stages() -> None:
    intents, structure = _material()
    model = FakeModel(
        [
            {
                "candidates": [
                    {
                        "intent_paths": [
                            "卡业务.信用卡挂失",
                            "卡业务.储蓄卡挂失",
                        ],
                        "conflict_type": "description_boundary_overlap",
                        "evidence": ["两个描述都只写处理卡挂失"],
                    }
                ]
            },
            {
                "reviews": [
                    {
                        "intent_paths": [
                            "卡业务.信用卡挂失",
                            "卡业务.储蓄卡挂失",
                        ],
                        "status": "conflict",
                        "conflict_type": "description_boundary_overlap",
                        "evidence": ["描述没有写明卡种边界"],
                        "reason": "当前描述不能稳定区分两个 Intent",
                    }
                ]
            },
        ]
    )
    discoverer = OpenJiuwenCandidateDiscoverer(model)  # type: ignore[arg-type]
    reviewer = OpenJiuwenConflictReviewer(model)  # type: ignore[arg-type]

    candidates, discovery_coverage = asyncio.run(discoverer.discover(intents, structure))
    findings, review_coverage = asyncio.run(reviewer.review(candidates, intents, structure))

    assert discovery_coverage.status == "complete"
    assert review_coverage.status == "complete"
    assert findings[0].status == "conflict"
    assert findings[0].evidence == (
        "两个描述都只写处理卡挂失",
        "描述没有写明卡种边界",
    )
    assert len(model.calls) == 2
    assert all("output_parser" in call[1] for call in model.calls)


def test_conflict_reviewer_batches_all_candidates() -> None:
    intents, structure = _material()
    candidates = (
        SemanticCandidate(
            ("卡业务", "卡业务.信用卡挂失"),
            "description_boundary_overlap",
            ("候选一",),
        ),
        SemanticCandidate(
            ("卡业务.信用卡挂失", "卡业务.储蓄卡挂失"),
            "description_boundary_overlap",
            ("候选二",),
        ),
    )
    model = FakeModel(
        [
            {
                "reviews": [
                    {
                        "intent_paths": list(candidates[0].intent_paths),
                        "status": "not_conflict",
                        "reason": "父级入口与具体动作可区分",
                    }
                ]
            },
            {
                "reviews": [
                    {
                        "intent_paths": list(candidates[1].intent_paths),
                        "status": "conflict",
                        "reason": "卡种边界缺失",
                    }
                ]
            },
        ]
    )

    findings, coverage = asyncio.run(
        OpenJiuwenConflictReviewer(
            model,
            batch_size=1,  # type: ignore[arg-type]
        ).review(candidates, intents, structure)
    )

    assert [item.status for item in findings] == ["not_conflict", "conflict"]
    assert coverage.scope_size == coverage.evaluated_size == 2
    assert len(model.calls) == 2
    prompt = model.calls[0][0][0]["content"]
    assert "扁平 Intent 目录允许聚合入口与具体子功能同时存在" in prompt
    assert "同一条用户请求" in prompt
    assert "目标业务边界" in prompt
    assert "它是复核证据而不是预设结论" in prompt


def test_conflict_reviewer_marks_targeted_boundary_mode_and_keeps_precedence():
    intents, structure = _material()
    candidate = SemanticCandidate(
        ("卡业务.信用卡挂失", "卡业务.储蓄卡挂失"),
        "description_boundary_overlap",
        ("Targeted review boundary evidence: 所有信用卡挂失进入信用卡，所有储蓄卡挂失进入储蓄卡",),
    )
    model = FakeModel(
        [
            {
                "reviews": [
                    {
                        "intent_paths": list(candidate.intent_paths),
                        "status": "needs_review",
                        "reason": "需要验证现有描述是否满足目标边界",
                    }
                ]
            }
        ]
    )

    asyncio.run(
        OpenJiuwenConflictReviewer(model).review(  # type: ignore[arg-type]
            (candidate,), intents, structure
        )
    )

    prompt = model.calls[0][0][0]["content"]
    assert '"review_mode":"target_boundary_compliance"' in prompt
    assert "目标边界合规检查优先" in prompt
    assert "不得仅因两段当前描述彼此排斥" in prompt


def test_conflict_reviewer_retries_one_malformed_batch() -> None:
    intents, structure = _material()
    candidate = SemanticCandidate(
        ("卡业务.信用卡挂失", "卡业务.储蓄卡挂失"),
        "description_boundary_overlap",
        ("候选",),
    )
    model = FakeModel(
        [
            {},
            {
                "reviews": [
                    {
                        "intent_paths": list(candidate.intent_paths),
                        "status": "not_conflict",
                        "reason": "卡种已区分",
                    }
                ]
            },
        ]
    )

    findings, coverage = asyncio.run(
        OpenJiuwenConflictReviewer(model).review(  # type: ignore[arg-type]
            (candidate,), intents, structure
        )
    )

    assert findings[0].status == "not_conflict"
    assert coverage.status == "complete"
    assert len(model.calls) == 2


def test_openjiuwen_catalog_reviser_returns_auditable_changes() -> None:
    intents, _ = _material()
    target = intents[1]
    model = FakeModel(
        [
            {
                "analyses": [
                    {
                        "target_layer": target.layer,
                        "action": "replace",
                        "new_intent_name": target.intent_name,
                        "new_description": "仅处理信用卡遗失后的挂失",
                        "reason": "明确卡种边界",
                    }
                ]
            }
        ]
    )
    finding = FindingFeedback(
        finding_id="semantic-0123456789abcdef",
        finding_kind="description_boundary_overlap",
        status="conflict",
        affected_intents=("信用卡挂失", "储蓄卡挂失"),
        locations=("卡业务.信用卡挂失", "卡业务.储蓄卡挂失"),
        evidence=("两个描述没有卡种边界",),
        reason="边界重叠",
        suggestion=None,
        user_action_required="已确认，可生成修订草案",
    )

    proposal = asyncio.run(
        OpenJiuwenCatalogReviser(model).propose(  # type: ignore[arg-type]
            intents,
            (finding,),
            source_version=3,
            source_baseline=2,
        )
    )

    assert proposal.source_version == 3
    assert proposal.source_baseline == 2
    assert proposal.changes[0].before == target
    assert proposal.changes[0].after is not None
    assert proposal.changes[0].after.intent_description == ("仅处理信用卡遗失后的挂失")
    assert proposal.changes[0].finding_id == finding.finding_id
    assert proposal.changes[0].reason == "明确卡种边界"
    prompt = model.calls[0][0][0]["content"]
    assert "confirmed_findings" in prompt
    assert "不得新增没有 Finding 依据" in prompt
    assert "结构类 Finding" in prompt
    assert "语义类 Finding" in prompt
    assert "必须逐项给出" in prompt
    assert "Confirmed user decision:" in prompt
    assert "双边改写" in prompt
    material = json.loads(prompt.split("材料：\n", 1)[1])
    assert [item["intent_name"] for item in material["catalog"]] == [
        "信用卡挂失",
        "储蓄卡挂失",
    ]


def test_propose_regenerates_once_after_untranslatable_analysis() -> None:
    intents, _structure = _material()
    finding = FindingFeedback(
        finding_id="semantic-0123456789abcdef",
        finding_kind="description_boundary_overlap",
        status="conflict",
        affected_intents=("信用卡挂失", "储蓄卡挂失"),
        locations=("卡业务.信用卡挂失", "卡业务.储蓄卡挂失"),
        evidence=("两个描述没有卡种边界",),
        reason="边界重叠",
        suggestion=None,
        user_action_required="已确认，可生成修订草案",
    )
    target = intents[1]
    # 第一次分析打到证据行之外的根行（真实走查缺陷形态：模型不按
    # locations 定位）；翻译层丢弃后拒绝原因回灌，第二次给出正确目标。
    bad = {
        "analyses": [
            {
                "target_layer": "卡业务",
                "action": "replace",
                "new_intent_name": "卡业务",
                "new_description": "卡片相关服务（修订）",
                "reason": "误改证据行之外的行",
            }
        ]
    }
    good = {
        "analyses": [
            {
                "target_layer": target.layer,
                "action": "replace",
                "new_intent_name": "信用卡挂失",
                "new_description": "处理信用卡挂失；仅限本行发行的信用卡",
                "reason": "补充卡种边界",
            }
        ]
    }
    model = FakeModel([bad, good])

    proposal = asyncio.run(
        OpenJiuwenCatalogReviser(model).propose(
            intents,
            (finding,),
            source_version=3,
            source_baseline=2,
        )
    )

    assert len(model.calls) == 2
    second_prompt = model.calls[1][0][0]["content"]
    assert "上一次分析被确定性校验拒绝" in second_prompt
    assert "analysis produced no applicable change" in second_prompt
    assert "语义类 finding 必须逐项覆盖" in second_prompt
    assert proposal.changes[0].before == target
    assert proposal.changes[0].after is not None
    assert proposal.changes[0].after.intent_description != target.intent_description


def test_propose_raises_after_retry_exhausted() -> None:
    intents, _structure = _material()
    finding = FindingFeedback(
        finding_id="semantic-0123456789abcdef",
        finding_kind="description_boundary_overlap",
        status="conflict",
        affected_intents=("信用卡挂失", "储蓄卡挂失"),
        locations=("卡业务.信用卡挂失", "卡业务.储蓄卡挂失"),
        evidence=("两个描述没有卡种边界",),
        reason="边界重叠",
        suggestion=None,
        user_action_required="已确认，可生成修订草案",
    )
    bad = {
        "analyses": [
            {
                "target_layer": "卡业务",
                "action": "replace",
                "new_intent_name": "卡业务",
                "new_description": "卡片相关服务（修订）",
                "reason": "持续误改证据行之外",
            }
        ]
    }
    model = FakeModel([bad, bad, bad])

    with pytest.raises(ValueError, match="analysis retry"):
        asyncio.run(
            OpenJiuwenCatalogReviser(model).propose(
                intents,
                (finding,),
                source_version=3,
                source_baseline=2,
            )
        )
    assert len(model.calls) == 3


def test_openjiuwen_model_rejects_unknown_paths_from_model() -> None:
    intents, structure = _material()
    model = FakeModel(
        [
            {
                "candidates": [
                    {
                        "intent_paths": ["不存在", "卡业务.信用卡挂失"],
                        "conflict_type": "synonym_or_duplicate",
                        "evidence": ["越界"],
                    }
                ]
            }
        ]
    )

    candidates, _ = asyncio.run(
        OpenJiuwenCandidateDiscoverer(model).discover(  # type: ignore[arg-type]
            intents,
            structure,
        )
    )

    assert candidates == ()


def test_candidate_discovery_retries_one_invalid_model_output() -> None:
    intents, structure = _material()
    model = FakeModel([{}, {"candidates": []}])

    candidates, coverage = asyncio.run(
        OpenJiuwenCandidateDiscoverer(model).discover(  # type: ignore[arg-type]
            intents,
            structure,
        )
    )

    assert candidates == ()
    assert coverage.status == "complete"
    assert len(model.calls) == 2


def test_candidate_discovery_stops_after_bounded_invalid_outputs() -> None:
    intents, structure = _material()
    model = FakeModel([{}, {}])

    with pytest.raises(ValueError, match="candidates must be a list"):
        asyncio.run(
            OpenJiuwenCandidateDiscoverer(model).discover(  # type: ignore[arg-type]
                intents,
                structure,
            )
        )

    assert len(model.calls) == 2


def test_candidate_discovery_covers_late_and_cross_group_pairs() -> None:
    intents = tuple(IntentRecord(f"意图{index}", f"描述{index}", f"意图{index}") for index in range(5))
    structure = check_intent_structure(
        intents,
        LayerPrinciples("test", (LayerDefinition(1, "意图", "用户目标"),)),
    )
    responses = [{"candidates": []} for _ in range(6)]
    responses[4] = {
        "candidates": [
            {
                "intent_paths": ["意图3", "意图4"],
                "conflict_type": "description_boundary_overlap",
                "evidence": ["目录后段边界重叠"],
            }
        ]
    }
    model = FakeModel(responses)

    candidates, coverage = asyncio.run(
        OpenJiuwenCandidateDiscoverer(
            model,  # type: ignore[arg-type]
            batch_size=2,
        ).discover(intents, structure)
    )

    assert len(model.calls) == 6
    assert coverage.scope_size == coverage.evaluated_size == 10
    assert candidates[0].intent_paths == ("意图3", "意图4")


def test_candidate_discovery_does_not_complete_after_a_batch_failure() -> None:
    intents = tuple(IntentRecord(f"意图{index}", f"描述{index}", f"意图{index}") for index in range(4))
    structure = check_intent_structure(
        intents,
        LayerPrinciples("test", (LayerDefinition(1, "意图", "用户目标"),)),
    )

    class FailingSecondCallModel(FakeModel):
        async def invoke(self, messages, **kwargs):
            if self.calls:
                raise TimeoutError("second candidate batch timed out")
            return await super().invoke(messages, **kwargs)

    model = FailingSecondCallModel([{"candidates": []}])

    with pytest.raises(TimeoutError, match="second candidate batch timed out"):
        asyncio.run(
            OpenJiuwenCandidateDiscoverer(
                model,  # type: ignore[arg-type]
                batch_size=2,
            ).discover(intents, structure)
        )


def test_candidate_limit_is_shared_fairly_across_batches() -> None:
    intents = tuple(IntentRecord(f"意图{index}", f"描述{index}", f"意图{index}") for index in range(5))
    structure = check_intent_structure(
        intents,
        LayerPrinciples("test", (LayerDefinition(1, "意图", "用户目标"),)),
    )

    def candidate(left: str, right: str) -> dict[str, object]:
        return {
            "intent_paths": [left, right],
            "conflict_type": "synonym_or_duplicate",
            "evidence": ["候选"],
        }

    model = FakeModel(
        [
            {
                "candidates": [
                    candidate("意图0", "意图1"),
                    candidate("意图0", "意图2"),
                ]
            },
            {"candidates": [candidate("意图0", "意图3")]},
            {"candidates": [candidate("意图3", "意图4")]},
        ]
    )

    candidates, _ = asyncio.run(
        OpenJiuwenCandidateDiscoverer(
            model,  # type: ignore[arg-type]
            max_candidates=2,
            batch_size=3,
        ).discover(intents, structure)
    )

    assert {item.intent_paths for item in candidates} == {
        ("意图0", "意图1"),
        ("意图0", "意图3"),
    }
