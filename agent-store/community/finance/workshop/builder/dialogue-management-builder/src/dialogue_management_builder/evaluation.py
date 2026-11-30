"""回放评测与审核式自优化（FEAT-006）：Dialogue 语义接入 Base 循环。

评测循环：加载合成测试对话集 → 逐样本创建独立
运行（RunMemory+RunBinding）→ 逐轮调 decide_with_latency → 收集决策轨迹 →
确定性断言比对预期 → 评测报告 + 待人工审核优化建议。零 LLM、零网络。
建议只进入待人工审核状态，不自动写入可运行资产。
"""

from __future__ import annotations

import json
import math
from copy import deepcopy
from dataclasses import asdict, dataclass, field
from hashlib import sha256
from pathlib import Path
from typing import Literal, Optional

from finance_builder_base.evaluation import (
    AcceptanceRule, EvaluationCase, EvaluationEngine,
    EvaluationReport as BaseEvaluationReport, ExpectedKind, MetricValue,
    RuleGroup, RuleOperator, SampleResult as BaseSampleResult,
)
from pydantic import Field, model_validator

from finance_builder_base import ResourceKind, ResourceRef

from .errors import DialogueGovernanceError, RESOLUTION_FAILED
from .intent_system import IntentSystem, IntentSystemConfig
from .interruption import InterruptEngine
from .latency import LatencyConfig
from .latency_decision import decide_with_latency
from .memory import RunMemory
from .models import CallFlow, GovernanceModel
from .release import RunManager
from .store import VersionedStore


# -- 样本模型 ----------------------------------------------------------------


class EvalTurn(GovernanceModel):
    """一轮测试输入。"""

    utterance: str = Field(min_length=1)
    variables: dict[str, str | int] = Field(default_factory=dict)


class EvaluationSample(GovernanceModel):
    """一个评测样本：合成对话 + 预期行为标注。"""

    sample_id: str = Field(min_length=1)
    category: str = "normal"
    description: str = ""
    flow_id: str = "FL-COLLECT"
    turns: list[EvalTurn] = Field(min_length=1)
    expected_actions: list[str] = Field(default_factory=list)
    expected_scripts: list[str] = Field(default_factory=list)
    expected_event_ids: list[str | None] = Field(default_factory=list)
    expected_intents: list[str | None] = Field(default_factory=list)
    max_latency_ms: int | None = Field(default=None, ge=1)
    expected_all_released: bool = True

    @model_validator(mode="after")
    def validate_turn_labels(self) -> EvaluationSample:
        for labels in (self.expected_event_ids, self.expected_intents):
            if labels and len(labels) != len(self.turns):
                raise ValueError("逐轮预期标注数量必须等于对话轮数")
        return self


def load_samples(source: ResourceRef, workspace_root: Path) -> list[EvaluationSample]:
    """Load only a governed development dataset from a workspace boundary."""

    if source.kind is not ResourceKind.WORKSPACE_PATH:
        raise ValueError("evaluation.final_gate.host_required")
    root = workspace_root.resolve()
    path = (root / source.locator).resolve()
    if not path.is_relative_to(root) or not path.is_file():
        raise ValueError("evaluation.dataset.unavailable")
    payload_bytes = path.read_bytes()
    if source.sha256 is not None and sha256(payload_bytes).hexdigest() != source.sha256:
        raise ValueError("evaluation.dataset.digest_mismatch")
    payload = json.loads(payload_bytes)
    items = payload.get("samples", payload if isinstance(payload, list) else [])
    return [EvaluationSample.model_validate(s) for s in items]


# -- 轨迹与报告 --------------------------------------------------------------


@dataclass
class TurnTrace:
    """一轮决策轨迹。"""

    turn_no: int
    utterance: str
    action: str
    chosen_script: Optional[str]
    channel: str
    degraded: bool
    degrade_reason: str
    gate_outcome: str
    latency_ms: int = 0
    consecutive_unmatched: int = 0
    event_id: Optional[str] = None
    winner_intent: str = ""
    candidates: list[dict] = field(default_factory=list)
    no_alternative: bool = False
    chosen_script_version: int | None = None
    latency_exceeded: bool = False
    gate: dict = field(default_factory=dict)
    latency_breakdown: dict = field(default_factory=dict)
    interrupted: dict | None = None
    ignored_intents: list[dict] = field(default_factory=list)
    unmatched: bool = False
    multi_intent: bool = False
    voice_asset_id: Optional[str] = None
    voice_version: Optional[str] = None
    task_completed: bool = False
    timed_out: bool = False
    evidence_complete: bool = True


@dataclass
class SampleResult:
    """一个样本的评测结论。"""

    sample_id: str
    category: str
    conclusion: str  # PASS / FAIL / NOT_EXECUTED
    failure_reasons: list[str] = field(default_factory=list)
    trace: list[TurnTrace] = field(default_factory=list)
    consecutive_unmatched_final: int = 0
    input_snapshot: list[dict] = field(default_factory=list)
    manifest_sha256: str = ""
    flow_version: int | None = None
    expected_event_ids: list[str | None] = field(default_factory=list)
    expected_actions: list[str] = field(default_factory=list)
    expected_intents: list[str | None] = field(default_factory=list)
    max_latency_ms: int | None = None


@dataclass
class EvaluationReport:
    """评测报告。"""

    total_samples: int = 0
    pass_count: int = 0
    fail_count: int = 0
    not_executed_count: int = 0
    risk_miss_count: int = 0
    wrong_route_count: int = 0
    script_gap_count: int = 0
    strategy_conflict_count: int = 0
    high_latency_count: int = 0
    degraded_count: int = 0
    p50_ms: int = 0
    p95_ms: int = 0
    timeout_rate: float = 0.0
    degradation_rate: float = 0.0
    failed_samples: list[dict] = field(default_factory=list)
    suggestions: list[dict] = field(default_factory=list)
    snapshot_id: str = ""
    config_digest: str = ""
    acceptance_digest: str = ""
    sample_results: list[SampleResult] = field(default_factory=list)
    base_report: BaseEvaluationReport | None = None
    metric_schema_version: str = "1.0"
    evaluation_mode: Literal["development", "final-gate"] = "development"

    def to_dict(self) -> dict:
        """提供可 JSON 序列化的公开报告，不暴露 Pydantic 内部对象。"""
        payload = asdict(self)
        base_payload = (
            self.base_report.model_dump(mode="json")
            if self.base_report else None)
        if self.evaluation_mode == "final-gate":
            payload["sample_results"] = [
                {
                    "sample_ref": _public_sample_ref(self.snapshot_id, item.sample_id),
                    "conclusion": item.conclusion,
                }
                for item in self.sample_results
            ]
            payload["failed_samples"] = [
                {
                    "sample_ref": _public_sample_ref(
                        self.snapshot_id, item["sample_id"]
                    ),
                    "conclusion": item["conclusion"],
                    "failure_stage": item["failure_stage"],
                    "reason_code": item["reason_code"],
                }
                for item in self.failed_samples
            ]
            payload["suggestions"] = []
            if base_payload is not None:
                base_payload["samples"] = []
        payload["base_report"] = base_payload
        return payload


def _digest(payload: object) -> str:
    return sha256(json.dumps(payload, ensure_ascii=False, sort_keys=True,
                             default=str).encode("utf-8")).hexdigest()


def _public_sample_ref(snapshot_id: str, sample_id: str) -> str:
    return sha256(f"{snapshot_id}:{sample_id}".encode("utf-8")).hexdigest()


@dataclass(frozen=True)
class _FrozenReplay:
    """一次评测的候选配置与流程版本，不从逐样本的 latest 重新选择。"""

    engine: IntentSystem
    intent_config: IntentSystemConfig
    interrupts: InterruptEngine
    latency_config: LatencyConfig
    flows: dict[str, tuple[CallFlow, str] | None]
    flow_errors: dict[str, str]
    config_digest: str


# -- 断言引擎 ----------------------------------------------------------------


def _check_sample(sample: EvaluationSample,
                  traces: list[TurnTrace]) -> SampleResult:
    """确定性三态判定：比对实际轨迹与预期。"""
    reasons: list[str] = []
    exp_actions = sample.expected_actions
    act_actions = [t.action for t in traces]
    if exp_actions and exp_actions != act_actions:
        reasons.append(f"动作序列不符：预期 {exp_actions}，实际 {act_actions}")
    if sample.expected_intents:
        for index, expected_intent in enumerate(sample.expected_intents):
            if expected_intent is not None and (
                index >= len(traces)
                or traces[index].winner_intent != expected_intent
            ):
                reasons.append(f"意图序列不符：第 {index + 1} 轮")
    if sample.expected_event_ids:
        for index, expected_event in enumerate(sample.expected_event_ids):
            if expected_event is not None and (
                index >= len(traces) or traces[index].event_id != expected_event
            ):
                reasons.append(f"风险事件漏检：第 {index + 1} 轮 {expected_event}")
    exp_scripts = sample.expected_scripts
    act_scripts = [t.chosen_script for t in traces if t.chosen_script]
    if exp_scripts and exp_scripts != act_scripts:
        reasons.append(f"话术序列不符：预期 {exp_scripts}，实际 {act_scripts}")
    not_released = [t for t in traces if t.gate_outcome != "released"]
    if not_released and sample.expected_all_released:
        reasons.append(f"{len(not_released)} 轮门禁未放行")
    if any(trace.chosen_script is None or trace.no_alternative
           for trace in traces):
        reasons.append("话术缺口：存在空候选或无替代话术")
    if any(_strategy_conflict(trace) for trace in traces):
        reasons.append("策略冲突：候选排除原因与最终选择矛盾")
    if sample.max_latency_ms is not None and any(
        trace.latency_ms > sample.max_latency_ms for trace in traces
    ):
        reasons.append(f"高时延路径：超过样本阈值 {sample.max_latency_ms} ms")
    conclusion = "PASS" if not reasons else "FAIL"
    return SampleResult(
        sample_id=sample.sample_id, category=sample.category,
        conclusion=conclusion, failure_reasons=reasons, trace=traces,
        consecutive_unmatched_final=traces[-1].consecutive_unmatched
        if traces else 0,
        expected_event_ids=sample.expected_event_ids,
        expected_actions=sample.expected_actions,
        expected_intents=sample.expected_intents,
        max_latency_ms=sample.max_latency_ms)


def _strategy_conflict(trace: TurnTrace) -> bool:
    if not trace.chosen_script:
        return False
    selected_found = False
    for candidate in trace.candidates:
        if candidate.get("script_id") == trace.chosen_script:
            selected_found = True
            if candidate.get("reason") not in {"selected", "no_alternative"}:
                return True
        if candidate.get("reason") == "selected":
            if candidate.get("script_id") != trace.chosen_script:
                return True
    return bool(trace.candidates) and not selected_found


def generate_suggestions(results: list[SampleResult]) -> list[dict]:
    """从失败样本生成待人工审核优化建议。"""
    suggestions: list[dict] = []
    for r in results:
        if r.conclusion != "FAIL":
            continue
        for reason in r.failure_reasons:
            if "风险事件漏检" in reason:
                kind, direction = "risk_rule", "复核风险事件识别词与中断规则"
            elif "策略冲突" in reason:
                kind, direction = "strategy_adjustment", "复核候选排除与最终选择规则"
            elif "动作序列不符" in reason or "意图序列不符" in reason:
                kind, direction = "route_adjustment", "检查意图体系对该表达的路由覆盖"
            elif "话术序列不符" in reason or "话术缺口" in reason:
                kind, direction = "script_gap", "检查已审核话术簇的覆盖缺口"
            else:
                continue
            suggestions.append({
                "type": kind, "sample_id": r.sample_id,
                "manifest_sha256": r.manifest_sha256,
                "evidence": reason, "suggestion": direction,
                "status": "pending_review"})
        if r.consecutive_unmatched_final > 0:
            suggestions.append({
                "type": "intent_gap", "sample_id": r.sample_id,
                "manifest_sha256": r.manifest_sha256,
                "evidence": f"连续 {r.consecutive_unmatched_final} 轮无命中",
                "suggestion": "考虑新增意图覆盖此类表达",
                "status": "pending_review"})
    return suggestions


def _percentile(values: list[int], pct: float) -> int:
    if not values:
        return 0
    ordered = sorted(values)
    rank = (len(ordered) - 1) * pct / 100.0
    lo, hi = int(math.floor(rank)), int(math.ceil(rank))
    if lo == hi:
        return ordered[lo]
    return int(round(ordered[lo] + (ordered[hi] - ordered[lo]) * (rank - lo)))


def _metric_counts(results: list[SampleResult]) -> dict[str, tuple[int, int]]:
    executed = [result for result in results
                if result.conclusion != "NOT_EXECUTED"]
    traces = [trace for result in executed for trace in result.trace]
    risk_pairs = []
    for result in executed:
        for index, expected_event in enumerate(result.expected_event_ids):
            if expected_event is not None and index < len(result.trace):
                risk_pairs.append((expected_event, result.trace[index].event_id))
    routable = [result for result in executed
                if result.expected_actions or result.expected_intents]
    candidate_traces = [trace for trace in traces if trace.candidates]
    timed = []
    for result in executed:
        for trace in result.trace:
            if trace.latency_ms > 0:
                timed.append((trace, result.max_latency_ms))
    return {
        "risk_miss_rate": (
            sum(expected != actual for expected, actual in risk_pairs),
            len(risk_pairs)),
        "wrong_route_rate": (
            sum(any(reason.startswith(("动作序列不符", "意图序列不符"))
                    for reason in result.failure_reasons)
                for result in routable), len(routable)),
        "script_gap_rate": (
            sum(trace.chosen_script is None or trace.no_alternative
                for trace in traces), len(traces)),
        "strategy_conflict_rate": (
            sum(_strategy_conflict(trace) for trace in candidate_traces),
            len(candidate_traces)),
        "high_latency_rate": (
            sum(trace.latency_exceeded or (
                limit is not None and trace.latency_ms > limit)
                for trace, limit in timed), len(timed)),
    }


def _metric(name: str, numerator: int, denominator: int) -> MetricValue:
    return MetricValue(name=name, numerator=numerator,
                       denominator=denominator,
                       value=numerator / denominator if denominator else None)


def build_report(results: list[SampleResult]) -> EvaluationReport:
    """汇总样本结果为评测报告（从 TurnTrace 提取真实时延与降级数据）。"""
    total = len(results)
    passes = sum(1 for r in results if r.conclusion == "PASS")
    fails = sum(1 for r in results if r.conclusion == "FAIL")
    not_exec = sum(1 for r in results if r.conclusion == "NOT_EXECUTED")

    all_traces = []
    for result in results:
        if result.conclusion != "NOT_EXECUTED":
            all_traces.extend(result.trace)
    latency_ms_list = [t.latency_ms for t in all_traces if t.latency_ms > 0]
    degraded_count = sum(1 for t in all_traces if t.degraded)
    counts = _metric_counts(results)

    return EvaluationReport(
        total_samples=total, pass_count=passes, fail_count=fails,
        not_executed_count=not_exec,
        risk_miss_count=counts["risk_miss_rate"][0],
        wrong_route_count=counts["wrong_route_rate"][0],
        script_gap_count=counts["script_gap_rate"][0],
        strategy_conflict_count=counts["strategy_conflict_rate"][0],
        high_latency_count=counts["high_latency_rate"][0],
        degraded_count=degraded_count,
        p50_ms=_percentile(latency_ms_list, 50),
        p95_ms=_percentile(latency_ms_list, 95),
        timeout_rate=round(sum(t.latency_exceeded for t in all_traces)
                           / max(len(all_traces), 1), 4),
        degradation_rate=round(degraded_count / max(len(all_traces), 1), 4),
        failed_samples=[
            {"sample_id": r.sample_id, "conclusion": r.conclusion,
             "reasons": r.failure_reasons, "input": r.input_snapshot,
             "trace": [trace.__dict__ for trace in r.trace],
             "manifest_sha256": r.manifest_sha256,
             "flow_version": r.flow_version}
            for r in results if r.conclusion != "PASS"],
        suggestions=generate_suggestions(results))


# -- 配置对比 ----------------------------------------------------------------


def compare_reports(old: EvaluationReport,
                    new: EvaluationReport) -> dict:
    """仅在测试集、验收规则及指标口径一致时比较两个候选配置。"""
    if not old.snapshot_id or old.snapshot_id != new.snapshot_id:
        return {"comparable": False, "reason": "测试集或预期标注不一致"}
    if old.acceptance_digest != new.acceptance_digest:
        return {"comparable": False, "reason": "验收规则不一致"}
    if not old.base_report or not new.base_report:
        return {"comparable": False, "reason": "缺少 Base Evaluation 证据"}
    if old.metric_schema_version != new.metric_schema_version:
        return {"comparable": False, "reason": "指标口径版本不一致"}
    old_metrics = {item.name for item in old.base_report.metrics}
    new_metrics = {item.name for item in new.base_report.metrics}
    if old_metrics != new_metrics:
        return {"comparable": False, "reason": "指标口径不一致"}
    attrs = ["total_samples", "pass_count", "fail_count",
             "not_executed_count", "risk_miss_count", "wrong_route_count",
             "script_gap_count", "strategy_conflict_count",
             "high_latency_count", "degraded_count", "p50_ms", "p95_ms"]
    diffs = {}
    for a in attrs:
        old_value, new_value = getattr(old, a), getattr(new, a)
        if old_value != new_value:
            diffs[a] = {"old": old_value, "new": new_value}
    old_failed = {item["sample_id"] for item in old.failed_samples}
    new_failed = {item["sample_id"] for item in new.failed_samples}
    return {
        "comparable": True, "snapshot_id": old.snapshot_id,
        "old_config_digest": old.config_digest,
        "new_config_digest": new.config_digest,
        "diffs": diffs,
        "unchanged": {a: getattr(old, a) for a in attrs
                      if getattr(old, a) == getattr(new, a)},
        "new_failures": sorted(new_failed - old_failed),
        "resolved_failures": sorted(old_failed - new_failed),
    }


# -- 回放引擎 ----------------------------------------------------------------


class ReplayEngine:
    """确定性回放引擎：驱动决策管线并收集轨迹。

    R3 修复：治理错误 → NOT_EXECUTED（非 FAIL）；时延从 decide_with_latency
    真实提取（非 consecutive_unmatched proxy）。
    """

    def __init__(self, store: VersionedStore, manager: RunManager,
                 engine: IntentSystem, intent_config: IntentSystemConfig,
                 interrupts: InterruptEngine, latency_config: LatencyConfig):
        self.store = store
        self.manager = manager
        self.engine = engine
        self.intent_config = intent_config
        self.interrupts = interrupts
        self.latency_config = latency_config
        self.active_flow_versions: dict[str, int] = {}

    def rollback(self, flow_id: str, version: int) -> str:
        """校验旧 Manifest 后，仅切换本引擎后续回放默认流程版本。"""
        try:
            flow = CallFlow.model_validate(self.store.get("flow", flow_id, version))
            manifest = self.manager.freeze(flow)
        except (DialogueGovernanceError, ValueError) as exc:
            raise DialogueGovernanceError(
                RESOLUTION_FAILED, f"回滚目标 {flow_id} v{version} 不可解析"
            ) from exc
        self.active_flow_versions[flow_id] = version
        return manifest.content_sha256

    def _freeze(self, samples: list[EvaluationSample]) -> _FrozenReplay:
        intent_config = deepcopy(self.intent_config)
        engine = IntentSystem(deepcopy(self.engine.config))
        interrupts = InterruptEngine(deepcopy(self.interrupts.config))
        latency_config = deepcopy(self.latency_config)
        flows: dict[str, tuple[CallFlow, str] | None] = {}
        flow_errors: dict[str, str] = {}
        for flow_id in dict.fromkeys(sample.flow_id for sample in samples):
            version = self.active_flow_versions.get(flow_id)
            if version is None:
                version = self.store.latest_version("flow", flow_id)
            if version is None:
                flows[flow_id] = None
                flow_errors[flow_id] = f"流程 {flow_id} 未登记"
                continue
            try:
                flow = CallFlow.model_validate(
                    self.store.get("flow", flow_id, version))
                manifest = self.manager.freeze(flow)
                flows[flow_id] = (flow, manifest.content_sha256)
            except (DialogueGovernanceError, ValueError) as exc:
                flows[flow_id] = None
                code = exc.code if isinstance(exc, DialogueGovernanceError) \
                    else RESOLUTION_FAILED
                flow_errors[flow_id] = f"[{code}] 绑定流程不可解析"
        digest = _digest({
            "intent": intent_config.model_dump(mode="json"),
            "recognition": engine.config.model_dump(mode="json"),
            "interrupt": interrupts.config.model_dump(mode="json"),
            "latency": latency_config.model_dump(mode="json"),
            "flows": {key: (
                {"version": item[0].version, "manifest": item[1]}
                if item else {"error": flow_errors[key]})
                for key, item in flows.items()},
        })
        return _FrozenReplay(engine, intent_config, interrupts,
                             latency_config, flows, flow_errors, digest)

    def replay_sample(self, sample: EvaluationSample,
                      run_id: str,
                      _frozen: _FrozenReplay | None = None) -> SampleResult:
        """回放一个样本：逐轮驱动决策管线并收集轨迹。

        治理错误 → NOT_EXECUTED（样本未能完整执行，非断言失败）。
        """
        frozen = _frozen or self._freeze([sample])
        pinned = frozen.flows.get(sample.flow_id)
        input_snapshot = [turn.model_dump(mode="json") for turn in sample.turns]
        if pinned is None:
            return SampleResult(
                sample_id=sample.sample_id, category=sample.category,
                conclusion="NOT_EXECUTED",
                failure_reasons=[frozen.flow_errors.get(
                    sample.flow_id, "[RESOLUTION_FAILED] 绑定流程不可解析")],
                input_snapshot=input_snapshot)
        flow, manifest_sha = pinned
        try:
            binding = self.manager.bind(run_id, flow)
        except (DialogueGovernanceError, ValueError) as exc:
            code = exc.code if isinstance(exc, DialogueGovernanceError) \
                else RESOLUTION_FAILED
            return SampleResult(
                sample_id=sample.sample_id, category=sample.category,
                conclusion="NOT_EXECUTED",
                failure_reasons=[f"[{code}] 绑定流程不可解析"],
                input_snapshot=input_snapshot, flow_version=flow.version,
                manifest_sha256=manifest_sha)
        if binding.manifest.content_sha256 != manifest_sha:
            return SampleResult(
                sample_id=sample.sample_id, category=sample.category,
                conclusion="NOT_EXECUTED",
                failure_reasons=["[RESOLUTION_FAILED] Manifest 与冻结版本不一致"],
                input_snapshot=input_snapshot, flow_version=flow.version,
                manifest_sha256=manifest_sha)
        memory = RunMemory()
        traces: list[TurnTrace] = []
        for i, turn in enumerate(sample.turns, 1):
            try:
                rec = decide_with_latency(
                    self.manager, frozen.interrupts, frozen.engine,
                    frozen.intent_config, frozen.latency_config,
                    memory, binding, stage=sample.flow_id,
                    utterance=turn.utterance, variables=dict(turn.variables))
                chosen = rec.chosen_script_ref.get("asset_id") \
                    if rec.chosen_script_ref else None
                latency_ms = rec.latency.get("total_ms", 0) \
                    if isinstance(rec.latency, dict) else 0
                traces.append(TurnTrace(
                    turn_no=i, utterance=turn.utterance,
                    action=rec.action, chosen_script=chosen,
                    channel=rec.channel, degraded=rec.degraded,
                    degrade_reason=rec.degrade_reason,
                    gate_outcome=rec.gate.get("outcome", "unknown"),
                    latency_ms=latency_ms,
                    consecutive_unmatched=rec.consecutive_unmatched,
                    event_id=(rec.event or {}).get("event_id"),
                    winner_intent=rec.winner_intent,
                    candidates=deepcopy(rec.candidates),
                    no_alternative=rec.no_alternative,
                    chosen_script_version=(
                        rec.chosen_script_ref or {}).get("version"),
                    latency_exceeded=bool(rec.latency.get("exceeded"))
                    if isinstance(rec.latency, dict) else False,
                    gate=deepcopy(rec.gate),
                    latency_breakdown=deepcopy(rec.latency),
                    interrupted=deepcopy(rec.interrupted),
                    ignored_intents=deepcopy(rec.ignored_intents),
                    unmatched=rec.unmatched,
                    multi_intent=rec.multi_intent))
            except (DialogueGovernanceError, KeyError, ValueError) as exc:
                # 受控配置/治理错误 → 样本未能完整执行，不计业务失败。
                code = exc.code if isinstance(exc, DialogueGovernanceError) \
                    else RESOLUTION_FAILED
                return SampleResult(
                    sample_id=sample.sample_id, category=sample.category,
                    conclusion="NOT_EXECUTED",
                    failure_reasons=[f"治理错误: [{code}] 回放配置不可解析"],
                    trace=traces, input_snapshot=input_snapshot,
                    manifest_sha256=manifest_sha,
                    flow_version=flow.version)
        result = _check_sample(sample, traces)
        result.input_snapshot = input_snapshot
        result.manifest_sha256 = manifest_sha
        result.flow_version = flow.version
        return result

    def evaluate(self, samples: list[EvaluationSample],
                 prefix: str = "eval",
                 acceptance: RuleGroup | None = None) -> EvaluationReport:
        """使用 Base 的固定快照、逐样本循环与规则结论产出 Dialogue 报告。"""
        if len({sample.sample_id for sample in samples}) != len(samples):
            raise ValueError("评测样本 ID 必须唯一")
        frozen = self._freeze(samples)
        cases = [EvaluationCase(
            case_id=sample.sample_id,
            input=sample.model_dump(mode="json"),
            expected={"actions": sample.expected_actions,
                      "scripts": sample.expected_scripts,
                      "all_released": sample.expected_all_released},
            expected_kind=ExpectedKind.CLOSED,
        ) for sample in samples]
        captured: dict[str, SampleResult] = {}

        class Invoker:
            @staticmethod
            def invoke(case: EvaluationCase) -> dict:
                sample = EvaluationSample.model_validate(case.input)
                result = self_outer.replay_sample(
                    sample, f"{prefix}-{case.case_id}", frozen)
                captured[case.case_id] = result
                return {"conclusion": result.conclusion}

        class Expected:
            @staticmethod
            def matches(case: EvaluationCase, actual: dict) -> bool | None:
                if actual["conclusion"] == "NOT_EXECUTED":
                    return None
                return actual["conclusion"] == "PASS"

        self_outer = self
        execution_rule = AcceptanceRule(metric="execution_rate",
                                        operator=RuleOperator.EQ,
                                        threshold=1.0)
        rules = (RuleGroup(logic="all", rules=(execution_rule,),
                           groups=(acceptance,)) if acceptance else RuleGroup(
            logic="all", rules=(AcceptanceRule(
                metric="acceptance_not_configured",
                operator=RuleOperator.EQ, threshold=1.0),)))
        base = EvaluationEngine().run(
            cases, invoker=Invoker(), expected=Expected(),
            metrics=_DialogueMetrics(captured), acceptance=rules)
        results = [captured.get(case.case_id) or SampleResult(
            sample_id=case.case_id,
            category=EvaluationSample.model_validate(case.input).category,
            conclusion="NOT_EXECUTED",
            failure_reasons=["[evaluation.sample_failed] 回放未完成"],
            input_snapshot=case.input["turns"],
        ) for case in cases]
        report = build_report(results)
        report.snapshot_id = base.snapshot_id
        report.config_digest = frozen.config_digest
        report.acceptance_digest = _digest(
            acceptance.model_dump(mode="json") if acceptance else None)
        report.sample_results = results
        report.base_report = base
        return report


class _DialogueMetrics:
    """把 Dialogue 样本事实交给 Base 规则引擎，不在 Base 内嵌业务语义。"""

    def __init__(self, captured: dict[str, SampleResult]) -> None:
        self.captured = captured

    def calculate(self, cases: tuple[EvaluationCase, ...],
                  results: tuple[BaseSampleResult, ...]) -> tuple[MetricValue, ...]:
        observed = [self.captured[item.case_id] for item in results
                    if item.case_id in self.captured]
        completed = [item for item in observed
                     if item.conclusion != "NOT_EXECUTED"]
        numerator = sum(item.conclusion == "PASS" for item in completed)
        denominator = len(completed)
        counts = _metric_counts(observed)
        timed_traces = []
        for item in completed:
            for trace in item.trace:
                if trace.latency_ms > 0:
                    timed_traces.append(trace)
        timed = [trace.latency_ms for trace in timed_traces]
        metrics = [
            _metric("execution_rate", len(completed), len(cases)),
            _metric("sample_pass_rate", numerator, denominator),
            *(_metric(name, *pair) for name, pair in counts.items()),
            MetricValue(name="latency_p50_ms", value=float(_percentile(timed, 50))
                        if timed else None, numerator=len(timed),
                        denominator=len(timed)),
            MetricValue(name="latency_p95_ms", value=float(_percentile(timed, 95))
                        if timed else None, numerator=len(timed),
                        denominator=len(timed)),
            _metric("timeout_degradation_rate",
                    sum(trace.degraded and trace.latency_exceeded
                        for trace in timed_traces),
                    len(timed)),
        ]
        return tuple(metrics)
