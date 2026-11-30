"""Access-aware capability routing with deterministic safety fallbacks."""

from __future__ import annotations

import hashlib
import json
import re
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

from task_discovery_builder.routing_policy import PolicyEvaluation, RoutingAction
from task_discovery_builder.source.models import SourceCapability
from task_discovery_builder.candidate.revision_config import AgentRevisionConfig

from .models import RouteReceipt, SourceRouteEvaluation, SourceSelection, SubQuestion


ALIASES: dict[str, tuple[str, ...]] = {
    "news": ("网讯", "资讯", "新闻", "任命", "公开", "活动"),
    "logistics": (
        "后勤",
        "食堂",
        "园区",
        "班车",
        "会议室",
        "菜单",
        "午饭",
        "午餐",
        "空闲",
        "服务",
    ),
    "wiki": (
        "代码",
        "开发",
        "研发",
        "编程",
        "上线",
        "准则",
        "技术",
        "培训",
        "课程",
        "技能",
    ),
    "document": (
        "制度",
        "规范",
        "公文",
        "合规",
        "安全",
        "政策",
        "任期",
        "年假",
        "考勤",
        "规则",
    ),
    "calendar": ("日程", "安排", "时间", "会议", "空闲", "冲突"),
    "todo": ("待办", "任务", "遗留", "责任", "跟进", "完成"),
    "mail": ("邮件", "通知", "纪要", "复盘", "评审", "收件"),
    "people": ("人员", "姓名", "专家", "负责人", "产品经理", "谁", "员工"),
}


@dataclass(frozen=True)
class BusinessSourceRule:
    """An operator-approved question pattern and its directly selected sources."""

    rule_id: str
    match_all: tuple[str, ...]
    source_kinds: tuple[str, ...]
    first_round_only: bool = True

    def __post_init__(self) -> None:
        if not isinstance(self.rule_id, str) or not re.fullmatch(
            r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}", self.rule_id
        ):
            raise ValueError("invalid business source rule id")
        if not 1 <= len(self.match_all) <= 8 or any(
            not isinstance(term, str) or not term.strip()
            or term != term.strip() or len(term) > 80
            for term in self.match_all
        ):
            raise ValueError(f"business source rule {self.rule_id} needs match terms")
        if len(set(self.match_all)) != len(self.match_all):
            raise ValueError(f"business source rule {self.rule_id} has duplicate terms")
        if (
            not 1 <= len(self.source_kinds) <= 8
            or any(not isinstance(source, str) for source in self.source_kinds)
            or len(set(self.source_kinds)) != len(self.source_kinds)
        ):
            raise ValueError(f"business source rule {self.rule_id} needs unique sources")
        if not set(self.source_kinds) <= set(ALIASES):
            raise ValueError(f"business source rule {self.rule_id} names unknown sources")
        if not isinstance(self.first_round_only, bool):
            raise ValueError(f"business source rule {self.rule_id} has invalid round scope")

    def matches(
        self, subquestion: SubQuestion, round_number: int, original_question: str | None = None
    ) -> bool:
        if self.first_round_only and round_number != 1:
            return False
        # Business rules describe the employee's original wording. They must
        # not depend on a model preserving those words in a compiled goal.
        text = original_question or " ".join(
            (subquestion.objective, *subquestion.keywords, *subquestion.query_groups)
        )
        return all(term.casefold() in text.casefold() for term in self.match_all)


@dataclass(frozen=True)
class BusinessSourceRules:
    version: str
    rules: tuple[BusinessSourceRule, ...]

    def __post_init__(self) -> None:
        if not isinstance(self.version, str) or not re.fullmatch(
            r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}", self.version
        ):
            raise ValueError("invalid business source rules version")
        if len(self.rules) > 200:
            raise ValueError("too many business source rules")
        identifiers = [rule.rule_id for rule in self.rules]
        if len(identifiers) != len(set(identifiers)):
            raise ValueError("duplicate business source rule id")

    @classmethod
    def from_file(cls, path: str | Path) -> "BusinessSourceRules":
        payload = json.loads(Path(path).read_text(encoding="utf-8"))
        if not isinstance(payload, dict) or set(payload) != {"version", "rules"}:
            raise ValueError("business source rules require version and rules")
        if not isinstance(payload["rules"], list):
            raise ValueError("business source rules must be a list")
        rules = []
        for item in payload["rules"]:
            if not isinstance(item, dict) or not set(item) <= {
                "rule_id", "match_all", "source_kinds", "first_round_only"
            } or not {"rule_id", "match_all", "source_kinds"} <= set(item):
                raise ValueError("invalid business source rule fields")
            if not isinstance(item["match_all"], list) or not isinstance(item["source_kinds"], list):
                raise ValueError("business source rule terms and sources must be lists")
            rules.append(BusinessSourceRule(
                rule_id=item["rule_id"],
                match_all=tuple(item["match_all"]),
                source_kinds=tuple(item["source_kinds"]),
                first_round_only=item.get("first_round_only", True),
            ))
        return cls(version=payload["version"], rules=tuple(rules))


@dataclass(frozen=True)
class RoutingPolicy:
    """Operator-versioned routing knobs; invalid policies fail at startup."""

    version: str = "routing-policy-v1"
    planned_source_bonus: float = 0.25
    required_source_bonus: float = 0.25
    untried_source_bonus: float = 0.02
    revisit_penalty: float = 0.15
    min_selection_score: float = 0.45
    relative_selection_ratio: float = 0.69
    max_sources: int = 5

    def __post_init__(self) -> None:
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}", self.version):
            raise ValueError("invalid routing policy version")
        for name in (
            "planned_source_bonus", "required_source_bonus", "untried_source_bonus",
            "revisit_penalty", "min_selection_score", "relative_selection_ratio",
        ):
            value = getattr(self, name)
            if not isinstance(value, (int, float)) or isinstance(value, bool) or not 0 <= value <= 1:
                raise ValueError(f"invalid routing policy {name}")
        if (
            isinstance(self.max_sources, bool)
            or not isinstance(self.max_sources, int)
            or not 1 <= self.max_sources <= 64
        ):
            raise ValueError("invalid routing policy max_sources")

    @classmethod
    def from_file(cls, path: str | Path) -> "RoutingPolicy":
        payload = json.loads(Path(path).read_text(encoding="utf-8"))
        if not isinstance(payload, dict):
            raise ValueError("routing policy must be a JSON object")
        return cls(**payload)


@dataclass(frozen=True)
class CapabilityRankResult:
    scores: dict[str, float]
    engine: str
    reranker_model: str | None = None
    rerank_elapsed_ms: int = 0
    model_status: str = "complete"


class CapabilityRanker(Protocol):
    def rank(
        self, subquestion: SubQuestion, capabilities: tuple[SourceCapability, ...]
    ) -> dict[str, float] | CapabilityRankResult:
        ...


def query_terms(subquestion: SubQuestion) -> tuple[str, ...]:
    raw = " ".join((subquestion.objective, *subquestion.keywords))
    terms: list[str] = []
    for aliases in ALIASES.values():
        terms.extend(alias for alias in aliases if alias in raw)
    terms.extend(re.findall(r"[A-Za-z][A-Za-z0-9_-]{1,}", raw))
    terms.extend(
        token
        for token in re.split(r"[\s，,。；;、：:？?（）()]+", raw)
        if 1 < len(token) <= 12
    )
    return tuple(dict.fromkeys(terms))


def routing_query_text(subquestion: SubQuestion) -> str:
    """Exact text passed to a capability reranker and recorded in its receipt."""
    return "；".join((subquestion.objective, "关键词：" + "、".join(subquestion.keywords)))


class DeterministicCapabilityRouter:
    def __init__(
        self,
        ranker: CapabilityRanker | None = None,
        *,
        max_sources: int | None = None,
        policy: RoutingPolicy | None = None,
        business_rules: BusinessSourceRules | None = None,
        fail_closed_ranker_errors: bool = False,
        revision_config: AgentRevisionConfig | None = None,
    ) -> None:
        self.ranker = ranker
        self.policy = policy or RoutingPolicy()
        self.business_rules = business_rules
        self.fail_closed_ranker_errors = fail_closed_ranker_errors
        self.revision_config = (
            AgentRevisionConfig.model_validate(revision_config.model_dump(mode="json"))
            if revision_config is not None else None
        )
        self.max_sources = max(1, max_sources if max_sources is not None else self.policy.max_sources)
        if business_rules and any(
            len(rule.source_kinds) > self.max_sources for rule in business_rules.rules
        ):
            raise ValueError("business source rule exceeds per-round source budget")

    def route(
        self,
        subquestion: SubQuestion,
        capabilities: tuple[SourceCapability, ...],
        *,
        round_number: int = 1,
        previously_attempted: frozenset[str] = frozenset(),
        allow_revisit: bool = False,
        original_question: str | None = None,
        policy_evaluation: PolicyEvaluation | None = None,
    ) -> RouteReceipt:
        routing_started = time.perf_counter()
        authorized = tuple(capabilities)
        matched_rule = next(
            (
                rule for rule in (self.business_rules.rules if self.business_rules else ())
                if rule.matches(subquestion, round_number, original_question)
            ),
            None,
        ) if policy_evaluation is None else None
        if matched_rule is not None:
            return self._route_business_rule(
                subquestion, authorized, matched_rule, routing_started,
                round_number=round_number,
                previously_attempted=previously_attempted,
                allow_revisit=allow_revisit,
            )
        policy_decisions = {
            decision.source_id: decision for decision in policy_evaluation.decisions
        } if policy_evaluation is not None else {}
        if policy_evaluation is not None:
            visible = {capability.source_kind for capability in authorized}
            if set(policy_decisions) != visible:
                raise ValueError("policy evaluation must cover every visible source exactly once")
        policy_required = frozenset(
            source_id for source_id, decision in policy_decisions.items()
            if decision.action is RoutingAction.REQUIRED
        )
        policy_excluded = frozenset(
            source_id for source_id, decision in policy_decisions.items()
            if decision.action is RoutingAction.EXCLUDED
        )
        planned_sources = frozenset(subquestion.allowed_sources)
        planning_narrows = 0 < len(planned_sources) < len(authorized)
        required_sources = (
            self._required_sources(subquestion) | policy_required
        ) - policy_excluded
        policy_allowed = tuple(
            capability for capability in authorized
            if capability.source_kind not in policy_excluded
        )
        selectable = tuple(
            capability
            for capability in policy_allowed
            if allow_revisit or capability.source_kind not in previously_attempted
        )
        rankable = tuple(
            capability
            for capability in policy_allowed
            if capability.source_kind not in policy_required
        ) if policy_evaluation is not None else authorized
        ranker_scores: dict[str, float] = {}
        fallback = "none"
        rank_result = CapabilityRankResult(
            scores={},
            engine="deterministic-capability-router",
            model_status="not-configured",
        )
        if self.ranker is not None and rankable and selectable:
            try:
                # `capabilities` is already authorization-filtered by QueryService.
                # Planner hints must not silently narrow what the reranker can assess.
                # Governed required sources bypass ranking and excluded sources never
                # enter model input; every remaining eligible source is scored together.
                raw_result = self.ranker.rank(subquestion, rankable)
                if isinstance(raw_result, CapabilityRankResult):
                    rank_result = raw_result
                    ranker_scores = raw_result.scores
                else:
                    ranker_scores = raw_result
                    rank_result = CapabilityRankResult(
                        scores=raw_result,
                        engine=type(self.ranker).__name__,
                    )
            except Exception:
                fallback = (
                    "model-routing-unavailable"
                    if self.fail_closed_ranker_errors
                    else "ranker-unavailable-deterministic"
                )
                rank_result = CapabilityRankResult(
                    scores={},
                    engine=(
                        "configured-model-router"
                        if self.fail_closed_ranker_errors
                        else "deterministic-capability-router"
                    ),
                    reranker_model=getattr(
                        getattr(self.ranker, "config", None), "reranker_model", None
                    ),
                    model_status=(
                        "unavailable" if self.fail_closed_ranker_errors else "fallback"
                    ),
                )
        model_route_unavailable = (
            self.fail_closed_ranker_errors
            and self.ranker is not None
            and rank_result.model_status != "complete"
        )
        terms = query_terms(subquestion)
        decision_scores: dict[str, float] = {}
        if rank_result.model_status == "complete":
            for capability in policy_allowed:
                attempted_before = capability.source_kind in previously_attempted
                decision_score = ranker_scores.get(capability.connector_id, 0.0)
                if capability.source_kind in planned_sources:
                    decision_score += self.policy.planned_source_bonus
                if capability.source_kind in required_sources:
                    decision_score += self.policy.required_source_bonus
                if round_number > 1 and not attempted_before:
                    decision_score += self.policy.untried_source_bonus
                elif attempted_before and allow_revisit:
                    decision_score -= self.policy.revisit_penalty
                decision_scores[capability.connector_id] = max(0.0, decision_score)
        top_decision_score = max(
            (
                decision_scores.get(capability.connector_id, 0.0)
                for capability in selectable
            ),
            default=0.0,
        )
        ranker_threshold = (
            max(self.policy.min_selection_score, top_decision_score * self.policy.relative_selection_ratio)
            if rank_result.model_status == "complete"
            else 0.0
        )
        selections: list[SourceSelection] = []
        evaluation_data: dict[str, dict[str, object]] = {}
        for capability in authorized:
            policy_decision = policy_decisions.get(capability.source_kind)
            policy_action = (
                policy_decision.action
                if policy_decision is not None
                else RoutingAction.ELIGIBLE
            )
            aliases = ALIASES.get(capability.source_kind, ())
            searchable = " ".join(
                (
                    capability.business_description,
                    capability.data_scope,
                    capability.governance_mode,
                    *capability.retrieval_modes,
                    *aliases,
                )
            )
            matched = tuple(term for term in terms if term in searchable)
            model_score = ranker_scores.get(capability.connector_id, 0.0)
            planned = capability.source_kind in planned_sources
            required = capability.source_kind in required_sources
            attempted_before = capability.source_kind in previously_attempted
            blocked_as_attempted = attempted_before and not allow_revisit
            excluded = policy_action is RoutingAction.EXCLUDED
            score = decision_scores.get(capability.connector_id, 0.0)
            if rank_result.model_status != "complete":
                score = min(0.8, len(matched) * 0.16)
                if planned and planning_narrows:
                    score += 0.2
                if required:
                    score += 0.75
            model_relevant = (
                rank_result.model_status == "complete"
                and score >= ranker_threshold
                # The structured LLM returns a selected set, not continuous
                # relevance scores. Planning bonuses must not reintroduce a
                # source that the model explicitly left out.
                and (
                    rank_result.engine != "structured-llm-source-selection"
                    or model_score > 0
                )
            )
            deterministic_relevant = required or (
                planned if planning_narrows else bool(matched)
            )
            qualifies = not model_route_unavailable and not excluded and (
                required or model_relevant
                if rank_result.model_status == "complete"
                else deterministic_relevant
            )
            if excluded:
                reason = (
                    "业务规则排除本轮查询"
                    + (
                        f"（{policy_decision.reason_code}）"
                        if policy_decision is not None
                        else ""
                    )
                )
            elif blocked_as_attempted:
                reason = (
                    f"模型相关度 {model_score:.3f}；"
                    "此前轮次已查询，本轮不重复"
                )
            elif policy_action is RoutingAction.REQUIRED:
                reason = (
                    "业务规则要求本轮必查"
                    + (
                        f"（{policy_decision.reason_code}）"
                        if policy_decision is not None
                        else ""
                    )
                )
            elif required:
                reason = (
                    f"业务完成条件要求；模型相关度 {model_score:.3f}，"
                    f"选择分 {score:.3f}，"
                    f"本轮阈值 {ranker_threshold:.3f}"
                )
            elif rank_result.model_status == "complete" and model_relevant:
                reason = (
                    f"模型相关度 {model_score:.3f}；选择分 {score:.3f} "
                    f"≥ 本轮阈值 {ranker_threshold:.3f}"
                    + ("；含问题规划提示" if planned else "")
                )
            elif rank_result.model_status == "complete":
                reason = (
                    f"模型相关度 {model_score:.3f}；选择分 {score:.3f} "
                    f"< 本轮阈值 {ranker_threshold:.3f}"
                )
            elif matched:
                reason = "本地规则命中“" + "、".join(matched[:3]) + "”"
            elif planned:
                reason = "问题规划建议优先查询"
            else:
                reason = "未发现与当前目标直接相关的信号"
            evaluation_data[capability.connector_id] = {
                "capability": capability,
                "model_score": model_score,
                "score": round(score, 4),
                "reason": reason,
                "required": required,
                "planned": planned,
                "attempted_before": attempted_before,
                "qualifies": qualifies,
                "policy_action": (
                    policy_action.value if policy_evaluation is not None else None
                ),
                "policy_reason_code": (
                    policy_decision.reason_code
                    if policy_decision is not None
                    else None
                ),
                "policy_rule_ids": (
                    policy_decision.matched_rule_ids
                    if policy_decision is not None
                    else ()
                ),
            }
            if qualifies and not blocked_as_attempted:
                selections.append(
                    SourceSelection(
                        connector_id=capability.connector_id,
                        source_kind=capability.source_kind,
                        score=round(score, 4),
                        reason=reason,
                        required=required,
                    )
                )
        eligible_count = len(selections)
        retry_without_selection = not selections and not model_route_unavailable and round_number > 1
        planned_sources_exhausted = (
            previously_attempted and planning_narrows and planned_sources.issubset(previously_attempted)
        )
        if retry_without_selection and planned_sources_exhausted and not allow_revisit:
            fallback = "round-reassessed-no-new-source"
        elif not selections and selectable and not model_route_unavailable:
            if rank_result.model_status == "complete":
                fallback = "reranker-no-hit-top-score"
                best = max(
                    selectable,
                    key=lambda item: (
                        decision_scores.get(item.connector_id, 0.0),
                        item.connector_id,
                    ),
                )
                item = evaluation_data[best.connector_id]
                reason = "没有来源达到阈值，按最高相关度兜底查询"
                item["reason"] = reason
                selections = [
                    SourceSelection(
                        connector_id=best.connector_id,
                        source_kind=best.source_kind,
                        score=float(item["score"]),
                        reason=reason,
                        required=bool(item["required"]),
                    )
                ]
            else:
                fallback = "zero-hit-all-authorized"
                selections = [
                    SourceSelection(
                        connector_id=item.connector_id,
                        source_kind=item.source_kind,
                        score=0.0,
                        reason="模型不可用且未命中明确来源，按预算兜底查询",
                        required=item.source_kind in required_sources,
                    )
                    for item in selectable
                ]
                for selection in selections:
                    evaluation_data[selection.connector_id]["reason"] = selection.reason
            eligible_count = len(selections)
        preferences = self.revision_config.routing.preferred_sources if self.revision_config else ()

        def preference_order(item: SourceSelection) -> int:
            return next((i for i, value in enumerate(preferences)
                         if value in {item.connector_id, item.source_kind}), len(preferences))

        selections.sort(key=lambda item: (
            not item.required, preference_order(item), -item.score, item.connector_id,
        ))
        fallback_first_round = round_number == 1 and selections and rank_result.model_status != "complete"
        if fallback_first_round and not any(item.required for item in selections):
            source_kinds = {item.source_kind for item in selections}
            if "logistics" in source_kinds and {
                "后勤",
                "食堂",
                "园区",
                "班车",
                "会议室",
            } & set(terms):
                selections = [
                    item for item in selections if item.source_kind == "logistics"
                ]
            elif "wiki" in source_kinds and {
                "代码",
                "开发",
                "研发",
                "编程",
                "上线",
                "准则",
            } & set(terms):
                selections = [
                    item
                    for item in selections
                    if item.source_kind in {"wiki", "document"}
                ]
        if round_number > 1 and previously_attempted:
            if selections and not allow_revisit:
                fallback = "round-reassessed-untried"
            elif selections and allow_revisit:
                fallback = "round-reassessed-revisit"
            else:
                selections = []
                fallback = "round-reassessed-no-new-source"
        if len(selections) > self.max_sources:
            if fallback in {"none", "zero-hit-all-authorized"}:
                fallback = "too-many-budget-trimmed"
            required_items = [item for item in selections if item.required]
            optional_items = [item for item in selections if not item.required]
            selections = (required_items + optional_items)[: self.max_sources]
        selected_ids = {item.connector_id for item in selections}
        for connector_id, data in evaluation_data.items():
            if (
                bool(data["qualifies"])
                and not bool(data["attempted_before"] and not allow_revisit)
                and connector_id not in selected_ids
            ):
                data["reason"] = "达到查询条件，但未进入本轮 Top-K / 预算范围"
        evaluations = tuple(
            SourceRouteEvaluation(
                connector_id=capability.connector_id,
                source_kind=capability.source_kind,
                model_score=round(float(data["model_score"]), 4),
                score=round(float(data["score"]), 4),
                selected=capability.connector_id in selected_ids,
                reason=str(data["reason"]),
                required=bool(data["required"]),
                planned=bool(data["planned"]),
                attempted_before=bool(data["attempted_before"]),
                policy_action=(
                    str(data["policy_action"])
                    if data["policy_action"] is not None
                    else None
                ),
                policy_reason_code=(
                    str(data["policy_reason_code"])
                    if data["policy_reason_code"] is not None
                    else None
                ),
                policy_rule_ids=tuple(data["policy_rule_ids"]),
            )
            for capability in authorized
            for data in (evaluation_data[capability.connector_id],)
        )
        round_id = f"{subquestion.subquestion_id}:round-{round_number}"
        digest = hashlib.sha256(
            (
                round_id + "|" + "|".join(item.connector_id for item in selections)
            ).encode("utf-8")
        ).hexdigest()[:10]
        summary = (
            f"对 {len(authorized)} 个有权来源完成评分，"
            f"{eligible_count} 个达到查询条件，实际查询 {len(selections)} 个来源。"
        )
        return RouteReceipt(
            route_id=f"route-{digest}",
            subquestion_id=subquestion.subquestion_id,
            round_id=round_id,
            selected=tuple(selections),
            evaluated=evaluations,
            evaluated_count=len(evaluations),
            eligible_count=eligible_count,
            selection_threshold=round(ranker_threshold, 4),
            fallback=fallback,
            summary=summary,
            selection_engine=rank_result.engine,
            reranker_model=rank_result.reranker_model,
            rerank_elapsed_ms=rank_result.rerank_elapsed_ms,
            routing_elapsed_ms=max(
                0, int((time.perf_counter() - routing_started) * 1000)
            ),
            model_status=rank_result.model_status,
            policy_version=self.policy.version,
            routing_query=routing_query_text(subquestion),
            business_policy_id=(
                policy_evaluation.policy_id if policy_evaluation is not None else None
            ),
            business_policy_version=(
                policy_evaluation.policy_version
                if policy_evaluation is not None
                else None
            ),
            business_policy_digest=(
                policy_evaluation.policy_digest
                if policy_evaluation is not None
                else None
            ),
        )

    def _route_business_rule(
        self,
        subquestion: SubQuestion,
        authorized: tuple[SourceCapability, ...],
        rule: BusinessSourceRule,
        started: float,
        *,
        round_number: int,
        previously_attempted: frozenset[str],
        allow_revisit: bool,
    ) -> RouteReceipt:
        """Apply a business choice only after the caller has filtered permissions."""
        wanted = set(rule.source_kinds)
        selected_items = []
        for item in authorized:
            if item.source_kind not in wanted:
                continue
            if not allow_revisit and item.source_kind in previously_attempted:
                continue
            selected_items.append(SourceSelection(
                connector_id=item.connector_id,
                source_kind=item.source_kind,
                score=1.0,
                reason=f"业务选源规则 {rule.rule_id} 指定",
                required=True,
            ))
        selected = tuple(selected_items)
        selected_ids = {item.connector_id for item in selected}
        evaluations = tuple(
            SourceRouteEvaluation(
                connector_id=item.connector_id,
                source_kind=item.source_kind,
                score=1.0 if item.connector_id in selected_ids else 0.0,
                selected=item.connector_id in selected_ids,
                reason=(
                    "此前轮次已查询，本轮不重复"
                    if item.source_kind in wanted and item.connector_id not in selected_ids
                    else f"业务选源规则 {rule.rule_id} 指定"
                    if item.source_kind in wanted
                    else f"业务选源规则 {rule.rule_id} 未指定"
                ),
                required=item.source_kind in wanted,
                attempted_before=item.source_kind in previously_attempted,
            )
            for item in authorized
        )
        round_id = f"{subquestion.subquestion_id}:round-{round_number}"
        digest = hashlib.sha256(
            (round_id + "|" + "|".join(item.connector_id for item in selected)).encode("utf-8")
        ).hexdigest()[:10]
        missing = sorted(wanted - {item.source_kind for item in authorized})
        return RouteReceipt(
            route_id=f"route-{digest}",
            subquestion_id=subquestion.subquestion_id,
            round_id=round_id,
            selected=selected,
            evaluated=evaluations,
            evaluated_count=len(evaluations),
            eligible_count=len(selected),
            summary=(
                f"业务规则 {rule.rule_id} 指定 {len(wanted)} 个来源；"
                f"本轮有权且可查询 {len(selected)} 个。"
                + (f"未获授权或不可用：{', '.join(missing)}。" if missing else "")
            ),
            selection_engine="business-source-rule",
            model_status="not-used",
            policy_version=self.policy.version,
            business_rule_id=rule.rule_id,
            business_rules_version=self.business_rules.version if self.business_rules else None,
            routing_query=routing_query_text(subquestion),
            routing_elapsed_ms=max(0, int((time.perf_counter() - started) * 1000)),
        )

    @staticmethod
    def _required_sources(subquestion: SubQuestion) -> set[str]:
        if subquestion.kind == "person-identity":
            return {"people", "news", "document"}
        if subquestion.kind == "tenure":
            return {"document"}
        if subquestion.kind == "public-activity":
            return {"news", "calendar"}
        current_terms = (
            subquestion.query_groups
            if (
                subquestion.search_strategy == "evidence-linked"
                and subquestion.query_groups
            )
            else (subquestion.objective, *subquestion.keywords)
        )
        raw = " ".join(current_terms)
        required: set[str] = set()
        if "日程" in raw:
            required.add("calendar")
        if "待办" in raw:
            required.add("todo")
        return required
