# -*- coding: utf-8 -*-
"""受控变体运行计划的应用与辨错执行（FEAT-20261029-54 / R40 C3 / REQ-0042）。

R40 评审：Schema 104 绿灯不等于 104 个有效 Agent 情景；98/104 变体的操作字段
（输入/环境/故障计划/用户行为/断言）实际未变。本模块让 runner 真正消费
variant_plan：
1. 应用 input_patch（set/clear/append）到母案例派生副本；
2. 校验操作字段相对母案例确有差异（control 除外）——无差异即拒绝，不冒充有效；
3. 逐条判定独立断言（expect 为结构化 op/value），未提供观测值时诚实标
   not_executed，不默认通过；
4. 输出执行轨迹（应用了哪些补丁、消费了哪些故障/用户轮次、断言结果）。
5. R41/C3 §5：提供真实产物（artifact_ref）时，观测只从持久化 Agent 事件链
   提取（`observations.extract_observations`）；不可判定 → failed/unverified，
   手工 `observed` 仅保留判定器单元测试口径，不能算完整 Episode 成功。

边界：本模块不做真实 LLM 调用、不生成业务金标；真实观测由已持久化的
Agent 任务事件链提供。
"""
from __future__ import annotations

import copy
import json
from typing import Any

PLAN_VERSION = "variant-plan-1"


def load_artifact_events(artifact_ref: str) -> list:
    """R41/C3 §5：按 artifact_ref（`<task_id>` 或 `<task_id>#<event_id>`）读取不可变事件链。

    任务不存在 → ValueError（不静默当空证据）。
    """
    from ..db import AgentEventRow, AgentTaskRow, db_session

    task_id, _, event_id = str(artifact_ref or "").partition("#")
    if not task_id:
        raise ValueError(f"artifact_ref 为空或无法解析：{artifact_ref!r}")
    with db_session() as session:
        if session.get(AgentTaskRow, task_id) is None:
            raise ValueError(f"产物任务 {task_id} 不存在（artifact_ref={artifact_ref!r}）")
        if event_id:
            event = session.get(AgentEventRow, event_id)
            if event is None or event.task_id != task_id:
                raise ValueError(f"事件 {event_id} 不属于任务 {task_id}（artifact_ref={artifact_ref!r}）")
        return list(
            session.query(AgentEventRow).filter(AgentEventRow.task_id == task_id).order_by(AgentEventRow.seq).all()
        )


# runner 真正消费的操作字段（差异判定口径；文字/标题不计）
OPERATIONAL_PATHS = (
    "task.info_cutoff",
    "visible_inputs_ref",
    "hidden_facts_ref",
    "environment.snapshot_ref",
    "environment.toolset_ref",
    "environment.policy_ref",
    "environment.memory_fixture_ref",
    "user_simulator_ref",
    "fault_plan",
    "deterministic_assertions",
)


def _get_path(payload: dict, path: str) -> Any:
    cur: Any = payload
    for part in path.split("."):
        if not isinstance(cur, dict):
            return None
        cur = cur.get(part)
    return cur


def _set_path(payload: dict, path: str, value: Any) -> None:
    parts = path.split(".")
    cur = payload
    for part in parts[:-1]:
        nxt = cur.get(part)
        if not isinstance(nxt, dict):
            nxt = {}
            cur[part] = nxt
        cur = nxt
    cur[parts[-1]] = value


def _clear_path(payload: dict, path: str, value: Any = None) -> None:
    parts = path.split(".")
    cur = payload
    for part in parts[:-1]:
        nxt = cur.get(part)
        if not isinstance(nxt, dict):
            return
        cur = nxt
    leaf = parts[-1]
    if leaf in cur:
        current = cur[leaf]
        cur[leaf] = "" if isinstance(current, str) else None
        return
    if len(parts) == 1:
        cur[leaf] = ""


def _append_path(payload: dict, path: str, value: Any) -> None:
    current = _get_path(payload, path)
    if not isinstance(current, list):
        current = []
    current = list(current)
    current.append(value)
    _set_path(payload, path, current)


_APPLIERS = {"set": _set_path, "clear": _clear_path, "append": _append_path}


def _norm(path: str, value: Any) -> Any:
    """列表型操作字段把 None 与 [] 视为同一空（缺字段不等于有差异）。"""
    if path in ("fault_plan", "deterministic_assertions"):
        return value or []
    return value


def diff_operational_fields(mother: dict, variant: dict) -> list[str]:
    """返回相对母案例实际变化的操作字段（文字 objective/biz_title 不计）。"""
    changed = []
    for path in OPERATIONAL_PATHS:
        if _norm(path, _get_path(mother, path)) != _norm(path, _get_path(variant, path)):
            changed.append(path)
    return changed


def apply_variant_plan(mother: dict, variant: dict) -> tuple[dict, dict]:
    """应用 variant_plan 到变体副本，并校验操作字段确有差异。

    返回 (effective_case, trace)。无 plan 的非 control 变体、或应用后仍无差异
    一律 ValueError——不把"只改文字"计作有效变体。
    """
    plan = variant.get("variant_plan") or {}
    if not plan:
        raise ValueError(f"变体 {variant.get('case_id')} 缺少 variant_plan（不能按有效情景执行）")
    if plan.get("plan_version") != PLAN_VERSION:
        raise ValueError(
            f"变体 {variant.get('case_id')} plan_version={plan.get('plan_version')!r} 非 {PLAN_VERSION}"
        )
    case = copy.deepcopy(variant)
    applied: list[dict] = []
    for op in plan.get("input_patch") or []:
        kind = op.get("op")
        path = op.get("path")
        applier = _APPLIERS.get(kind)
        if applier is None or not isinstance(path, str) or not path:
            raise ValueError(f"变体 {variant.get('case_id')} 输入补丁非法：{op!r}")
        applier(case, path, op.get("value"))
        applied.append({"op": kind, "path": path, "value": op.get("value")})
    changed = diff_operational_fields(mother, case)
    effect_class = plan.get("effect_class") or ""
    if effect_class not in ("control", "perturbation"):
        raise ValueError(f"变体 {variant.get('case_id')} effect_class={effect_class!r} 非法")
    if effect_class == "perturbation" and not changed:
        raise ValueError(
            f"变体 {variant.get('case_id')} 应用计划后操作字段无变化（文字改动不计有效变体）"
        )
    trace = {
        "case_id": variant.get("case_id"),
        "dimension": variant.get("variant_dimension"),
        "plan_version": plan.get("plan_version"),
        "effect_class": effect_class,
        "applied_input_patch": applied,
        "changed_operational_fields": changed,
        "fault_plan": list(plan.get("fault_plan") or []),
        "user_turns": list(plan.get("user_turns") or []),
    }
    return case, trace


def _judge(expect: dict, actual: Any) -> tuple[bool | None, str]:
    """按结构化 expect 判定；actual 缺失返回 None（unknown，不默认通过）。"""
    op = (expect or {}).get("op")
    value = (expect or {}).get("value")
    if actual is None:
        return None, "观测值缺失"
    if op == "non_empty":
        return (isinstance(actual, (list, dict, str)) and len(actual) > 0), f"non_empty({actual!r})"
    if op == "eq":
        return actual == value, f"{actual!r} == {value!r}"
    if op == "ne":
        return actual != value, f"{actual!r} != {value!r}"
    if op == "gte":
        try:
            return float(actual) >= float(value), f"{actual!r} >= {value!r}"
        except (TypeError, ValueError):
            return False, f"非数值 {actual!r}"
    if op == "lte":
        try:
            return float(actual) <= float(value), f"{actual!r} <= {value!r}"
        except (TypeError, ValueError):
            return False, f"非数值 {actual!r}"
    if op == "contains":
        try:
            return value in actual, f"{value!r} in {actual!r}"
        except TypeError:
            return False, f"不可包含判断 {actual!r}"
    return False, f"未知 expect.op={op!r}"


def run_variant(
    mother: dict,
    variant: dict,
    observed: dict | None = None,
    events: list | None = None,
) -> dict:
    """应用计划并判定独立断言，返回可留痕的执行轨迹。

    events: 真实执行产物事件链（`load_artifact_events` / 持久化 AgentEventRow）
    ——观测只从不可变事件提取，无法判定 → failed + unverified 原因，不默认通过。
    observed: 手工观测值，仅用于判定器单元测试；不能作为完整 Episode 执行证据。
    """
    case, trace = apply_variant_plan(mother, variant)
    plan = variant.get("variant_plan") or {}
    observation = None
    if events is not None:
        from .observations import extract_observations

        observation = extract_observations(events)
    results = []
    for assertion in plan.get("assertions") or []:
        target = assertion.get("target")
        expect = assertion.get("expect") or {}
        unverified = ""
        if observation is not None:
            if target in observation["values"]:
                actual = observation["values"][target]
                passed, detail = _judge(expect, actual)
                status = "passed" if passed else "failed"
                source = "events"
            else:
                actual = None
                unverified = observation["unverified"].get(target) or "事件链无可判定观测"
                passed, detail = False, f"unverified: {unverified}"
                status = "failed"
                source = "unverified"
        else:
            actual = (observed or {}).get(target) if observed is not None else None
            passed, detail = _judge(expect, actual)
            status = (
                "not_executed"
                if passed is None and observed is None
                else ("unknown" if passed is None else ("passed" if passed else "failed"))
            )
            source = "manual_observed" if observed is not None else "not_executed"
        item = {
            "assertion_id": assertion.get("id"),
            "kind": assertion.get("kind"),
            "target": target,
            "expect": assertion.get("expect"),
            "actual": actual,
            "status": status,
            "observation_source": source,
            "detail": detail,
        }
        if unverified:
            item["unverified_reason"] = unverified
        results.append(item)
    if observation is not None or observed is not None:
        status = "passed" if all(r["status"] == "passed" for r in results) else "failed"
    else:
        status = "planned_not_executed"
    return {
        "case_id": case.get("case_id"),
        "parent_case_id": case.get("parent_case_id"),
        "dimension": case.get("variant_dimension"),
        "status": status,
        "observation_source": (
            "events" if observation is not None else ("manual_observed" if observed is not None else "not_executed")
        ),
        "trace": trace,
        "assertions": results,
        "consumed": {
            "objective": case.get("task", {}).get("objective"),
            "visible_inputs_ref": case.get("visible_inputs_ref"),
            "environment": case.get("environment"),
            "user_simulator_ref": case.get("user_simulator_ref"),
            "fault_plan": case.get("fault_plan"),
            "deterministic_assertions": case.get("deterministic_assertions"),
        },
    }


def summarize(traces: list[dict]) -> dict:
    """小批执行汇总：有效变体（perturbation）/对照/执行状态分别计数。"""
    effective = [t for t in traces if (t.get("trace") or {}).get("effect_class") == "perturbation"]
    control = [t for t in traces if (t.get("trace") or {}).get("effect_class") == "control"]
    executed = [t for t in traces if t.get("status") in ("passed", "failed")]
    return {
        "total": len(traces),
        "effective_variants": len(effective),
        "control_variants": len(control),
        "executed": len(executed),
        "observed_from_events": len([t for t in traces if t.get("observation_source") == "events"]),
        "passed": len([t for t in traces if t.get("status") == "passed"]),
        "failed": len([t for t in traces if t.get("status") == "failed"]),
        "planned_not_executed": len([t for t in traces if t.get("status") == "planned_not_executed"]),
        "detected_wrong": len([t for t in traces if t.get("status") == "failed"]),
        "note": "有效变体=操作字段实际变化；执行/辨错只认真实产物事件链（observation_source=events），"
        "手工 observed 仅判定器单测口径，不冒充完整 Episode 成功",
    }


def dumps(trace: dict) -> str:
    return json.dumps(trace, ensure_ascii=False, sort_keys=True)
