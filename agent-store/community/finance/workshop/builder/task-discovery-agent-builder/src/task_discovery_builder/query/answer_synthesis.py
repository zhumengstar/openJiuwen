"""Evidence-bounded answer synthesis with a safe deterministic fallback."""

from __future__ import annotations

import hashlib
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any, Protocol

from task_discovery_builder.candidate.revision_config import AgentRevisionConfig
from .model_provider import CandidateRevisionModelProvider, ModelInferenceProvider, ModelInferenceRequest
from .models import Claim, ModelInvocationReceipt, ModelInvocationStatus

MAX_EVIDENCE_ITEMS = 20
MAX_EVIDENCE_CHARS = 4_000
MAX_TOTAL_EVIDENCE_CHARS = 24_000
MAX_SUMMARY_CHARS = 2_000


@dataclass(frozen=True)
class AnswerEvidenceMaterial:
    """One authorized excerpt or re-read original record supplied to synthesis."""

    evidence_id: str
    source_kind: str
    title: str
    locator: str
    content: str
    content_kind: str


@dataclass(frozen=True)
class AnswerSynthesisResult:
    summary: str
    evidence_ids: tuple[str, ...]
    engine: str
    model_receipts: tuple[ModelInvocationReceipt, ...] = ()
    degraded: bool = False


class AnswerSynthesizer(Protocol):
    engine: str

    def synthesize(
        self,
        question: str,
        claims: tuple[Claim, ...],
        evidence: tuple[AnswerEvidenceMaterial, ...],
        *,
        run_id: str,
        locale: str = "zh-CN",
        deadline_ms: int = 8_000,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> AnswerSynthesisResult:
        ...


_PREDICATE_LABELS = {
    "application_catalog": "应用目录",
    "asset_index": "资料索引",
    "booking_method": "预约方式",
    "calendar_summary": "日程概况",
    "effective_date": "生效时间",
    "effective_date_reference": "生效依据线索",
    "engineering_requirement": "开发要求",
    "expert_role": "身份",
    "identity": "身份",
    "learning_path": "学习路径",
    "meeting_time": "会议时间",
    "open_todo": "未完成待办",
    "owner": "负责人",
    "policy_identity": "制度名称",
    "policy_name": "适用制度",
    "policy_reference": "制度线索",
    "policy_version": "现行版本",
    "policy_version_reference": "版本线索",
    "procedure": "办理流程",
    "public_activity": "公开活动",
    "publication_date": "发布日期",
    "publication_version": "发布版本",
    "remaining_action": "后续事项",
    "remediation_status": "整改待办状态",
    "review_rule": "评审规则",
    "review_schedule": "评审安排",
    "reviewer_commitment": "评审人承诺",
    "role_division": "职责分工",
    "security_practice": "安全实践",
    "security_requirement": "安全要求",
    "service_description": "服务说明",
    "service_hours": "营业时间",
    "sharing_requirement": "对外共享要求",
    "status": "状态",
    "tenure": "任职状态",
    "work_status": "事务状态",
    "work_item_reference": "待办线索",
}


def _question_order(question: str, claim: Claim, original_index: int) -> tuple[int, int]:
    positions = []
    for token in (claim.subject, _PREDICATE_LABELS.get(claim.predicate, "")):
        if token:
            position = question.find(token)
            if position >= 0:
                positions.append(position)
    return (min(positions) if positions else len(question) + original_index, original_index)


def _fact_heading(subject: str, label: str) -> str:
    """Join a claim subject and label without duplicating their shared words."""

    for size in range(min(len(subject), len(label)), 0, -1):
        if subject.endswith(label[:size]):
            return subject + label[size:]
    return subject + label


class DeterministicAnswerSynthesizer:
    """Render readable labeled facts when a trusted generation model is unavailable."""

    engine = "deterministic-answer-synthesizer-v2"

    def synthesize(
        self,
        question: str,
        claims: tuple[Claim, ...],
        evidence: tuple[AnswerEvidenceMaterial, ...],
        *,
        run_id: str,
        locale: str = "zh-CN",
        deadline_ms: int = 8_000,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> AnswerSynthesisResult:
        del run_id, locale, deadline_ms
        if cancel_requested and cancel_requested():
            return AnswerSynthesisResult(
                summary="查询已取消，未生成答案。",
                evidence_ids=(),
                engine=self.engine,
                degraded=True,
            )
        ordered = sorted(
            enumerate(claims),
            key=lambda item: _question_order(question, item[1], item[0]),
        )
        sentences: list[str] = []
        used_ids: list[str] = []
        available_ids = {item.evidence_id for item in evidence}
        for _, claim in ordered[:10]:
            label = _PREDICATE_LABELS.get(claim.predicate, "相关信息")
            value = str(claim.value).strip()
            if claim.predicate == "tenure" and claim.valid_from and claim.valid_to:
                value = f"{value}（{claim.valid_from} 至 {claim.valid_to}）"
            sentences.append(f"{_fact_heading(claim.subject, label)}：{value}")
            used_ids.extend(
                evidence_id
                for evidence_id in claim.evidence_ids
                if evidence_id in available_ids
            )
        summary = "；".join(sentences)
        if summary:
            summary += "。"
        else:
            summary = "未形成足够的授权证据回答该问题。"
        return AnswerSynthesisResult(
            summary=summary,
            evidence_ids=tuple(dict.fromkeys(used_ids)),
            engine=self.engine,
        )


class ModelAnswerSynthesizer:
    """Generate a readable answer from authorized excerpts with strict citations."""

    engine = "model-answer-synthesizer-v1"

    def __init__(
        self,
        model_provider: ModelInferenceProvider,
        *,
        model_name: str,
        connection_level: str,
        fallback: AnswerSynthesizer | None = None,
        revision_config: AgentRevisionConfig | None = None,
    ) -> None:
        self.model_provider = (
            CandidateRevisionModelProvider(model_provider, revision_config)
            if revision_config is not None else model_provider
        )
        self.model_name = model_name
        self.connection_level = connection_level
        self.fallback = fallback or DeterministicAnswerSynthesizer()

    @staticmethod
    def _bounded_evidence(
        evidence: tuple[AnswerEvidenceMaterial, ...],
    ) -> tuple[dict[str, str], ...]:
        projected: list[dict[str, str]] = []
        remaining = MAX_TOTAL_EVIDENCE_CHARS
        for item in evidence[:MAX_EVIDENCE_ITEMS]:
            if remaining <= 0:
                break
            content = item.content.strip()[: min(MAX_EVIDENCE_CHARS, remaining)]
            if not content:
                continue
            remaining -= len(content)
            projected.append(
                {
                    "evidence_id": item.evidence_id,
                    "source_kind": item.source_kind,
                    "title": item.title,
                    "locator": item.locator,
                    "content_kind": item.content_kind,
                    "content": content,
                }
            )
        return tuple(projected)

    @staticmethod
    def _bounded_claims(
        claims: tuple[Claim, ...], allowed_ids: frozenset[str]
    ) -> tuple[dict[str, Any], ...]:
        return tuple(
            {
                "subject": claim.subject,
                "predicate": claim.predicate,
                "value": claim.value,
                "valid_from": claim.valid_from,
                "valid_to": claim.valid_to,
                "evidence_ids": tuple(
                    item for item in claim.evidence_ids if item in allowed_ids
                ),
            }
            for claim in claims[:20]
        )

    def synthesize(
        self,
        question: str,
        claims: tuple[Claim, ...],
        evidence: tuple[AnswerEvidenceMaterial, ...],
        *,
        run_id: str,
        locale: str = "zh-CN",
        deadline_ms: int = 8_000,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> AnswerSynthesisResult:
        bounded_evidence = self._bounded_evidence(evidence)
        allowed_ids = frozenset(item["evidence_id"] for item in bounded_evidence)
        if not claims or not bounded_evidence:
            return self.fallback.synthesize(
                question,
                claims,
                evidence,
                run_id=run_id,
                locale=locale,
                deadline_ms=deadline_ms,
                cancel_requested=cancel_requested,
            )
        if deadline_ms < 500:
            fallback = self.fallback.synthesize(
                question,
                claims,
                evidence,
                run_id=run_id,
                locale=locale,
                deadline_ms=deadline_ms,
                cancel_requested=cancel_requested,
            )
            return AnswerSynthesisResult(
                summary=fallback.summary,
                evidence_ids=fallback.evidence_ids,
                engine=f"{fallback.engine}:model-budget-insufficient",
                degraded=True,
            )
        material = "|".join((run_id, question, *sorted(allowed_ids)))
        request = ModelInferenceRequest(
            invocation_id=(
                "model-answer-"
                + hashlib.sha256(material.encode("utf-8")).hexdigest()[:20]
            ),
            run_id=run_id,
            node_id="answer-synthesis",
            task_kind="answer-synthesis",
            prompt_version="answer-synthesis-v1",
            schema_version="answer-synthesis-result-v1",
            model=self.model_name,
            locale=locale,
            deadline_ms=min(deadline_ms, 120_000),
            token_budget=1_024,
            connection_level=self.connection_level,
            authorized_payload={
                "question": question,
                "claims": self._bounded_claims(claims, allowed_ids),
                "evidence": bounded_evidence,
                "output_contract": {
                    "summary": "使用与问题相同语言的简洁自然语言答案",
                    "used_evidence_ids": "实际用于答案且只能来自输入的证据编号数组",
                },
            },
        )
        result = self.model_provider.invoke(
            request,
            cancel_requested=cancel_requested,
        )
        if result.status == ModelInvocationStatus.COMPLETE and result.output:
            raw_summary = result.output.get("summary")
            raw_ids = result.output.get("used_evidence_ids")
            summary = str(raw_summary).strip() if raw_summary is not None else ""
            evidence_ids = (
                tuple(dict.fromkeys(str(item).strip() for item in raw_ids))
                if isinstance(raw_ids, (list, tuple))
                else ()
            )
            valid_summary = (
                0 < len(summary) <= MAX_SUMMARY_CHARS
                and not any(character in summary for character in ("\r", "\n", "\x00"))
            )
            valid_ids = bool(evidence_ids) and all(
                evidence_id in allowed_ids for evidence_id in evidence_ids
            )
            if valid_summary and valid_ids:
                return AnswerSynthesisResult(
                    summary=summary,
                    evidence_ids=evidence_ids,
                    engine=(
                        f"{getattr(self.model_provider, 'provider_name', 'model')}:"
                        f"{self.model_name}:answer-synthesis-v1"
                    ),
                    model_receipts=(result.receipt,),
                )
        fallback = self.fallback.synthesize(
            question,
            claims,
            evidence,
            run_id=run_id,
            locale=locale,
            deadline_ms=deadline_ms,
            cancel_requested=cancel_requested,
        )
        return AnswerSynthesisResult(
            summary=fallback.summary,
            evidence_ids=fallback.evidence_ids,
            engine=f"{fallback.engine}:model-fallback",
            model_receipts=(result.receipt,),
            degraded=True,
        )
