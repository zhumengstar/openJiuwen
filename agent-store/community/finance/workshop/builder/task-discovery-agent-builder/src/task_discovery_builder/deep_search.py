"""C6 深搜编排器（FEAT-008）+ 预算止损线与提取器评测接入（FEAT-009）。

组件定位见 L2 §5 C6。三个候选契约（本模块即其载体，随 PR 冻结）：
DeepSearchPlan / Hop / BudgetTicket / FactsLedger 与模板注册表语义。

执行模型：问句 → 模板探针匹配（未命中走单跳委托或范围外）→ DeepSearchPlan
（Hop DAG）→ 逐 Hop 执行 {spi_query | llm_extract | deduce} → FactsLedger 聚合
→ 深搜答案（Answer 超集：budget_receipt 透出 + 逐结论 derivation 标注）。

预算止损线（FEAT-009 改形）：`search_profile.budget.mode` 两档——
`warn`（默认：超 cap 只携带预算告警标注，继续执行）与
`enforce`（Hop 前检查点：spent ≥ cap 立即 budget-exhausted 诚实收口）。
预算不参与正常路径质量决策，只做成本止损与可观测。

触发词表（FEAT-009）：规则提取器 v2 识别 承诺：/答应/商定/同意后 等承诺表达；
v1（仅「承诺：」前缀）保留为对照基线，供提取评测集量化改进（commitment_eval）。
"""

from __future__ import annotations

import hashlib
import re
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from datetime import date, timedelta
from typing import Any, Callable

from .product import TaskDiscoveryAgent
from .spi.personal_schedule import (
    STATUS_DEGRADED,
    RetrievalRequest,
)

STATUS_NOT_ANSWERABLE = "not-answerable"
STATUS_FIND_PERSON = "find-person"
STATUS_SINGLE_HOP = "single-hop"
STATUS_DEEP = "deep"
STATUS_BUDGET_EXHAUSTED = "budget-exhausted"

DEEP_TEMPLATE_ID = "commitment-tracking@v1"
#: 探针词表对齐需求方确认的行内问法（11 问法测试暴露召回缺口）：
# 「遗留事项/记在我头上」（会议遗留）、「到哪一步/进展到哪」（跟进询问）。
# 刻意不收「落实」类：实体绑定缺失时会把 A 会议的承诺答给 B 会议（错误范围）。
DEEP_PROBES = ("答应", "承诺", "遗留事项", "到哪一步", "进展到哪")

HOP_MEETING = "HOP-1"
HOP_EXTRACT = "HOP-2"
HOP_VERIFY = "HOP-3"

COMMITMENT_PREFIX = "承诺："
ENTITY_PATTERN = re.compile(r"[和与](.{1,12}?)开会")
DUE_PATTERN = re.compile(r"[，,]?\s*(\d{2}-\d{2})\s*前?\s*$")

#: 触发词表（候选契约）：确定性常量，可扩展；命中即视为承诺表达。
TRIGGER_WORDS: tuple[str, ...] = ("承诺：", "答应", "商定", "同意后")


def est_tokens(*texts: str) -> int:
    """确定性 token 估算：ceil(相关文本字符数 / 4) 之和。"""

    total_chars = sum(len(t) for t in texts if t)
    return (total_chars + 3) // 4


@dataclass
class BudgetTicket:
    grade: str
    cap_tokens: int
    spent_tokens: int = 0
    llm_calls: int = 0
    hops_executed: int = 0
    cache_hits: int = 0
    receipts: list[dict[str, Any]] = field(default_factory=list)
    mode: str = "warn"

    def record(self, hop_id: str, tokens: int, kind: str) -> dict[str, Any]:
        receipt = {"hop_id": hop_id, "tokens": tokens, "kind": kind}
        self.receipts.append(receipt)
        self.spent_tokens += tokens
        self.hops_executed += 1
        return receipt

    def as_dict(self) -> dict[str, Any]:
        return {
            "grade": self.grade,
            "cap_tokens": self.cap_tokens,
            "spent_tokens": self.spent_tokens,
            "llm_calls": self.llm_calls,
            "cache_hits": self.cache_hits,
            "hops_executed": self.hops_executed,
            "receipts": [dict(r) for r in self.receipts],
        }


@dataclass(frozen=True)
class Hop:
    hop_id: str
    kind: str
    depends_on: list[str]
    request_summary: str


@dataclass(frozen=True)
class DeepSearchPlan:
    plan_id: str
    question: str
    template_id: str
    budget: BudgetTicket
    hops: list[Hop]


@dataclass
class Fact:
    fact_id: str
    kind: str          # item | extracted | deduced
    text: str
    evidence: list[dict[str, str]]
    derivation: dict[str, str] | None


@dataclass
class FactsLedger:
    facts: list[Fact] = field(default_factory=list)

    def note(
        self,
        fact_id: str,
        kind: str,
        text: str,
        evidence: list[dict[str, str]] | None = None,
        derivation: dict[str, str] | None = None,
    ) -> Fact:
        fact = Fact(
            fact_id=fact_id,
            kind=kind,
            text=text,
            evidence=list(evidence or []),
            derivation=derivation,
        )
        self.facts.append(fact)
        return fact


@dataclass(frozen=True)
class DeepSearchAnswer:
    question: str
    kind: str          # deep | single-hop | not-answerable
    status: str        # ok | degraded | not-answerable | budget-exhausted
    commitments: list[dict[str, Any]] = field(default_factory=list)
    items: list[dict[str, str]] = field(default_factory=list)
    persons: list[dict[str, Any]] = field(default_factory=list)
    gaps: list[str] = field(default_factory=list)
    matched_template: str | None = None
    matched_word: str | None = None
    not_answerable_reason: str = ""
    budget_receipt: dict[str, Any] = field(default_factory=dict)
    budget_warnings: list[str] = field(default_factory=list)


# ---------------------------------------------------------------------------
# 承诺提取：llm_extract 契约载体（v2 触发词表；v1 前缀版保留为对照基线）
# ---------------------------------------------------------------------------

class CommitmentExtractor(ABC):
    """从单个会议条目的分钟段集合提取承诺清单。

    以会议条目为调用单位（一次会议 = 一次提取调用 = llm_calls+1）。

    可选用量上报协议：实现可返回携带 ``usage`` 属性的列表子类
    （ExtractUsage：llm_calls/fallback_used/tokens_estimate/backend）。
    编排器在属性存在时按真实模型调用数（含重试）与实际消耗记账，
    回退状态在收据 kind 中显式可见；无该属性按单次调用记账（规则
    提取器的历史语义不变）。
    """

    @abstractmethod
    def extract(self, segments: list[dict[str, str]]) -> list[str]:
        raise NotImplementedError


class RuleBasedCommitmentExtractor(CommitmentExtractor):
    """v2 规则提取器：触发词表确定性匹配（零 LLM、零网络）。

    命中任一触发词即视为承诺表达；「承诺：」前缀会被剥离，
    尾部截止日期表达（如 09-20 前）一并剥离。
    """

    def extract(self, segments: list[dict[str, str]]) -> list[str]:
        out: list[str] = []
        for segment in segments:
            text = str(segment.get("text", "")).strip()
            body = None
            for trigger in TRIGGER_WORDS:
                if text.startswith(trigger):
                    body = text[len(trigger):].strip()
                    break
            if body is None and any(trigger.rstrip("：") in text for trigger in TRIGGER_WORDS):
                body = text
            if body is None:
                continue
            body = DUE_PATTERN.sub("", body).strip() or body
            if body:
                out.append(body)
        return out


class RuleBasedCommitmentExtractorV1(CommitmentExtractor):
    """v1 对照基线：仅识别「承诺：」前缀（用于评测集上的缺陷显形）。"""

    def extract(self, segments: list[dict[str, str]]) -> list[str]:
        out: list[str] = []
        for segment in segments:
            text = str(segment.get("text", "")).strip()
            if not text.startswith(COMMITMENT_PREFIX):
                continue
            body = text[len(COMMITMENT_PREFIX):].strip()
            body = DUE_PATTERN.sub("", body).strip() or body
            if body:
                out.append(body)
        return out


# ---------------------------------------------------------------------------
# 模板注册表（预编译）
# ---------------------------------------------------------------------------

def _build_commitment_tracking_plan(
    question: str, budget: BudgetTicket
) -> DeepSearchPlan:
    hops = [
        Hop(HOP_MEETING, "spi_query", [], "domains=[meeting,email] window=-90d..today"),
        Hop(HOP_EXTRACT, "llm_extract", [HOP_MEETING], "承诺提取（分钟段定位）"),
        Hop(HOP_VERIFY, "spi_query", [HOP_EXTRACT], "domains=[待办,OA消息] 逐条核对"),
    ]
    digest = hashlib.sha256(question.encode("utf-8")).hexdigest()[:8]
    return DeepSearchPlan(
        plan_id=f"{DEEP_TEMPLATE_ID}:{digest}",
        question=question,
        template_id=DEEP_TEMPLATE_ID,
        budget=budget,
        hops=hops,
    )


TEMPLATE_REGISTRY: dict[str, dict[str, Any]] = {
    DEEP_TEMPLATE_ID: {
        "probes": list(DEEP_PROBES),
        "builder": _build_commitment_tracking_plan,
    },
}


def match_template(question: str) -> str | None:
    """探针匹配：命中返回 template_id，否则 None（不开深搜）。"""

    for template_id, spec in TEMPLATE_REGISTRY.items():
        if any(probe in question for probe in spec["probes"]):
            return template_id
    return None


# ---------------------------------------------------------------------------
# 缓存层（FEAT-010）
# ---------------------------------------------------------------------------

def _normalize_cache_key(request: RetrievalRequest) -> str:
    """规范化缓存键：五元组排序拼接后取 sha256 前 16 位。"""

    raw = "|".join([
        ",".join(sorted(request.domains)),
        request.date_from,
        request.date_to,
        request.scope,
    ])
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]


class EntityAliasCache:
    """实体别名→规范实体的会话域缓存。"""

    def __init__(self, resolver: Any) -> None:
        self._resolver = resolver
        self._cache: dict[str, tuple[str, str]] = {}

    def resolve(self, ref: str) -> tuple[str, str]:
        if ref in self._cache:
            return self._cache[ref]
        result = self._resolver.resolve(ref)
        self._cache[ref] = (result.person_id, result.display_name)
        return self._cache[ref]


# ---------------------------------------------------------------------------
# 编排器
# ---------------------------------------------------------------------------

@dataclass
class _HopContext:
    meeting_items: list[dict[str, Any]] = field(default_factory=list)
    commitments: list[dict[str, Any]] = field(default_factory=list)


class DeepSearchOrchestrator:
    """三分支问答入口：深搜模板 / 单跳委托 / 范围外。"""

    def __init__(
        self,
        config: dict[str, Any],
        base_agent: TaskDiscoveryAgent,
        entry_source: Any,
        extractor: CommitmentExtractor,
        now_provider: Callable[[], date],
        intent_router: Any | None = None,
        person_lookup: Any | None = None,
    ) -> None:
        self._config = config
        self._base = base_agent
        self._source = entry_source
        self._extractor = extractor
        self._now = now_provider
        # 找人目录（FEAT-002）：callable(question, entity) → {"persons": [...]}
        self._person_lookup = person_lookup
        # 级联第 3 层（FEAT-011）：单跳词表/探针快路径均未命中时才调用的
        # 意图路由器；None = 整层旁路（现网行为，零 LLM 成本）。
        self._intent_router = intent_router
        profile = config.get("search_profile", {})
        budget_cfg = profile.get("budget", {})
        self._cap = int(budget_cfg.get("grade_composite_cap_tokens", 32000))
        self._simple_cap = int(budget_cfg.get("grade_simple_cap_tokens", 8000))
        self._budget_mode = str(budget_cfg.get("mode", "warn"))
        self._ledger = FactsLedger()
        self._query_cache: dict[str, list[dict[str, Any]]] = {}

    # -- 入口 ---------------------------------------------------------------

    def answer(self, question: str) -> DeepSearchAnswer:
        template_id = match_template(question)
        if template_id is not None:
            return self._answer_deep(question, template_id)

        base_answer = self._base.answer(question)
        if base_answer.status == STATUS_NOT_ANSWERABLE and self._intent_router is not None:
            # 级联第 3 层（FEAT-011）：快路径未命中 → 意图 Agent 判别 + 实体/
            # 时间槽位；意图路由的真实模型成本写入 INTENT 收据（评审 M5）。
            from .intent_router import (
                INTENT_COMMITMENT, INTENT_FIND_PERSON, INTENT_PERSONAL)

            result = self._intent_router.route(question)
            if result is not None:
                intent_receipt = {
                    "grade": "intent", "cap_tokens": 0,
                    "spent_tokens": result.tokens_estimate,
                    "llm_calls": result.llm_calls, "cache_hits": 0,
                    "hops_executed": 0,
                    "receipts": [{"hop_id": "INTENT",
                                  "tokens": result.tokens_estimate,
                                  "kind": "intent_route"}],
                }
                if result.intent == INTENT_COMMITMENT:
                    return self._answer_deep(question, DEEP_TEMPLATE_ID,
                                             slots_entity=result.entity,
                                             slots_entity_is_meeting_filter=(
                                                 result.entity_is_meeting_filter),
                                             intent_usage=result)
                if result.intent == INTENT_PERSONAL:
                    time_word = self._match_time_word(result.time_range)
                    if time_word:
                        delegated = self._base.answer(question, time_word=time_word)
                        if delegated.status != STATUS_NOT_ANSWERABLE:
                            return DeepSearchAnswer(
                                question=question,
                                kind=STATUS_SINGLE_HOP,
                                status=delegated.status,
                                items=list(delegated.items),
                                gaps=list(delegated.gaps),
                                matched_word=delegated.matched_word,
                                budget_receipt=intent_receipt,
                            )
                    guidance = base_answer.not_answerable_reason or "问题不在本期可答范围"
                    note = (f"（识别为日程查询意图；时间口径「{result.time_range}」"
                            f"未登记）") if result.time_range else "（识别为日程查询意图）"
                    return DeepSearchAnswer(
                        question=question,
                        kind=STATUS_NOT_ANSWERABLE,
                        status=STATUS_NOT_ANSWERABLE,
                        not_answerable_reason=f"{guidance}{note}",
                        budget_receipt=intent_receipt,
                    )
                if result.intent == INTENT_FIND_PERSON and self._person_lookup is not None:
                    payload = self._person_lookup(question, result.entity) or {}
                    persons = payload.get("persons", [])
                    gaps = [] if persons else ["数据面未收录相关人物"]
                    return DeepSearchAnswer(
                        question=question,
                        kind="find-person",
                        status="ok" if persons else STATUS_NOT_ANSWERABLE,
                        persons=persons,
                        gaps=[] if persons else gaps,
                        not_answerable_reason="" if persons else (gaps[0] if gaps else ""),
                        budget_receipt=intent_receipt,
                    )
                # unrouted（LLM 不可用/判别失败）→ 现网范围外，成本仍入收据
                return DeepSearchAnswer(
                    question=question,
                    kind=STATUS_NOT_ANSWERABLE,
                    status=STATUS_NOT_ANSWERABLE,
                    not_answerable_reason=base_answer.not_answerable_reason
                    or "问题不在本期可答范围",
                    budget_receipt=intent_receipt,
                )
            # result is None（路由器自身不可用）→ 保持现网范围外回答
        if base_answer.status == STATUS_NOT_ANSWERABLE:
            return DeepSearchAnswer(
                question=question,
                kind=STATUS_NOT_ANSWERABLE,
                status=STATUS_NOT_ANSWERABLE,
                not_answerable_reason=base_answer.not_answerable_reason
                or "问题不在本期可答范围",
            )
        return DeepSearchAnswer(
            question=question,
            kind=STATUS_SINGLE_HOP,
            status=base_answer.status,
            items=list(base_answer.items),
            gaps=list(base_answer.gaps),
            matched_word=base_answer.matched_word,
        )

    # -- 深搜路径 -----------------------------------------------------------

    def _answer_deep(
        self, question: str, template_id: str, slots_entity: str | None = None,
        slots_entity_is_meeting_filter: bool = True,
        intent_usage: Any | None = None,
    ) -> DeepSearchAnswer:
        budget = BudgetTicket(grade="composite", cap_tokens=self._cap, mode=self._budget_mode)
        plan = _build_commitment_tracking_plan(question, budget)
        if intent_usage is not None and intent_usage.llm_calls:
            # 意图路由真实成本入账（不是 Hop，不计跳数；评审 M5）
            budget.llm_calls += intent_usage.llm_calls
            budget.spent_tokens += intent_usage.tokens_estimate
            budget.receipts.append({"hop_id": "INTENT",
                                    "tokens": intent_usage.tokens_estimate,
                                    "kind": "intent_route"})

        ctx = _HopContext()
        today = self._now()
        window_from = today - timedelta(days=90)

        # HOP-1：会议/邮件检索（客户端关键词后过滤）
        entity = self._extract_entity(question)
        hop1_request = RetrievalRequest(
            domains=["meeting", "email"],
            date_from=window_from.isoformat(),
            date_to=today.isoformat(),
            scope="personal",
        )
        hop1_key = _normalize_cache_key(hop1_request)
        hop1_cached = hop1_key in self._query_cache
        if hop1_cached:
            budget.cache_hits += 1
            hop1_entries = self._query_cache[hop1_key]
        else:
            hop1_entries = self._source.query_entries(hop1_request)
            self._query_cache[hop1_key] = hop1_entries
        if self._degraded(hop1_entries):
            budget.record(HOP_MEETING, est_tokens(question), "spi_query")
            return DeepSearchAnswer(
                question=question,
                kind=STATUS_DEEP,
                status=STATUS_DEGRADED,
                gaps=["个人事务数据源不可达；结果可能不完整"],
                budget_receipt=budget.as_dict(),
            )
        slot_entity = (slots_entity or "").strip()
        probe = slot_entity if slots_entity_is_meeting_filter else ""
        if not probe and not slot_entity:
            probe = entity
        ctx.meeting_items = [
            item for item in hop1_entries
            if not probe or probe in str(item.get("summary", ""))
        ]
        slot_miss_note = (
            f"数据面未找到「{slot_entity}」相关的会议记录"
            if slot_entity and slots_entity_is_meeting_filter and not ctx.meeting_items
            else ""
        )
        for item in ctx.meeting_items:
            self._ledger.note(
                fact_id=f"{plan.plan_id}:{item.get('entry_id', '')}",
                kind="item",
                text=str(item.get("summary", "")),
                evidence=[{"locator": str(item.get("locator", ""))}],
            )
        if hop1_cached:
            budget.cache_hits += 1
            budget.record(HOP_MEETING, 0, "spi_query(cache)")
        else:
            budget.record(
                HOP_MEETING,
                est_tokens(question, *(str(i.get("summary", "")) for i in ctx.meeting_items)),
                "spi_query",
            )

        # 预算检查点：HOP-2 前
        exhaust = self._checkpoint(budget, plan, HOP_EXTRACT)
        if exhaust is not None:
            return exhaust

        # HOP-2：承诺提取（用量上报协议见 CommitmentExtractor 文档）
        for meeting in ctx.meeting_items:
            segments = meeting.get("minutes_segments", []) or []
            extracted = self._extractor.extract(segments)
            usage = getattr(extracted, "usage", None)
            if usage is not None:
                # 用量感知记账：真实模型调用数（含重试）与实际消耗；
                # 无结果也照记（成本已发生），回退在 kind 中显式可见
                budget.llm_calls += usage.llm_calls
                budget.record(
                    HOP_EXTRACT,
                    usage.tokens_estimate,
                    "llm_extract(fallback)" if usage.fallback_used else "llm_extract",
                )
            elif not extracted:
                continue
            else:
                budget.llm_calls += 1
                budget.record(
                    HOP_EXTRACT,
                    est_tokens(*(str(seg.get("text", "")) for seg in segments)),
                    "llm_extract",
                )
            for segment_id, text in _map_commitments_to_segments(segments, extracted):
                ctx.commitments.append(
                    {
                        "text": text,
                        "evidence": {
                            "entry_id": meeting.get("entry_id", ""),
                            "domain": meeting.get("domain", "meeting"),
                            "locator": f"{meeting.get('locator', '')}/{segment_id}",
                        },
                        "derivation": {"hop": HOP_EXTRACT, "kind": "llm_extract"},
                    }
                )

        task_entity_miss_note = ""
        if slot_entity and not slots_entity_is_meeting_filter:
            candidate = slot_entity.casefold()
            ctx.commitments = [
                commitment for commitment in ctx.commitments
                if candidate in str(commitment["text"]).casefold()
            ]
            if not ctx.commitments:
                task_entity_miss_note = (
                    f"数据面未找到与「{slot_entity}」对应的承诺事项"
                )

        for commitment in ctx.commitments:
            evidence = commitment["evidence"]
            self._ledger.note(
                fact_id=(f"{plan.plan_id}:EXT:{evidence['locator']}:"
                         f"{commitment['text'][:12]}"),
                kind="extracted",
                text=commitment["text"],
                evidence=[{"locator": evidence["locator"]}],
                derivation=commitment["derivation"],
            )

        # 预算检查点：HOP-3 前
        exhaust = self._checkpoint(budget, plan, HOP_VERIFY)
        if exhaust is not None:
            return exhaust

        # HOP-3：逐条核对 待办/OA 域（关键词=承诺文本）
        answer_commitments: list[dict[str, Any]] = []
        for commitment in ctx.commitments:
            hop3_request = RetrievalRequest(
                domains=["todo", "oa_message"],
                date_from=window_from.isoformat(),
                date_to=today.isoformat(),
                scope="personal",
            )
            hop3_key = _normalize_cache_key(hop3_request)
            hop3_cached = hop3_key in self._query_cache
            if hop3_cached:
                verify_entries = self._query_cache[hop3_key]
            else:
                verify_entries = self._source.query_entries(hop3_request)
                self._query_cache[hop3_key] = verify_entries
            if self._degraded(verify_entries):
                budget.record(HOP_VERIFY, est_tokens(question), "spi_query")
                return DeepSearchAnswer(
                    question=question,
                    kind=STATUS_DEEP,
                    status=STATUS_DEGRADED,
                    gaps=["待办/消息数据源不可达；承诺核对结果可能不完整"],
                    budget_receipt=budget.as_dict(),
                )
            hit = next(
                (
                    item for item in verify_entries
                    if commitment["text"] and commitment["text"] in str(item.get("summary", ""))
                ),
                None,
            )
            if hit is not None:
                status_text = f"进行中 · {hit.get('locator', '')}"
            else:
                status_text = "⚠ 未找到对应待办/消息，建议人工确认"
            answer_commitments.append(
                {
                    "承诺": commitment["text"],
                    "证据": commitment["evidence"]["locator"],
                    "现状": status_text,
                    "derivation": commitment["derivation"],
                }
            )
            if hop3_cached:
                budget.cache_hits += 1
                budget.record(HOP_VERIFY, 0, "spi_query(cache)")
            else:
                budget.record(
                    HOP_VERIFY,
                    est_tokens(commitment["text"]),
                    "spi_query",
                )

        answer = DeepSearchAnswer(
            question=question,
            kind=STATUS_DEEP,
            status="ok",
            commitments=answer_commitments,
            gaps=[note for note in (slot_miss_note, task_entity_miss_note) if note],
            matched_template=template_id,
            budget_receipt=budget.as_dict(),
        )
        if self._budget_mode == "warn" and budget.spent_tokens > budget.cap_tokens:
            answer.budget_warnings.append(
                f"预算已超限（warn 模式仅告警）：spent={budget.spent_tokens} > cap={budget.cap_tokens}"
            )
        return answer

    # -- 内部 ---------------------------------------------------------------

    def _match_time_word(self, text: str) -> str | None:
        """把意图 Agent 抽取的时间表达映射到已登记的时间口径 word key。"""
        text = (text or "").strip()
        if not text:
            return None
        glossary = self._config.get("time_glossary", {})
        for word_key, entry in glossary.items():
            names = [word_key] + list((entry or {}).get("aliases", []))
            for name in names:
                if name and (name in text or text in name):
                    return word_key
        return None

    @staticmethod
    def _degraded(entries: list[dict[str, Any]] | None) -> bool:
        """条目源降级判定：query_entries 返回 None 即显式声明源不可达。

        即设计预留的「degraded 判定移至数据源实现内」：不可用语义由
        数据源表达，编排器只识别协议；空列表=真无数据，不误判。
        """
        return entries is None

    def _checkpoint(
        self,
        budget: BudgetTicket,
        plan: DeepSearchPlan,
        next_hop: str,
    ) -> DeepSearchAnswer | None:
        """enforce 模式检查点：spent ≥ cap 时立即诚实收口。"""

        if self._budget_mode != "enforce" or budget.hops_executed == 0:
            return None
        if budget.spent_tokens < budget.cap_tokens:
            return None
        covered = [
            {
                "承诺": fact.text,
                "证据": fact.evidence[0]["locator"] if fact.evidence else "",
                "现状": "已确认（预算收口前）",
                "derivation": fact.derivation,
            }
            for fact in self._ledger.facts
            if fact.kind in ("item", "extracted")
        ]
        remaining = [h.hop_id for h in plan.hops if h.hop_id == next_hop]
        return DeepSearchAnswer(
            question=plan.question,
            kind=STATUS_DEEP,
            status=STATUS_BUDGET_EXHAUSTED,
            commitments=covered,
            gaps=[f"预算收口：后续跳 {', '.join(remaining) or '无'} 未执行"],
            matched_template=plan.template_id,
            budget_receipt=budget.as_dict(),
        )

    @staticmethod
    def _extract_entity(question: str) -> str:
        match = ENTITY_PATTERN.search(question)
        return match.group(1).strip() if match else ""


def _normalize_commitment_body(text: str) -> str:
    """剥离触发词前缀与截止日期，返回承诺正文（与 v2 提取器共用归一化逻辑）。"""

    text = text.strip()
    for trigger in TRIGGER_WORDS:
        if text.startswith(trigger):
            text = text[len(trigger):].strip()
            break
    return DUE_PATTERN.sub("", text).strip()


def _map_commitments_to_segments(
    segments: list[dict[str, str]], commitments: list[str]
) -> list[tuple[str, str]]:
    """把提取出的承诺回配到其来源 segment。

    归一化逻辑与 v2 提取器共用（_normalize_commitment_body），
    确保任意触发词开头的段都能正确回配。
    """

    normalized_segments: list[tuple[str, str, str]] = []
    for segment in segments:
        raw = str(segment.get("text", "")).strip()
        normalized_segments.append(
            (str(segment.get("segment_id", "")), _normalize_commitment_body(raw), raw)
        )

    pairs: list[tuple[str, str]] = []
    for text in commitments:
        for seg_id, seg_body, _raw in normalized_segments:
            if seg_body == text:
                pairs.append((seg_id, text))
                break
    return pairs


def project_query_answer(answer: "object") -> DeepSearchAnswer:
    """Explicitly project a v1 evidence answer into the legacy DTO.

    The existing orchestrator never calls this adapter implicitly, so all
    historical templates and ``/api/ask`` behavior remain unchanged.
    """

    summary = str(getattr(answer, "summary", ""))
    status_value = getattr(getattr(answer, "status", ""), "value", getattr(answer, "status", ""))
    legacy_status = {
        "complete": "ok",
        "degraded": "degraded",
        "insufficient": "not-answerable",
        "needs-input": "not-answerable",
        "failed": "not-answerable",
        "cancelled": "not-answerable",
    }.get(str(status_value), "not-answerable")
    gaps = [str(item) for item in getattr(answer, "gaps", ())]
    return DeepSearchAnswer(
        question=str(getattr(answer, "question", "")),
        kind="deep" if legacy_status in {"ok", "degraded"} else "not-answerable",
        status=legacy_status,
        items=([{"title": "可信查询结果", "summary": summary}] if summary else []),
        gaps=gaps,
        not_answerable_reason=("；".join(gaps) if legacy_status == "not-answerable" else ""),
        budget_receipt=(
            getattr(answer, "budget").model_dump(mode="json")
            if getattr(answer, "budget", None) is not None
            else {}
        ),
    )
