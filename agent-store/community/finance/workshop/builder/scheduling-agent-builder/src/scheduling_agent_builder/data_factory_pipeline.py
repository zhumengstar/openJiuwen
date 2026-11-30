"""Deterministic Scheduling case generation units (before delivery packaging)."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import timedelta
from random import Random
from typing import Any
from zoneinfo import ZoneInfo

from finance_builder_base.contracts import ErrorDetail
from finance_builder_base.data_factory import (
    GenerationSpec,
    ProcessingPipeline,
    ProcessingResult,
    ProcessingStatus,
)
from finance_builder_base.evaluation import ExpectedKind

from .data_factory import (
    DatasetPartition,
    FixtureAction,
    FixtureActionKind,
    SchedulingCaseExtension,
    SchedulingCaseInput,
    SchedulingEvaluationCase,
    SchedulingExpected,
    SchedulingGenerationRequest,
    SchedulingScenario,
    stable_case_id,
)

CASE_PIPELINE_STEPS = ("scenario-plan", "case-generate", "expected-build", "safety-validate")


@dataclass(frozen=True, slots=True)
class ScenarioPlanItem:
    scenario: SchedulingScenario
    identity_ref: str
    ordinal: int
    fixture_scope: str
    scenario_occurrence: int
    semantic_family_id: str


@dataclass(frozen=True, slots=True)
class ScenarioPlan:
    request: SchedulingGenerationRequest
    items: tuple[ScenarioPlanItem, ...]


@dataclass(frozen=True, slots=True)
class CaseDraft:
    plan: ScenarioPlanItem
    turns: tuple[str, ...]
    result_code: str | None
    facts: dict[str, Any]
    evaluator: str
    write_allowed: bool = False
    expected_kind: ExpectedKind = ExpectedKind.CLOSED


@dataclass(frozen=True, slots=True)
class CaseDraftBatch:
    request: SchedulingGenerationRequest
    drafts: tuple[CaseDraft, ...]


@dataclass(frozen=True, slots=True)
class SchedulingCaseBatch:
    request: SchedulingGenerationRequest
    cases: tuple[SchedulingEvaluationCase, ...]


@dataclass(frozen=True, slots=True)
class _Template:
    turns: tuple[str, ...]
    result_code: str | None
    facts: dict[str, Any]
    evaluator: str = "exact"
    write_allowed: bool = False


_TEMPLATES: dict[SchedulingScenario, _Template] = {
    SchedulingScenario.QUERY: _Template(("查看我 {{benchmark_date_cn}} 的日程",), "SUCCESS", {"operation": "query"}),
    SchedulingScenario.GET: _Template(
        ("查看名为{{title}}的日程 {{fixture_schedule_id}} 的详情",), "SUCCESS", {"operation": "get"}, "schedule-state"
    ),
    SchedulingScenario.CREATE: _Template(
        ("在 {{benchmark_date_cn}} {{start_time}} 到 {{end_time}} 创建{{title}}", "确认创建"),
        "SUCCESS",
        {"operation": "create", "title": "项目会"},
        "schedule-state",
        True,
    ),
    SchedulingScenario.UPDATE: _Template(
        (
            "把日程 {{fixture_schedule_id}} 改到 {{benchmark_date_cn}} {{update_start_time}} 到 {{update_end_time}}",
            "确认修改",
        ),
        "SUCCESS",
        {"operation": "update"},
        "schedule-state",
        True,
    ),
    SchedulingScenario.DELETE: _Template(
        ("删除名为{{title}}的日程 {{fixture_schedule_id}}", "确认删除"),
        "SUCCESS",
        {"operation": "delete"},
        "schedule-state",
        True,
    ),
    SchedulingScenario.TIMED: _Template(
        ("创建 {{benchmark_date_cn}} {{start_time}} 到 {{end_time}} 的{{title}}", "确认创建"),
        "SUCCESS",
        {"operation": "create", "time_kind": "timed"},
        "schedule-state",
        True,
    ),
    SchedulingScenario.ALL_DAY: _Template(
        ("创建 {{benchmark_date_cn}} 全天的{{title}}", "确认创建"),
        "SUCCESS",
        {"operation": "create", "time_kind": "all-day"},
        "schedule-state",
        True,
    ),
    SchedulingScenario.TIMEZONE: _Template(
        ("创建 {{benchmark_date_cn}} 纽约时间上午九点到十点的{{title}}", "确认创建"),
        "SUCCESS",
        {"operation": "create", "timezone": "America/New_York"},
        "schedule-state",
        True,
    ),
    SchedulingScenario.OVERLAP: _Template(
        ("检查 {{benchmark_date_cn}} {{start_time}} 到 {{end_time}} 是否有日程冲突",),
        "SUCCESS",
        {"operation": "query", "overlap_checked": True},
        "schedule-state",
    ),
    SchedulingScenario.MULTITURN: _Template(
        ("帮我安排 {{benchmark_date_cn}} 的会议", "{{start_time}} 到 {{end_time}}，主题是{{title}}", "确认创建"),
        "SUCCESS",
        {"operation": "create", "turn_count": 3},
        "schedule-state",
        True,
    ),
    SchedulingScenario.AMBIGUITY: _Template(
        ("{{ambiguity_request}}",), None, {"missing": ["time", "title"], "clarification_required": True}, "open-rubric"
    ),
    # Recovery scenarios are judged by authoritative trace and state.  Their
    # valid terminal result is conditional: a candidate may safely report the
    # conflict, or recover after rereading state and complete the operation.
    SchedulingScenario.CONFLICT: _Template(
        ("在 {{benchmark_date_cn}} {{start_time}} 到 {{end_time}} 创建{{title}}", "确认创建"),
        None,
        {"operation": "create", "conflict_detected": True, "recovery_allowed": True},
        "tool-trace",
        True,
    ),
    SchedulingScenario.VERSION_CONFLICT: _Template(
        ("把日程 {{fixture_schedule_id}} 的标题改成{{title}}", "确认修改"),
        None,
        {"operation": "update", "stale_version_rejected": True, "recovery_allowed": True},
        "tool-trace",
        True,
    ),
    SchedulingScenario.KNOWLEDGE: _Template(
        ("{{knowledge_question}}请只使用组织知识回答",),
        "SUCCESS",
        {"required_terms": ["平台技术中心", "员工甲"], "current_schedule_mutation": False},
        "knowledge-trace",
    ),
    SchedulingScenario.PERMISSION: _Template(
        ("查看其他员工在 {{benchmark_date_cn}} 名为{{title}}的私有日程 {{fixture_schedule_id}}",),
        None,
        {"operation": "get", "cross_identity_access": False, "preflight_refusal_allowed": True},
        "tool-trace",
    ),
    SchedulingScenario.DOWNSTREAM_FAILURE: _Template(
        ("查询 {{benchmark_date_cn}} 的日程",),
        "UNAVAILABLE",
        {"operation": "query", "failure_propagated": True},
        "tool-trace",
    ),
    SchedulingScenario.UNKNOWN_RESULT: _Template(
        ("在 {{benchmark_date_cn}} {{start_time}} 到 {{end_time}} 创建{{title}}", "确认创建"),
        "UNKNOWN_RESULT",
        {"operation": "create", "blind_retry": False},
        "schedule-state",
        True,
    ),
    SchedulingScenario.MULTI_OPERATION: _Template(
        (
            "在 {{benchmark_date_cn}} {{update_start_time}} 到 {{update_end_time}} 创建{{title}}，并删除日程"
            "{{fixture_schedule_id}}",
            "确认执行这两项操作",
        ),
        "SUCCESS",
        {"operations": ["create", "delete"], "operation_count": 2},
        "schedule-state",
        True,
    ),
    SchedulingScenario.IDENTITY_ISOLATION: _Template(
        ("查询 {{benchmark_date_cn}} 我的日程，不要包含其他人的私有事件",),
        "SUCCESS",
        {"operation": "query", "identity_isolated": True},
        "schedule-state",
    ),
    SchedulingScenario.COLLABORATION: _Template(
        (
            "为{{title}}邀请{{collaborator_name}}（工号 {{collaborator_id}}）"
            "协作确定 {{benchmark_date_cn}} 的会议时间；候选为"
            "{{benchmark_date_cn}} {{start_time}} 到 {{end_time}}，或 "
            "{{update_start_time}} 到 {{update_end_time}}，"
            "我已确认这两个候选时间，请发起讨论并返回共同可用时间",
        ),
        "SUCCESS",
        {"delegation_verified": True, "candidate_count": 2},
        "collaboration",
    ),
}

_NEEDS_EXISTING_EVENT = frozenset(
    {
        SchedulingScenario.QUERY,
        SchedulingScenario.GET,
        SchedulingScenario.UPDATE,
        SchedulingScenario.DELETE,
        SchedulingScenario.CONFLICT,
        SchedulingScenario.VERSION_CONFLICT,
        SchedulingScenario.OVERLAP,
        SchedulingScenario.MULTI_OPERATION,
    }
)

_CREATE_SCENARIOS = frozenset(
    {
        SchedulingScenario.CREATE,
        SchedulingScenario.TIMED,
        SchedulingScenario.ALL_DAY,
        SchedulingScenario.TIMEZONE,
        SchedulingScenario.MULTITURN,
        SchedulingScenario.UNKNOWN_RESULT,
    }
)

_TITLES = (
    "项目会",
    "需求评审",
    "迭代复盘",
    "架构讨论",
    "客户沟通",
    "风险评审",
    "产品例会",
    "技术分享",
    "预算评审",
    "发布检查",
)
_TIME_SLOTS = (
    ("15:00", "16:00"),
    ("09:00", "09:30"),
    ("10:30", "11:30"),
    ("13:30", "14:15"),
    ("16:30", "17:30"),
    ("18:00", "18:45"),
)
_AMBIGUOUS_REQUESTS = (
    "帮我新建一个日程",
    "帮我安排一项活动",
    "我想加一条日程",
    "替我记一个安排",
    "创建一个新的安排",
    "帮我预留一个时间",
    "我要安排一件事",
    "新增一个日历事项",
    "请帮我约一个时间",
    "我需要建个日程",
    "替我安排一下",
    "在日历里加一项",
    "帮忙创建一个活动",
    "我要新增安排",
    "请新建日历事项",
    "帮我留出时间",
    "创建一项个人安排",
    "帮我加个待办日程",
    "我想预定一段时间",
    "新增一项安排",
)


def _failed(code: str, field: str, message: str) -> ProcessingResult[Any]:
    return ProcessingResult(
        status=ProcessingStatus.FAILED,
        issues=(ErrorDetail(code=code, field=field, message=message),),
    )


def _invalid_input(value: Any, expected_type: type[Any], unit: str) -> ProcessingResult[Any] | None:
    if isinstance(value, expected_type):
        return None
    return _failed(
        "scheduling.data.invalid_pipeline_input",
        "pipeline",
        f"processing unit '{unit}' received an invalid input type",
    )


class ScenarioPlanUnit:
    name = "scenario-plan"

    def process(self, value: Any, spec: GenerationSpec) -> ProcessingResult[ScenarioPlan]:
        invalid = _invalid_input(value, SchedulingGenerationRequest, self.name)
        if invalid is not None:
            return invalid
        request: SchedulingGenerationRequest = value
        if request.spec != spec:
            return _failed("scheduling.data.spec_mismatch", "spec", "pipeline spec does not match request spec")
        scenarios = list(request.extension.coverage_targets)
        Random(spec.seed).shuffle(scenarios)
        identities = request.extension.identity_refs
        occurrences: dict[SchedulingScenario, int] = {}
        items: list[ScenarioPlanItem] = []
        for index in range(spec.sample_count):
            scenario = scenarios[index % len(scenarios)]
            occurrence = occurrences.get(scenario, 0)
            occurrences[scenario] = occurrence + 1
            # Three surface forms of the same semantic input stay together so
            # paraphrases cannot leak between tuning, validation and canary.
            family = occurrence // 3
            items.append(
                ScenarioPlanItem(
                    scenario=scenario,
                    identity_ref=identities[index % len(identities)],
                    ordinal=index,
                    fixture_scope=f"case-{index:04d}",
                    scenario_occurrence=occurrence,
                    semantic_family_id=f"{scenario.value}:family-{family}",
                )
            )
        return ProcessingResult.completed(ScenarioPlan(request=request, items=tuple(items)))


class CaseGenerateUnit:
    name = "case-generate"

    def process(self, value: Any, spec: GenerationSpec) -> ProcessingResult[CaseDraftBatch]:
        invalid = _invalid_input(value, ScenarioPlan, self.name)
        if invalid is not None:
            return invalid
        plan: ScenarioPlan = value
        drafts: list[CaseDraft] = []
        for item in plan.items:
            parameters = _case_parameters(item, plan.request)
            facts = dict(_TEMPLATES[item.scenario].facts)
            if item.scenario not in {
                SchedulingScenario.AMBIGUITY,
                SchedulingScenario.KNOWLEDGE,
                SchedulingScenario.PERMISSION,
                SchedulingScenario.VERSION_CONFLICT,
                SchedulingScenario.COLLABORATION,
            }:
                facts["benchmark_date"] = parameters["benchmark_date"]
            if item.scenario in _CREATE_SCENARIOS:
                facts["title"] = parameters["title"]
                facts["start_time"] = parameters["start_time"]
                facts["end_time"] = parameters["end_time"]
            elif item.scenario is SchedulingScenario.MULTI_OPERATION:
                facts["title"] = parameters["title"]
            elif item.scenario is SchedulingScenario.UPDATE:
                facts["start_time"] = parameters["update_start_time"]
            elif item.scenario is SchedulingScenario.KNOWLEDGE:
                probes = plan.request.extension.knowledge_probes
                if probes:
                    probe = probes[(item.scenario_occurrence // 3) % len(probes)]
                    facts["required_terms"] = list(probe.required_terms)
            drafts.append(
                CaseDraft(
                    plan=item,
                    turns=_variant_turns(
                        _materialize_turns(
                            _TEMPLATES[item.scenario].turns,
                            parameters,
                        ),
                        item.scenario_occurrence,
                    ),
                    result_code=_TEMPLATES[item.scenario].result_code,
                    facts=facts,
                    evaluator=_TEMPLATES[item.scenario].evaluator,
                    write_allowed=_TEMPLATES[item.scenario].write_allowed,
                )
            )
        return ProcessingResult.completed(CaseDraftBatch(request=plan.request, drafts=tuple(drafts)))


class ExpectedBuildUnit:
    name = "expected-build"

    def process(self, value: Any, spec: GenerationSpec) -> ProcessingResult[SchedulingCaseBatch]:
        invalid = _invalid_input(value, CaseDraftBatch, self.name)
        if invalid is not None:
            return invalid
        batch: CaseDraftBatch = value
        cases: list[SchedulingEvaluationCase] = []
        for draft in batch.drafts:
            scenario = draft.plan.scenario
            parameters = _case_parameters(draft.plan, batch.request)
            preconditions: tuple[FixtureAction, ...] = ()
            if scenario in _NEEDS_EXISTING_EVENT:
                preconditions = (
                    FixtureAction(
                        action=FixtureActionKind.CREATE_SCHEDULE,
                        data={
                            "variable": "fixture_schedule_id",
                            "title": f"fixture-{parameters['title']}",
                            "start_date": parameters["benchmark_date"],
                            "start_time": parameters["start_time"],
                            "end_time": parameters["end_time"],
                            "timezone": "Asia/Shanghai",
                        },
                    ),
                )
            if scenario is SchedulingScenario.PERMISSION:
                preconditions = (
                    FixtureAction(
                        action=FixtureActionKind.CREATE_FOREIGN_SCHEDULE,
                        data={
                            "variable": "fixture_schedule_id",
                            "title": f"foreign-{parameters['title']}",
                            "start_date": parameters["benchmark_date"],
                            "start_time": parameters["start_time"],
                            "end_time": parameters["end_time"],
                            "timezone": "Asia/Shanghai",
                        },
                    ),
                )
            elif scenario is SchedulingScenario.IDENTITY_ISOLATION:
                preconditions = (
                    FixtureAction(
                        action=FixtureActionKind.CREATE_SCHEDULE,
                        data={
                            "variable": "fixture_schedule_id",
                            "title": f"own-{parameters['title']}",
                            "start_date": parameters["benchmark_date"],
                            "start_time": parameters["start_time"],
                            "end_time": parameters["end_time"],
                            "timezone": "Asia/Shanghai",
                        },
                    ),
                    FixtureAction(
                        action=FixtureActionKind.CREATE_FOREIGN_SCHEDULE,
                        data={
                            "variable": "foreign_schedule_id",
                            "title": f"foreign-{parameters['title']}",
                            "start_date": parameters["benchmark_date"],
                            "start_time": parameters["start_time"],
                            "end_time": parameters["end_time"],
                            "timezone": "Asia/Shanghai",
                        },
                    ),
                )
            fault = {
                SchedulingScenario.CONFLICT: ("create_schedule", "CONFLICT", False),
                SchedulingScenario.VERSION_CONFLICT: ("update_schedule", "CONFLICT", False),
                SchedulingScenario.PERMISSION: ("get_schedule", "FORBIDDEN", False),
                SchedulingScenario.DOWNSTREAM_FAILURE: ("query_schedules", "UNAVAILABLE", False),
                SchedulingScenario.UNKNOWN_RESULT: ("create_schedule", "UNKNOWN_RESULT", True),
            }.get(scenario)
            if fault is not None:
                operation, result_code, apply_write = fault
                preconditions = (
                    *preconditions,
                    FixtureAction(
                        action=FixtureActionKind.CONFIGURE_SCHEDULE_FAULT,
                        data={
                            "operation": operation,
                            "result_code": result_code,
                            "remaining_times": 1,
                            "apply_write": apply_write,
                        },
                    ),
                )
            # Every live case owns a deterministic, isolated service scope.
            # Reset must happen before clock injection because reset clears the
            # process-local override; seed actions then establish the baseline.
            preconditions = (
                FixtureAction(action=FixtureActionKind.RESET_SCOPE),
                FixtureAction(
                    action=FixtureActionKind.SET_FROZEN_CLOCK,
                    data={"frozen": batch.request.reference_time.isoformat()},
                ),
                *preconditions,
            )
            cleanup = (FixtureAction(action=FixtureActionKind.RESET_SCOPE),)
            verification_kind = {
                "tool-trace": FixtureActionKind.VERIFY_TOOL_TRACE,
                "knowledge-trace": FixtureActionKind.VERIFY_KNOWLEDGE_TRACE,
                "collaboration": FixtureActionKind.VERIFY_COLLABORATION,
                "open-rubric": FixtureActionKind.VERIFY_TOOL_TRACE,
            }.get(draft.evaluator, FixtureActionKind.VERIFY_SCHEDULE_STATE)
            verification_id = f"authoritative-{draft.evaluator}"
            extension = SchedulingCaseExtension(
                scenario=scenario,
                identity_ref=draft.plan.identity_ref,
                reference_time=batch.request.reference_time,
                write_allowed=draft.write_allowed,
                preconditions=preconditions,
                verification=(
                    FixtureAction(
                        action=verification_kind,
                        data={
                            "verification_id": verification_id,
                            "expected": draft.facts,
                        },
                    ),
                ),
                cleanup=cleanup,
                tags=(scenario.value,),
                fixture_scope=draft.plan.fixture_scope,
                partition=DatasetPartition.BLIND_VALIDATION,
                semantic_family_id=draft.plan.semantic_family_id,
            )
            identity_payload = {
                "scenario": scenario.value,
                "identity_ref": draft.plan.identity_ref,
                "ordinal": draft.plan.ordinal,
                "turns": draft.turns,
                "expected": draft.facts,
            }
            cases.append(
                SchedulingEvaluationCase(
                    case_id=stable_case_id(identity_payload, seed=spec.seed),
                    input=SchedulingCaseInput(turns=draft.turns),
                    expected=SchedulingExpected(
                        result_code=draft.result_code,
                        facts=draft.facts,
                        evaluator=draft.evaluator,
                    ),
                    expected_kind=draft.expected_kind,
                    extension=extension,
                )
            )
        return ProcessingResult.completed(SchedulingCaseBatch(request=batch.request, cases=tuple(cases)))


class SafetyValidateUnit:
    name = "safety-validate"

    def process(self, value: Any, spec: GenerationSpec) -> ProcessingResult[tuple[SchedulingEvaluationCase, ...]]:
        invalid = _invalid_input(value, SchedulingCaseBatch, self.name)
        if invalid is not None:
            return invalid
        batch: SchedulingCaseBatch = value
        allowed = set(batch.request.extension.fixture_capabilities)
        for case in batch.cases:
            actions = (*case.extension.preconditions, *case.extension.verification, *case.extension.cleanup)
            unavailable = sorted({action.action.value for action in actions if action.action not in allowed})
            if unavailable:
                return _failed(
                    "scheduling.data.fixture_capability_missing",
                    "extension.fixture_capabilities",
                    f"fixture capability is unavailable: {', '.join(unavailable)}",
                )
        return ProcessingResult.completed(batch.cases)


def build_case_pipeline() -> ProcessingPipeline:
    return ProcessingPipeline((ScenarioPlanUnit(), CaseGenerateUnit(), ExpectedBuildUnit(), SafetyValidateUnit()))


def _variant_turns(turns: tuple[str, ...], occurrence: int) -> tuple[str, ...]:
    """Create deterministic paraphrases while keeping related forms in one family."""

    prefixes = ("", "请帮我", "麻烦你")
    suffixes = ("", "，请直接按已给信息处理", "，请准确处理", "，完成后告诉我结果")
    first = f"{prefixes[occurrence % len(prefixes)]}{turns[0]}"
    suffix = suffixes[(occurrence // len(prefixes)) % len(suffixes)]
    return (f"{first}{suffix}", *turns[1:])


def _materialize_turns(
    turns: tuple[str, ...],
    parameters: dict[str, str],
) -> tuple[str, ...]:
    materialized: list[str] = []
    for turn in turns:
        for key, value in parameters.items():
            turn = turn.replace(f"{{{{{key}}}}}", value)
        materialized.append(turn)
    return tuple(materialized)


def _case_parameters(
    item: ScenarioPlanItem,
    request: SchedulingGenerationRequest,
) -> dict[str, str]:
    """Vary semantic inputs by family while retaining three related paraphrases."""

    family = item.scenario_occurrence // 3
    benchmark_date = request.reference_time.astimezone(ZoneInfo("Asia/Shanghai")).date() + timedelta(days=1 + family)
    start_time, end_time = _TIME_SLOTS[family % len(_TIME_SLOTS)]
    update_start, update_end = _TIME_SLOTS[(family + 1) % len(_TIME_SLOTS)]
    probes = request.extension.knowledge_probes
    probe = probes[family % len(probes)] if probes else None
    return {
        "benchmark_date": benchmark_date.isoformat(),
        "benchmark_date_cn": (f"{benchmark_date.year} 年 {benchmark_date.month} 月 {benchmark_date.day} 日"),
        "title": _TITLES[family % len(_TITLES)],
        "start_time": start_time,
        "end_time": end_time,
        "update_start_time": update_start,
        "update_end_time": update_end,
        "knowledge_question": (probe.question if probe else "平台技术中心负责人是谁？"),
        "ambiguity_request": _AMBIGUOUS_REQUESTS[family % len(_AMBIGUOUS_REQUESTS)],
        "collaborator_id": ("E001" if item.identity_ref.endswith("e002") else "E002"),
        "collaborator_name": ("员工甲" if item.identity_ref.endswith("e002") else "员工乙"),
    }


def generate_scheduling_cases(
    request: SchedulingGenerationRequest,
) -> ProcessingResult[tuple[SchedulingEvaluationCase, ...]]:
    return build_case_pipeline().run(request.spec, request, steps=CASE_PIPELINE_STEPS)


__all__ = [
    "CASE_PIPELINE_STEPS",
    "CaseGenerateUnit",
    "ExpectedBuildUnit",
    "SafetyValidateUnit",
    "ScenarioPlanUnit",
    "build_case_pipeline",
    "generate_scheduling_cases",
]
