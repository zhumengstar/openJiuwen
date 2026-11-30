"""编排循环：决策 → FEAT-003 执行入口 → 写回工作上下文 → 再决策（FEAT-004 / T003）。

语义（Orchestrator L1 §3.4/§6 + FEAT-004 spec VER-002~005）：

- 每轮从 FEAT-002 写回后的 Session 状态组装**深度只读**工作上下文，交决策引擎
  输出结构化 NextAction；非法输出显式拒绝并如实结束本轮，不静默落到默认路径；
- ``call_agent``/``launch_for_evaluation`` 经 FEAT-003 通信层执行
  （``dispatch_downstream`` / ``RunControlBridge``），反问走时点二正式入口，
  取消级联与代际复检沿用既有链路（本模块不新造写回路径）；评测派发携带
  按 FEAT-002 契约组装的 ``evaluation_task`` 结构化输入（DF-01 修复，
  ``assemble_evaluation_task``，只组装工作上下文中已确认材料，不伪造默认
  材料——材料缺失由 Evaluation 输入校验如实反问，经既有 clarify 链路转达）；
- Evaluation 三态结论从**报告内容**读取（Data Part 摘要或工作区
  ``summary.json``/``result.jsonl`` 引用）：达标立即结束（产物 + 报告引用）；
  FAILED 按归因类别重路由修正并重新评估（清单→Ingestion、数据→Data Factory、
  产物→Developer），每发起一次修正消耗一轮预算；INDETERMINATE / 未完成 Run
  不进入修正循环、绝不视为成功；报告缺失/不可解析同样不视为成功；
- 预算耗尽结束：如实返回未达标 + 当前最佳候选产物 + 报告引用，不再发起新修正，
  也不再咨询决策引擎（决策层无从再输出 call_agent 修正动作）；
- 归因缺失/不可分类：反问用户或如实结束，绝不随机选 Agent 重试；
- 未达标不伪装为技术失败或成功；下游业务/技术失败如实呈现。

预算覆盖入口（US-004 / VER-004）：``validate_budget_override`` 校验任务开始时
的用户覆盖值（负数/零/超上限显式拒绝），写回由 ``agent.py`` 的临界区入口完成。
"""

from __future__ import annotations

import asyncio
import csv
import hashlib
import json
import re
import uuid
import zipfile
from collections.abc import Callable, Iterable
from dataclasses import dataclass, field
from enum import Enum
from pathlib import Path, PurePosixPath
from typing import Any

from finance_builder_base.contracts import (
    ErrorDetail,
    ResourceKind,
    ResourceRef,
    sanitize_public_text,
)
from finance_builder_base.runtime import resolve_workspace_path
from openpyxl import load_workbook
from openpyxl.utils.exceptions import InvalidFileException

from deployment.runner import StopReason
from orchestrator.a2a.client import (
    DownstreamError,
    DownstreamEvent,
    DownstreamState,
)
from orchestrator.a2a.progress import ProgressEvent
from orchestrator.a2a.run_control import RunControlLaunchError
from orchestrator.decision.actions import (
    InvalidDecisionOutputError,
    NextActionKind,
)
from orchestrator.decision.attribution import (
    AttributionCategory,
    classify_attribution,
    reroute_target,
)
from orchestrator.decision.engine import DecisionEngine
from orchestrator.decision.rules import DecisionScriptExhaustedError
from orchestrator.session.context import FrozenAgentResultSummary, build_working_context
from orchestrator.session.state import (
    AGENT_ID_DATA_FACTORY,
    AGENT_ID_EVALUATION,
    AGENT_ID_INTENT_AGENT_DEVELOPER,
    AGENT_ID_INTENT_INGESTION,
    AgentResultSummary,
    EvaluationAttribution,
    PendingQuestion,
    SessionState,
)

#: Evaluation 报告摘要的工作区相对路径标记（与 evaluation_agent report 布局一致）。
_SUMMARY_JSON_SUFFIX = "summary.json"
_RESULT_JSONL_SUFFIX = "result.jsonl"
#: 报告文件读取的确定性截断边界（只取摘要内容，不装载大体量日志）。
_MAX_REPORT_CHARS = 20000
_MAX_SUMMARY_JSON_BYTES = 4 * 1024 * 1024
# 规则交接只读取已选 JSON 测试集的元数据。测试集通常远大于报告摘要截断边界，
# 因此不能复用 ``_read_workspace_text`` 后再解析被截断的 JSON。
_MAX_TESTSET_METADATA_BYTES = 32 * 1024 * 1024
_MAX_DIAGNOSTIC_ITEMS = 8
_MAX_DIAGNOSTIC_LABEL_CHARS = 80
_CORRECTION_AGENT_IDS = frozenset(
    {
        AGENT_ID_INTENT_INGESTION,
        AGENT_ID_DATA_FACTORY,
        AGENT_ID_INTENT_AGENT_DEVELOPER,
    }
)

# 专业 Agent 完成结果只在当前 turn 内供下一步决策使用。边界同时限制 Data Part
# 数量、活动 finding 数量、单段文本和序列化总长度，避免评审明细挤占完整 Prompt。
_MAX_TURN_AGENT_RESULTS = 3
_MAX_RESULT_DATA_PARTS = 2
_MAX_ACTIVE_FINDINGS = 8
_MAX_RESULT_TEXT_CHARS = 240
_MAX_RESULT_PAYLOAD_CHARS = 4000
_SENSITIVE_RESULT_KEY_PARTS = ("api_key", "password", "secret", "token", "credential")
# 仅匹配整串开头的绝对路径值；嵌入在文本中间的路径不做替换（摘要注入
# 场景的已知边界，配合下游公共脱敏共同收敛泄露面）。
_ABSOLUTE_PATH = re.compile(r"^(?:[A-Za-z]:[\\/]|/)")
_WORK_ID_IN_USER_TEXT = re.compile(
    r"(?<![A-Za-z0-9_])work_id\s*[:=]\s*([A-Za-z0-9][A-Za-z0-9._-]{0,127})",
    re.IGNORECASE,
)
_WORK_ID_IN_CATALOG_LOCATOR = re.compile(
    r"^requirements/intent-ingestion/"
    r"([A-Za-z0-9][A-Za-z0-9._-]{0,127})/[^/]+/intents\.(?:csv|xlsx)$",
    re.IGNORECASE,
)
_MAX_CATALOG_FILE_BYTES = 32 * 1024 * 1024
_MAX_CATALOG_ROWS = 20_000
_SINGLE_PROFESSIONAL_ACTION_SCOPE = (
    re.compile(
        r"(?:只|仅)执行(?:一个|1\s*个)(?:新的)?专业\s*Agent\s*动作",
        re.IGNORECASE,
    ),
    re.compile(
        r"(?:只|仅)调用\s*(?:Intent\s+Agent\s+Developer|Intent\s+Ingestion|"
        r"Data\s+Factory|Evaluation|[^，。；\n]{0,40}Agent)\s*(?:一|1)\s*次",
        re.IGNORECASE,
    ),
)
_VOLATILE_RESULT_FIELDS = {
    "checked_at",
    "completed_at",
    "created_at",
    "updated_at",
}


def _requests_single_professional_action(query: str) -> bool:
    """Return whether the latest turn explicitly limits execution to one Agent."""

    normalized = " ".join(str(query or "").split())
    return any(pattern.search(normalized) for pattern in _SINGLE_PROFESSIONAL_ACTION_SCOPE)


def _single_action_completion_reply(action: Any, event: DownstreamEvent) -> str:
    """Build an evidence-bearing terminal reply without another model decision."""

    result_text = event.text.strip() or "\n".join(event.handover.notes).strip()
    refs = [ref.locator for ref in event.handover.refs]
    lines = [
        f"本轮已按要求仅执行一次 {action.target_agent}，随后停止。",
        f"选择依据：{action.reason or '按当前轮明确范围执行。'}",
        f"执行状态：{event.state.value}。",
    ]
    if result_text:
        lines.append("执行结果：" + result_text[:2000])
    if refs:
        lines.append("新增或返回材料：" + "、".join(refs[:12]))
    return "\n".join(lines)


#: 评测材料的工作区约定前缀（Evaluation L1 §2.1：测试集经 Data Factory 转交、
#: 使用 ``testsets/`` 下相对路径；清单经 Intent Ingestion 转交、使用
#: ``requirements/`` 下相对路径；结果槽位引用的类型归属随槽位，URL 形态亦可——
#: 但用户裸 URL 不做类型猜测，不归入任一类别）。
_TESTSET_LOCATOR_PREFIX = "testsets/"
_CATALOG_LOCATOR_PREFIX = "requirements/"
_EVALUATION_LOCATOR_PREFIX = "evaluations/"
_LINEAGE_METADATA_FILENAMES = frozenset(
    {
        "catalog_alignment_report.json",
        "data_lineage_manifest.json",
        "pipeline_status.json",
        "wrong_route_diagnosis.json",
    }
)


def _is_evaluation_testset_ref(ref: ResourceRef) -> bool:
    """Keep only testset documents supported by the Evaluation loader."""
    locator = ref.locator.replace("\\", "/")
    name = PurePosixPath(locator).name.casefold()
    return name not in _LINEAGE_METADATA_FILENAMES and name.endswith((".json", ".jsonl", ".yaml", ".yml"))


def _without_volatile_result_fields(value: Any) -> Any:
    """Remove timestamps before comparing repeated downstream outcomes."""

    if isinstance(value, dict):
        return {
            str(key): _without_volatile_result_fields(item)
            for key, item in value.items()
            if str(key) not in _VOLATILE_RESULT_FIELDS
        }
    if isinstance(value, list):
        return [_without_volatile_result_fields(item) for item in value]
    return value


def _bounded_result_value(value: Any, *, depth: int = 0) -> Any:
    """把未知 Data Part 规整为小型、无敏感键且不含绝对路径的 JSON 值。"""
    if value is None or isinstance(value, (bool, int, float)):
        return value
    if isinstance(value, str):
        if _ABSOLUTE_PATH.match(value.strip()):
            return "<absolute-path-omitted>"
        return value[:_MAX_RESULT_TEXT_CHARS]
    if depth >= 3:
        return "<nested-value-omitted>"
    if isinstance(value, dict):
        compact: dict[str, Any] = {}
        for raw_key, item in list(value.items())[:12]:
            key = str(raw_key)
            folded = key.casefold()
            if any(marker in folded for marker in _SENSITIVE_RESULT_KEY_PARTS):
                continue
            compact[key] = _bounded_result_value(item, depth=depth + 1)
        return compact
    if isinstance(value, (list, tuple)):
        return [_bounded_result_value(item, depth=depth + 1) for item in value[:8]]
    return str(value)[:_MAX_RESULT_TEXT_CHARS]


def _compact_confusion_pairs(value: Any) -> list[dict[str, Any]]:
    """Keep only bounded, query-free evidence for the next workflow decision."""

    if not isinstance(value, list):
        return []
    compact: list[dict[str, Any]] = []
    for item in value:
        if not isinstance(item, dict):
            continue
        expected = str(item.get("expected_intent") or "").strip()
        predicted = str(item.get("predicted_intent") or "").strip()
        count = item.get("count")
        has_labels = bool(expected and predicted)
        has_positive_count = isinstance(count, int) and count >= 1
        if not (has_labels and has_positive_count):
            continue
        compact.append(
            {
                "expected_intent": expected[:_MAX_DIAGNOSTIC_LABEL_CHARS],
                "predicted_intent": predicted[:_MAX_DIAGNOSTIC_LABEL_CHARS],
                "count": count,
            }
        )
        if len(compact) >= _MAX_DIAGNOSTIC_ITEMS:
            break
    return compact


def _compact_agent_data_part(part: dict[str, Any]) -> dict[str, Any]:
    """优先保留 Ingestion 的活动 findings；其它结果使用通用有界规整。"""
    pipeline_result = part.get("pipeline_result")
    if isinstance(pipeline_result, dict) and pipeline_result.get("diagnosis_operation") == "diagnose_wrong_routes":
        diagnosis = pipeline_result.get("wrong_route_diagnosis")
        summary = diagnosis.get("summary") if isinstance(diagnosis, dict) else {}
        return {
            "pipeline_result": {
                "diagnosis_operation": "diagnose_wrong_routes",
                "result": pipeline_result.get("result"),
                "status": diagnosis.get("status") if isinstance(diagnosis, dict) else None,
                "issues": _bounded_result_value(diagnosis.get("issues", []) if isinstance(diagnosis, dict) else []),
                "summary": _bounded_result_value(summary),
                "confusion_pairs": _compact_confusion_pairs(
                    diagnosis.get("confusion_pairs", []) if isinstance(diagnosis, dict) else []
                ),
                "report_ref": "testsets/wrong_route_diagnosis.json",
            }
        }
    result = part.get("result")
    feedback = result.get("feedback") if isinstance(result, dict) else None
    items = feedback.get("items") if isinstance(feedback, dict) else None
    compact_decisions = _compact_current_decisions(result)
    if not isinstance(items, list):
        if compact_decisions is not None:
            compact: dict[str, Any] = {}
            for key in ("ok", "operation", "work_id", "status", "error"):
                if key in part:
                    compact[key] = _bounded_result_value(part[key])
            compact["result"] = {"decisions": compact_decisions}
            return compact
        bounded = _bounded_result_value(part)
        return bounded if isinstance(bounded, dict) else {"value": bounded}

    decided_ids: set[str] = set()
    for item in compact_decisions or ():
        decision = str(item.get("decision") or "").casefold()
        if decision in {"confirm", "reject"}:
            decided_ids.add(str(item.get("finding_id") or ""))
    active: list[dict[str, Any]] = []
    active_statuses = {"conflict", "needs_review", "failed", "error"}
    for item in items:
        if not isinstance(item, dict):
            continue
        status = str(item.get("status") or "").casefold()
        finding_id = str(item.get("finding_id") or "")
        if status in active_statuses and finding_id not in decided_ids:
            active.append(item)
    is_targeted_review = part.get("operation") == "review_current" and isinstance(result.get("target_reviews"), list)
    compact: dict[str, Any] = {}
    for key in ("ok", "operation", "work_id", "status", "error"):
        if key in part:
            compact[key] = _bounded_result_value(part[key])
    result_summary: dict[str, Any] = {}
    target_reviews = result.get("target_reviews")
    if isinstance(target_reviews, list):
        result_summary["target_reviews"] = _bounded_result_value(target_reviews)
    feedback_items: list[Any] = []
    visible_items = [] if is_targeted_review else active[:_MAX_ACTIVE_FINDINGS]
    for item in visible_items:
        compact_item: dict[str, Any] = {}
        for key in (
            "finding_id",
            "finding_kind",
            "status",
            "affected_intents",
            "reason",
            "suggestion",
            "user_action_required",
        ):
            if key in item:
                compact_item[key] = item[key]
        feedback_items.append(_bounded_result_value(compact_item))
    result_summary["feedback"] = {
        "total_count": len(items),
        "active_count": len(active),
        "items": feedback_items,
    }
    if is_targeted_review:
        result_summary["feedback"]["omitted_unrelated_active_count"] = len(active)
    acceptance = result.get("acceptance")
    if is_targeted_review:
        result_summary["acceptance_conclusion"] = _bounded_result_value(result.get("acceptance_conclusion"))
    elif isinstance(acceptance, dict):
        result_summary["acceptance"] = _bounded_result_value(acceptance)
    if compact_decisions is not None:
        result_summary["decisions"] = compact_decisions
    compact["result"] = result_summary
    return compact


def _compact_current_decisions(result: Any) -> list[dict[str, Any]] | None:
    """Keep bounded decision evidence and discard known stale task versions."""

    if not isinstance(result, dict):
        return None
    decisions = result.get("decisions")
    if not isinstance(decisions, list):
        return None
    task = result.get("task")
    input_version = task.get("current_input_version") if isinstance(task, dict) else None
    baseline = task.get("current_baseline") if isinstance(task, dict) else None
    current: list[dict[str, Any]] = []
    for item in decisions:
        if not isinstance(item, dict):
            continue
        is_current_snapshot = (
            input_version is None
            or baseline is None
            or (item.get("input_version") == input_version and item.get("baseline") == baseline)
        )
        if is_current_snapshot:
            current.append(item)

    compact_current: list[dict[str, Any]] = []
    for item in current[-8:]:
        compact_item: dict[str, Any] = {}
        for key in (
            "finding_id",
            "decision",
            "note",
            "input_version",
            "baseline",
        ):
            if key in item:
                compact_item[key] = item[key]
        compact_current.append(_bounded_result_value(compact_item))
    return compact_current


def _agent_result_payload_json(data_parts: list[dict[str, Any]]) -> str:
    """生成可安全注入 Prompt 的确定性 JSON；极端结果退化为截断文本。"""
    payload: list[dict[str, Any]] = []
    for part in data_parts[:_MAX_RESULT_DATA_PARTS]:
        if isinstance(part, dict):
            payload.append(_compact_agent_data_part(part))
    rendered = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    if len(rendered) <= _MAX_RESULT_PAYLOAD_CHARS:
        return rendered
    # 退化形态按**转义后**长度收敛：内部引号转义会膨胀（评审回归发现
    # 原实现可超上限约 24 字符、引号密集时最坏近翻倍）。逐级收缩内嵌
    # 片段；512 档即使全部转义为六字符形态也有硬保证。
    for limit in (
        _MAX_RESULT_PAYLOAD_CHARS - 64,
        (_MAX_RESULT_PAYLOAD_CHARS - 64) // 2,
        512,
    ):
        degraded = json.dumps(
            {"truncated_json": rendered[:limit]},
            ensure_ascii=False,
            separators=(",", ":"),
        )
        if len(degraded) <= _MAX_RESULT_PAYLOAD_CHARS:
            return degraded
    return degraded


def _latest_diagnosis_allows_automatic_data_mutation(
    results: Iterable[FrozenAgentResultSummary],
) -> bool | None:
    """Return the newest explicit wrong-route mutation decision, if any."""

    for result in reversed(tuple(results)):
        if result.agent_id != AGENT_ID_DATA_FACTORY:
            continue
        try:
            payload = json.loads(result.payload_json)
        except (TypeError, ValueError):
            return None
        if not isinstance(payload, list):
            return None
        for part in payload:
            pipeline_result = part.get("pipeline_result") if isinstance(part, dict) else None
            if (
                not isinstance(pipeline_result, dict)
                or pipeline_result.get("diagnosis_operation") != "diagnose_wrong_routes"
            ):
                continue
            summary = pipeline_result.get("summary")
            if not isinstance(summary, dict):
                return None
            value = summary.get("automatic_data_mutation_allowed")
            return value if isinstance(value, bool) else None
    return None


def _latest_complete_active_ingestion_finding_ids(
    results: Iterable[FrozenAgentResultSummary],
) -> set[str] | None:
    """Return the latest complete active-Finding set, or ``None`` if unknown.

    Professional-result summaries cap active items.  Filtering is therefore
    safe only when ``active_count`` proves that the visible list is complete;
    otherwise the execution layer preserves the existing compatible behavior.
    """

    for summary in reversed(tuple(results)):
        if summary.agent_id != AGENT_ID_INTENT_INGESTION:
            continue
        try:
            payload = json.loads(summary.payload_json)
        except (TypeError, ValueError):
            return None
        if not isinstance(payload, list):
            return None
        for part in payload:
            if not isinstance(part, dict):
                continue
            result = part.get("result")
            feedback = result.get("feedback") if isinstance(result, dict) else None
            if not isinstance(feedback, dict):
                continue
            items = feedback.get("items")
            active_count = feedback.get("active_count")
            has_valid_items = isinstance(items, list)
            has_valid_active_count = isinstance(active_count, int) and not isinstance(active_count, bool)
            matches_item_count = has_valid_items and active_count == len(items)
            if not (has_valid_active_count and matches_item_count):
                return None
            ids = {
                str(item.get("finding_id") or "")
                for item in items
                if isinstance(item, dict) and str(item.get("finding_id") or "")
            }
            return ids if len(ids) == active_count else None
        return None
    return None


def _latest_ingestion_work_id(
    results: Iterable[FrozenAgentResultSummary],
) -> str | None:
    """Read the latest bounded Ingestion work identity, if present."""

    for summary in reversed(tuple(results)):
        if summary.agent_id != AGENT_ID_INTENT_INGESTION:
            continue
        try:
            payload = json.loads(summary.payload_json)
        except (TypeError, ValueError):
            return None
        if not isinstance(payload, list):
            return None
        work_ids = {
            str(part.get("work_id") or "")
            for part in payload
            if isinstance(part, dict) and str(part.get("work_id") or "")
        }
        return next(iter(work_ids)) if len(work_ids) == 1 else None
    return None


def _work_id_from_user_query(query: str) -> str | None:
    """Accept one explicit work_id from the current user turn, never guess."""

    work_ids = set(_WORK_ID_IN_USER_TEXT.findall(query or ""))
    return next(iter(work_ids)) if len(work_ids) == 1 else None


def _work_id_from_catalog_locator(locator: str) -> str | None:
    """Read the trusted Ingestion task identity from its standard catalog path."""

    match = _WORK_ID_IN_CATALOG_LOCATOR.fullmatch(locator.replace("\\", "/"))
    return match.group(1) if match is not None else None


def _catalog_intent_names(workspace_root: Path, locator: str) -> frozenset[str] | None:
    """Read bounded Intent identities from the current formal CSV/XLSX catalog.

    ``None`` means the catalog identity cannot be verified. The dispatch gate
    treats that state as fail-closed instead of forwarding model-generated
    review targets to Ingestion unchecked.
    """

    try:
        path = resolve_workspace_path(workspace_root, locator, required_type="file", must_exist=True)
        if path.stat().st_size > _MAX_CATALOG_FILE_BYTES:
            return None
        suffix = path.suffix.casefold()
        if suffix == ".csv":
            with path.open("r", encoding="utf-8-sig", newline="") as handle:
                reader = csv.DictReader(handle)
                if not reader.fieldnames or "intent_name" not in reader.fieldnames:
                    return None
                names: set[str] = set()
                for index, row in enumerate(reader, start=1):
                    if index > _MAX_CATALOG_ROWS:
                        return None
                    name = str(row.get("intent_name") or "").strip()
                    if name:
                        names.add(name)
                return frozenset(names) if names else None
        if suffix != ".xlsx":
            return None
        workbook = load_workbook(path, read_only=True, data_only=True)
    except (OSError, ValueError, csv.Error, zipfile.BadZipFile, InvalidFileException):
        return None

    try:
        populated: list[frozenset[str]] = []
        for worksheet in workbook.worksheets:
            rows = worksheet.iter_rows(values_only=True)
            header = next(rows, None)
            if header is None:
                continue
            normalized_header = [str(value or "").strip() for value in header]
            if "intent_name" not in normalized_header:
                continue
            position = normalized_header.index("intent_name")
            names: set[str] = set()
            for index, row in enumerate(rows, start=1):
                if index > _MAX_CATALOG_ROWS:
                    return None
                value = row[position] if position < len(row) else None
                name = str(value or "").strip()
                if name:
                    names.add(name)
            if names:
                populated.append(frozenset(names))
        return populated[0] if len(populated) == 1 else None
    finally:
        workbook.close()


def _catalog_alignment_status(
    results: Iterable[FrozenAgentResultSummary],
    *,
    expected_catalog_sha256: str = "",
) -> str:
    """Return the latest deterministic Data Factory alignment status."""

    def _find(value: Any) -> str:
        if isinstance(value, dict):
            alignment = value.get("catalog_alignment")
            if isinstance(alignment, dict):
                status = str(alignment.get("status") or "").casefold()
                if status in {"aligned", "affected", "unknown"}:
                    if expected_catalog_sha256:
                        current = alignment.get("current_catalog")
                        if not isinstance(current, dict):
                            # Bounded professional-result summaries may omit
                            # nested identity evidence. Let the caller inspect
                            # the complete persisted report instead of turning
                            # an omitted value into an authoritative mismatch.
                            return ""
                        reported_sha = str(current.get("sha256") or "").casefold()
                        if reported_sha != expected_catalog_sha256.casefold():
                            return "unknown"
                    return status
            for nested in value.values():
                found = _find(nested)
                if found:
                    return found
        elif isinstance(value, list):
            for nested in value:
                found = _find(nested)
                if found:
                    return found
        return ""

    for result in reversed(list(results)):
        if result.agent_id != AGENT_ID_DATA_FACTORY:
            continue
        try:
            payload = json.loads(result.payload_json)
        except (TypeError, json.JSONDecodeError):
            continue
        status = _find(payload)
        if status:
            return status
    return ""


def _current_catalog_identity(
    state: SessionState | None,
    *,
    workspace_root: Path,
    preferred_material_refs: Any = (),
) -> tuple[str, str]:
    """Resolve the same highest-priority catalog used for build/evaluation."""

    if state is None:
        return "", ""
    refs = _dedupe_refs(
        [
            *_user_materials_by_prefix(preferred_material_refs, _CATALOG_LOCATOR_PREFIX),
            *_user_materials_by_prefix(
                state.agent_result_refs.intent_ingestion,
                _CATALOG_LOCATOR_PREFIX,
            ),
            *_user_materials_by_prefix(state.material_refs, _CATALOG_LOCATOR_PREFIX),
        ]
    )
    if not refs:
        return "", ""
    current = refs[0]
    if current.kind is not ResourceKind.WORKSPACE_PATH:
        return current.locator, ""
    try:
        path = resolve_workspace_path(workspace_root, current.locator)
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
    except (OSError, ValueError):
        return current.locator, ""
    return current.locator, digest


def _lineage_material_refs(
    state: SessionState | None,
    material_refs: Any,
    *,
    workspace_root: Path,
    preferred_material_refs: Any = (),
) -> list[ResourceRef]:
    """Keep only the current catalog when dispatching a lineage operation.

    Historical catalogs remain useful Session evidence, but Data Factory accepts
    exactly one catalog in a lineage request. If multiple known catalog versions
    are forwarded, every non-selected version is classified as a data asset and
    causes a false ``asset_not_recorded`` result. Preserve all non-catalog control
    and data references in their original order. When a trusted lineage manifest
    is selected, deterministically complete its declared assets from trusted
    Session references instead of relying on the decision model to repeat them.
    """

    # Evaluation and diagnostic reports are context for the decision engine,
    # not labeled Data Factory assets. Forwarding them makes the strict lineage
    # contract reject a valid manifest with ``asset_not_recorded``.
    refs: list[ResourceRef] = []
    for ref in _dedupe_refs(material_refs or ()):
        is_evaluation_report = ref.kind is ResourceKind.WORKSPACE_PATH and ref.locator.startswith("reports/")
        if not is_evaluation_report:
            refs.append(ref)
    if state is None:
        return refs
    current_locator, _digest = _current_catalog_identity(
        state,
        workspace_root=workspace_root,
        preferred_material_refs=preferred_material_refs,
    )
    if not current_locator:
        return refs
    current_name = PurePosixPath(current_locator).name
    known_catalogs: set[str] = set()
    catalog_sources = (
        *state.agent_result_refs.intent_ingestion,
        *state.material_refs,
        *preferred_material_refs,
    )
    for ref in catalog_sources:
        is_current_catalog_name = PurePosixPath(ref.locator).name == current_name
        is_workspace_catalog = ref.kind is ResourceKind.WORKSPACE_PATH and ref.locator.startswith(
            _CATALOG_LOCATOR_PREFIX
        )
        if is_workspace_catalog and is_current_catalog_name:
            known_catalogs.add(ref.locator)
    normalized: list[ResourceRef] = []
    for ref in refs:
        is_historical_catalog = ref.locator in known_catalogs and ref.locator != current_locator
        if not is_historical_catalog:
            normalized.append(ref)
    if not any(ref.locator == current_locator for ref in normalized):
        normalized.insert(
            0,
            ResourceRef(
                kind=ResourceKind.WORKSPACE_PATH,
                locator=current_locator,
            ),
        )
    return _expand_trusted_lineage_manifest_assets(
        state,
        normalized,
        workspace_root=workspace_root,
        preferred_material_refs=preferred_material_refs,
    )


def _expand_trusted_lineage_manifest_assets(
    state: SessionState,
    refs: list[ResourceRef],
    *,
    workspace_root: Path,
    preferred_material_refs: Any = (),
) -> list[ResourceRef]:
    """Append assets declared by a selected, trusted lineage manifest.

    Manifest content is descriptive evidence, not authority. A declared locator
    is appended only when the same workspace reference is already trusted through
    the current user input, persisted user materials, or Data Factory results.
    Invalid/missing files leave the request incomplete so Data Factory can return
    its existing explicit ``unknown`` result.
    """

    trusted_refs = _dedupe_refs(
        [
            *preferred_material_refs,
            *reversed(state.material_refs),
            *_latest_first(state.agent_result_refs.data_factory),
        ]
    )
    trusted_by_locator: dict[str, ResourceRef] = {}
    for ref in trusted_refs:
        if ref.kind is ResourceKind.WORKSPACE_PATH:
            trusted_by_locator.setdefault(ref.locator.replace("\\", "/"), ref)
    selected_manifest: ResourceRef | None = None
    for ref in refs:
        normalized_locator = ref.locator.replace("\\", "/")
        is_manifest = (
            ref.kind is ResourceKind.WORKSPACE_PATH
            and PurePosixPath(normalized_locator).name == "data_lineage_manifest.json"
        )
        if is_manifest and normalized_locator in trusted_by_locator:
            selected_manifest = ref
            break
    if selected_manifest is None:
        return refs

    try:
        manifest_path = resolve_workspace_path(
            workspace_root,
            selected_manifest.locator,
            required_type="file",
        )
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return refs
    assets = (
        manifest.get("assets")
        if isinstance(manifest, dict) and manifest.get("kind") == "data_factory_lineage"
        else None
    )
    if not isinstance(assets, list):
        return refs

    expanded = list(refs)
    included: set[tuple[str, str]] = set()
    for ref in expanded:
        included.add((ref.kind.value, ref.locator.replace("\\", "/")))
    for item in assets:
        if not isinstance(item, dict):
            continue
        locator = str(item.get("locator") or "").replace("\\", "/")
        trusted_ref = trusted_by_locator.get(locator)
        if trusted_ref is None:
            continue
        try:
            resolve_workspace_path(
                workspace_root,
                trusted_ref.locator,
                required_type="file",
            )
        except (OSError, ValueError):
            continue
        key = (trusted_ref.kind.value, locator)
        if key not in included:
            expanded.append(trusted_ref)
            included.add(key)
    return expanded


def _wrong_route_diagnosis_material_refs(
    state: SessionState | None,
    *,
    workspace_root: Path,
    preferred_material_refs: Any = (),
) -> list[ResourceRef]:
    """Select one trusted material for every diagnosis role.

    Decision output refs are intentionally not accepted here.  Every selected
    locator must already be a current-turn user material or a persisted
    professional-Agent result.  Latest results win, preventing historical
    repaired assets or Evaluation runs from making the Data Factory input
    ambiguous.
    """

    if state is None:
        return []
    current_catalog, _digest = _current_catalog_identity(
        state,
        workspace_root=workspace_root,
        preferred_material_refs=preferred_material_refs,
    )
    preferred = _dedupe_refs(preferred_material_refs or ())
    if len(preferred) >= 4:
        selected = list(preferred)
        if current_catalog and all(ref.locator != current_catalog for ref in selected):
            selected.insert(
                0,
                ResourceRef(
                    kind=ResourceKind.WORKSPACE_PATH,
                    locator=current_catalog,
                ),
            )
        return _dedupe_refs(selected)
    evaluation = _dedupe_refs(
        [
            *preferred,
            *_latest_first(state.agent_result_refs.evaluation),
            *_user_materials_by_prefix(state.material_refs, _EVALUATION_LOCATOR_PREFIX),
        ]
    )
    data = _dedupe_refs(
        [
            *preferred,
            *_latest_first(state.agent_result_refs.data_factory),
            *_user_materials_by_prefix(state.material_refs, _TESTSET_LOCATOR_PREFIX),
        ]
    )

    def _first(predicate: Callable[[ResourceRef], bool], refs: Any) -> ResourceRef | None:
        return next((ref for ref in refs if predicate(ref)), None)

    evaluation_result = _first(
        lambda ref: ref.kind is ResourceKind.WORKSPACE_PATH and ref.locator.endswith("result.jsonl"),
        evaluation,
    )
    knowledge = _first(
        lambda ref: (
            ref.kind is ResourceKind.WORKSPACE_PATH
            and ref.locator.casefold().endswith(".jsonl")
            and "knowledge" in ref.locator.casefold()
        ),
        data,
    )
    testset = _first(
        lambda ref: (
            ref.kind is ResourceKind.WORKSPACE_PATH
            and ref.locator.casefold().endswith(".json")
            and PurePosixPath(ref.locator).name not in _LINEAGE_METADATA_FILENAMES
            and not ref.locator.endswith("wrong_route_diagnosis.json")
        ),
        data,
    )
    selected: list[ResourceRef] = []
    if current_catalog:
        selected.append(ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=current_catalog))
    for ref in (evaluation_result, testset, knowledge):
        if ref is not None:
            selected.append(ref)
    return _dedupe_refs(selected)


def _developer_dispatch_inputs(
    state: SessionState | None,
    material_refs: Any,
    goal: str,
    *,
    workspace_root: Path,
    preferred_material_refs: Any = (),
) -> tuple[list[ResourceRef], str]:
    """Bind Developer inputs to the current catalog and best candidate."""
    refs = _dedupe_refs(material_refs or ())
    if state is None:
        return refs, goal
    normalized_goal = str(goal or "")
    best_candidate = state.best_candidate_artifact
    has_candidate = best_candidate is not None
    is_workspace_candidate = has_candidate and best_candidate.kind is ResourceKind.WORKSPACE_PATH
    has_agent_locator = has_candidate and best_candidate.locator.startswith("agents/")
    if all((has_candidate, is_workspace_candidate, has_agent_locator)):
        known_candidates: set[str] = set()
        candidate_sources = (
            *state.material_refs,
            *state.artifact_refs,
            *state.agent_result_refs.intent_agent_developer,
            *preferred_material_refs,
            *refs,
        )
        for ref in candidate_sources:
            is_candidate = ref.kind is ResourceKind.WORKSPACE_PATH and ref.locator.startswith("agents/")
            if is_candidate:
                known_candidates.add(ref.locator)
        normalized_refs = []
        for ref in refs:
            if ref.locator not in known_candidates:
                normalized_refs.append(ref)
        normalized_refs.insert(0, best_candidate)
        refs = _dedupe_refs(normalized_refs)
        for locator in sorted(known_candidates, key=len, reverse=True):
            normalized_goal = normalized_goal.replace(locator, best_candidate.locator)
        normalized_goal = (
            normalized_goal.rstrip()
            + "\n当前最佳候选绑定：后续修正只能基于 "
            + f"@workspace:{best_candidate.locator}；不得回退到历史产物。"
        )
    current_locator, _digest = _current_catalog_identity(
        state,
        workspace_root=workspace_root,
        preferred_material_refs=preferred_material_refs,
    )
    if not current_locator:
        return refs, normalized_goal
    known_catalogs: set[str] = set()
    catalog_sources = (
        *state.agent_result_refs.intent_ingestion,
        *state.material_refs,
        *preferred_material_refs,
        *refs,
    )
    for ref in catalog_sources:
        is_workspace_catalog = ref.kind is ResourceKind.WORKSPACE_PATH and ref.locator.startswith(
            _CATALOG_LOCATOR_PREFIX
        )
        if is_workspace_catalog:
            known_catalogs.add(ref.locator)
    normalized_refs = []
    for ref in refs:
        if ref.locator not in known_catalogs:
            normalized_refs.append(ref)
    normalized_refs.insert(
        0,
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=current_locator),
    )
    for locator in sorted(known_catalogs, key=len, reverse=True):
        normalized_goal = normalized_goal.replace(locator, current_locator)
    normalized_goal = (
        normalized_goal.rstrip()
        + "\n权威目录绑定：本次构建只能使用 "
        + f"@workspace:{current_locator}；不得回退到会话历史目录。"
    )
    return _dedupe_refs(normalized_refs), normalized_goal


def _effective_catalog_alignment_status(
    results: Iterable[FrozenAgentResultSummary],
    *,
    state: SessionState | None,
    workspace_root: Path,
    preferred_material_refs: Any = (),
) -> str:
    """Read the current-turn result, then the latest persisted report."""

    catalog_locator, catalog_sha256 = _current_catalog_identity(
        state,
        workspace_root=workspace_root,
        preferred_material_refs=preferred_material_refs,
    )
    if not catalog_sha256:
        return "unknown"
    status = _catalog_alignment_status(results, expected_catalog_sha256=catalog_sha256)
    if status:
        return status
    refs = state.agent_result_refs.data_factory
    report_locators: list[str] = []
    for ref in _latest_first(refs):
        if ref.locator.endswith("catalog_alignment_report.json"):
            report_locators.append(ref.locator)
    report_locators.append("testsets/catalog_alignment_report.json")
    for locator in dict.fromkeys(report_locators):
        text = _read_workspace_text(workspace_root, locator)
        if text is None:
            continue
        try:
            report = json.loads(text)
        except (TypeError, json.JSONDecodeError):
            continue
        candidate = str(report.get("status") or "").casefold() if isinstance(report, dict) else ""
        if candidate in {"aligned", "affected", "unknown"}:
            current = report.get("current_catalog")
            reported_locator = str(current.get("locator") or "") if isinstance(current, dict) else ""
            reported_sha = str(current.get("sha256") or "").casefold() if isinstance(current, dict) else ""
            if reported_locator != catalog_locator or reported_sha != catalog_sha256:
                return "unknown"
            return candidate
    return "unknown"


class EvaluationVerdictConclusion(str, Enum):
    """Evaluation 三态结论（与 base EvaluationConclusion 对齐，只取三态）。"""

    PASSED = "passed"
    FAILED = "failed"
    INDETERMINATE = "indeterminate"


@dataclass
class EvaluationVerdict:
    """从 Evaluation 报告内容解析出的结论（三态 + 完成度 + 摘要 + 报告引用）。"""

    conclusion: EvaluationVerdictConclusion
    completed: bool
    note: str = ""
    summary_text: str = ""
    report_locator: str = ""
    report_ref: ResourceRef | None = None
    diagnostic_summary: str = ""
    diagnostic_categories: tuple[str, ...] = ()


@dataclass
class LoopOutcome:
    """编排循环的本轮终局：结束 / 等待输入 / 取消，及如实结论。"""

    kind: str  # "finished" | "waiting" | "cancelled"
    reply: str
    passed: bool | None = None
    error_code: str = ""
    decisions: list[dict[str, str]] = field(default_factory=list)


class BudgetOverrideError(ValueError):
    """非法预算覆盖（负数/零/超上限/非任务开始时）：显式拒绝。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail

    @property
    def code(self) -> str:
        return self.detail.code


def validate_budget_override(value: Any, *, max_override: int) -> int:
    """校验用户预算覆盖值：正整数且不超过部署上限，否则显式拒绝。"""
    if isinstance(value, bool) or not isinstance(value, int):
        raise BudgetOverrideError(
            ErrorDetail(
                code="orchestrator.budget_override_invalid",
                message="correction budget override must be a positive integer",
                field="correction_budget_override",
            )
        )
    if value <= 0 or value > max_override:
        raise BudgetOverrideError(
            ErrorDetail(
                code="orchestrator.budget_override_invalid",
                message="correction budget override is zero, negative or above the deployment cap",
                field="correction_budget_override",
            )
        )
    return value


# ---------------------------------------------------------- 评估报告读取


def _verdict_from_mapping(payload: dict[str, Any], *, report_ref: ResourceRef | None) -> EvaluationVerdict | None:
    """从报告摘要映射解析三态结论；结论非法/缺失返回 None（不视为成功）。"""
    raw = payload.get("conclusion")
    try:
        conclusion = EvaluationVerdictConclusion(str(raw).lower())
    except ValueError:
        return None
    completed = bool(payload.get("completed", True))
    note = str(payload.get("completion_note") or payload.get("note") or "")[:500]
    summary_text = str(payload.get("attribution") or payload.get("summary") or "")
    diagnostic_summary, diagnostic_categories = _structured_badcase_evidence(payload)
    return EvaluationVerdict(
        conclusion=conclusion,
        completed=completed,
        note=note,
        summary_text=summary_text[:2000],
        report_locator=report_ref.locator if report_ref is not None else "",
        report_ref=report_ref,
        diagnostic_summary=diagnostic_summary,
        diagnostic_categories=diagnostic_categories,
    )


def _diagnostic_label(value: Any) -> str:
    """Return one bounded public label from an Evaluation aggregate."""

    text = sanitize_public_text(str(value or "").replace("\r", " ").replace("\n", " "))
    return text[:_MAX_DIAGNOSTIC_LABEL_CHARS]


def _structured_badcase_evidence(payload: dict[str, Any]) -> tuple[str, tuple[str, ...]]:
    """Summarize category-level facts without treating them as root-cause attribution."""

    analysis = payload.get("badcase_analysis")
    testsets = analysis.get("testsets") if isinstance(analysis, dict) else None
    if not isinstance(testsets, list):
        return "", ()

    distribution = {
        "no_match": 0,
        "wrong_route": 0,
        "business_error": 0,
        "technical_failure": 0,
    }
    pairs: list[tuple[int, str, str]] = []
    intents: list[tuple[int, float, str]] = []
    for testset in testsets[:_MAX_DIAGNOSTIC_ITEMS]:
        if not isinstance(testset, dict):
            continue
        raw_distribution = testset.get("error_distribution")
        if isinstance(raw_distribution, dict):
            for key in distribution:
                value = raw_distribution.get(key)
                is_integer = isinstance(value, int)
                is_boolean = isinstance(value, bool)
                is_non_negative = is_integer and value >= 0
                if all((is_integer, not is_boolean, is_non_negative)):
                    distribution[key] += value
        raw_pairs = testset.get("confusion_pairs")
        if isinstance(raw_pairs, list):
            for pair in raw_pairs[: _MAX_DIAGNOSTIC_ITEMS * 2]:
                if not isinstance(pair, dict):
                    continue
                count = pair.get("count")
                expected = _diagnostic_label(pair.get("expected_intent"))
                predicted = _diagnostic_label(pair.get("predicted_intent"))
                has_valid_count = isinstance(count, int) and not isinstance(count, bool) and count > 0
                has_labels = bool(expected and predicted)
                if has_valid_count and has_labels:
                    pairs.append((count, expected, predicted))
        raw_intents = testset.get("intents")
        if isinstance(raw_intents, list):
            for intent in raw_intents:
                if not isinstance(intent, dict):
                    continue
                errors = intent.get("error_count")
                label = _diagnostic_label(intent.get("intent"))
                raw_f1 = intent.get("f1")
                f1 = float(raw_f1) if isinstance(raw_f1, (int, float)) else -1.0
                has_errors = isinstance(errors, int) and not isinstance(errors, bool) and errors > 0
                if has_errors and label:
                    intents.append((errors, f1, label))

    category_names: list[str] = []
    for key, count in distribution.items():
        if count > 0:
            category_names.append(key)
    categories = tuple(category_names)
    if not categories:
        return "", ()
    pair_entries: list[str] = []
    ordered_pairs = sorted(pairs, key=lambda item: (-item[0], item[1], item[2]))
    for count, expected, predicted in ordered_pairs[:_MAX_DIAGNOSTIC_ITEMS]:
        pair_entries.append(f"{expected}→{predicted}({count})")
    pair_text = "、".join(pair_entries)
    intent_entries: list[str] = []
    ordered_intents = sorted(intents, key=lambda item: (-item[0], item[1], item[2]))
    for errors, f1, label in ordered_intents[:_MAX_DIAGNOSTIC_ITEMS]:
        if f1 >= 0:
            intent_entries.append(f"{label}(错误{errors},F1={f1:.4f})")
        else:
            intent_entries.append(f"{label}(错误{errors},F1不可计算)")
    intent_text = "、".join(intent_entries)
    distribution_entries: list[str] = []
    for key, count in distribution.items():
        distribution_entries.append(f"{key}={count}")
    distribution_text = "，".join(distribution_entries)
    sections = [f"类别级观察事实：{distribution_text}"]
    if pair_text:
        sections.append(f"主要混淆：{pair_text}")
    if intent_text:
        sections.append(f"高错误类别：{intent_text}")
    sections.append("以上是错误现象，不是模块根因；下一专业 Agent 需验证修正假设")
    return "；".join(sections)[:2000], categories


def _enrich_verdict_with_workspace_analysis(
    verdict: EvaluationVerdict,
    event: DownstreamEvent,
    workspace_root: Path,
) -> EvaluationVerdict:
    """Load richer FEAT-005 evidence when the terminal Data Part omits it."""

    if verdict.diagnostic_categories:
        return verdict
    summary_ref = next(
        (ref for ref in event.handover.refs if ref.locator.endswith(_SUMMARY_JSON_SUFFIX)),
        None,
    )
    if summary_ref is None:
        return verdict
    payload = _read_workspace_json_mapping(workspace_root, summary_ref.locator)
    if payload is None:
        return verdict
    summary, categories = _structured_badcase_evidence(payload)
    if categories:
        verdict.diagnostic_summary = summary
        verdict.diagnostic_categories = categories
    return verdict


def _read_workspace_text(workspace_root: Path, locator: str) -> str | None:
    """读取工作区相对引用指向的报告文件（截断兜底；失败返回 None）。"""
    try:
        path = resolve_workspace_path(workspace_root, locator, must_exist=True)
        return path.read_text(encoding="utf-8")[:_MAX_REPORT_CHARS]
    except (OSError, ValueError):
        return None


def _read_workspace_json_mapping(workspace_root: Path, locator: str) -> dict[str, Any] | None:
    """Read a complete bounded JSON summary instead of parsing truncated text."""

    try:
        path = resolve_workspace_path(workspace_root, locator, required_type="file", must_exist=True)
        if path.stat().st_size > _MAX_SUMMARY_JSON_BYTES:
            return None
        payload = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return payload if isinstance(payload, dict) else None


def _persisted_wrong_route_diagnosis_result(state: Any, workspace_root: Path) -> FrozenAgentResultSummary | None:
    """Restore the newest registered diagnosis as a bounded next-turn result."""

    result_refs = getattr(getattr(state, "agent_result_refs", None), "data_factory", ())
    locator = next(
        (ref.locator for ref in _latest_first(result_refs) if ref.locator.endswith("wrong_route_diagnosis.json")),
        "",
    )
    if not locator:
        return None
    diagnosis = _read_workspace_json_mapping(workspace_root, locator)
    if diagnosis is None or diagnosis.get("kind") != "wrong_route_diagnosis":
        return None
    compact = _compact_agent_data_part(
        {
            "pipeline_result": {
                "diagnosis_operation": "diagnose_wrong_routes",
                "result": diagnosis.get("status"),
                "wrong_route_diagnosis": diagnosis,
            }
        }
    )
    return FrozenAgentResultSummary(
        agent_id=AGENT_ID_DATA_FACTORY,
        state="completed",
        payload_json=json.dumps([compact], ensure_ascii=False),
    )


def _read_workspace_testset_id(workspace_root: Path, locator: str) -> str | None:
    """从已选 JSON 测试集读取稳定 ID；失败时由 Evaluation 显式反问。"""
    try:
        path = resolve_workspace_path(workspace_root, locator, required_type="file", must_exist=True)
        if path.stat().st_size > _MAX_TESTSET_METADATA_BYTES:
            return None
        payload = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return None
    if not isinstance(payload, dict):
        return None
    testset_id = str(payload.get("testset_id") or "").strip()
    return testset_id or None


def read_evaluation_verdict(event: DownstreamEvent, workspace_root: Path) -> EvaluationVerdict | None:
    """从 Evaluation 终态事件的报告内容解析三态结论。

    来源优先级：结构化 Data Part 摘要（含 ``conclusion`` 键）→ 工作区
    ``summary.json`` 引用 → ``result.jsonl`` 汇总行。全部不可得或结论非法
    返回 None——评估材料不完整，绝不视为成功（VER-005）。
    """
    report_ref = next(
        (ref for ref in event.handover.refs if ref.locator.endswith((_SUMMARY_JSON_SUFFIX, _RESULT_JSONL_SUFFIX))),
        None,
    )
    for part in event.handover.data_parts:
        if isinstance(part, dict) and "conclusion" in part:
            verdict = _verdict_from_mapping(part, report_ref=report_ref)
            if verdict is not None:
                return _enrich_verdict_with_workspace_analysis(verdict, event, workspace_root)
    for ref in event.handover.refs:
        locator = ref.locator
        if locator.endswith(_SUMMARY_JSON_SUFFIX):
            payload = _read_workspace_json_mapping(workspace_root, locator)
            if payload is None:
                continue
            verdict = _verdict_from_mapping(payload, report_ref=ref)
            if verdict is not None:
                return verdict
        elif locator.endswith(_RESULT_JSONL_SUFFIX):
            text = _read_workspace_text(workspace_root, locator)
            if text is None:
                continue
            for line in reversed(text.splitlines()):
                try:
                    row = json.loads(line)
                except ValueError:
                    continue
                if isinstance(row, dict) and row.get("kind") == "summary":
                    verdict = _verdict_from_mapping(row, report_ref=ref)
                    if verdict is not None:
                        return verdict
    return None


# ---------------------------------------------------------- 编排循环


def _material_source_payload(ref: ResourceRef) -> dict[str, str]:
    """ResourceRef → FEAT-002 MaterialSource 载荷（工作区相对路径或 URL）。"""
    kind = "url" if ref.kind is ResourceKind.HTTP else "workspace-path"
    return {"kind": kind, "locator": ref.locator}


def _dedupe_refs(refs: Iterable[ResourceRef]) -> list[ResourceRef]:
    """按（形态, locator）去重保序（同一材料多路登记不重复转交）。"""
    seen: set[tuple[str, str]] = set()
    unique: list[ResourceRef] = []
    for ref in refs:
        key = (ref.kind.value, ref.locator)
        if key not in seen:
            seen.add(key)
            unique.append(ref)
    return unique


def _user_materials_by_prefix(material_refs: Any, prefix: str) -> list[ResourceRef]:
    """用户原始材料按工作区前缀归类；裸 HTTP URL 不做类型猜测。

    无法分类的 URL 不归入任何一类——宁可让下游如实反问缺材料，也不猜错
    类型。URL 的类型归属经 Data Factory / Intent Ingestion 结果槽位获得。
    """
    return list(
        reversed(
            [
                ref
                for ref in material_refs or ()
                if ref.kind is ResourceKind.WORKSPACE_PATH and ref.locator.startswith(prefix)
            ]
        )
    )


def _latest_first(refs: Any) -> list[ResourceRef]:
    """结果槽位引用按最新在前返回。

    槽位是到达序追加（``_record_downstream_result``），末尾即最新版本；
    材料转交取最新在前，多轮修正/评测时下游首见（或首取）的才是当前
    有效版本，而不是首轮的陈旧版本（评审 Major：最旧在前曾使 Ingestion
    的首附件选择在第二轮修正时拿到 v1）。
    """
    return list(reversed(list(refs or ())))


def _current_user_material_refs(query: str, refs: Any) -> list[ResourceRef]:
    """仅返回能追溯到本轮用户文本的材料引用。

    ``NextAction.material_refs`` 是 Decision Engine 的输出，不能仅凭引用形状
    就认定为用户材料。当前 WebUI 契约由用户在自然语言中内嵌工作区地址或
    URL，因此最小可信边界是 locator 必须实际出现在本轮用户文本中；工作区
    路径兼容正、反斜杠写法。未来若输入契约增加结构化材料来源，应由显式
    来源元数据替代这里的字面匹配。
    """
    user_text = query or ""
    trusted: list[ResourceRef] = []
    for ref in refs or ():
        candidates = {ref.locator}
        if ref.kind is ResourceKind.WORKSPACE_PATH:
            candidates.add(ref.locator.replace("/", "\\"))
            candidates.add(ref.locator.replace("\\", "/"))
        if any(candidate and candidate in user_text for candidate in candidates):
            trusted.append(ref)
    return trusted


def assemble_correction_request(
    state: SessionState | None,
    *,
    category: AttributionCategory,
    verdict: EvaluationVerdict,
    artifact_ref: ResourceRef,
) -> tuple[str, list[ResourceRef]]:
    """按归因目标交接可复核的修正证据，而不是只转发待测产物。

    修正 Agent 通过现有自然语言目标和 material_refs 接口取得 Evaluation
    发现及当前有效输入。Intent Ingestion 因此能够根据下游发现修订目录边界；
    Data Factory 与 Developer 也只收到各自完成修正所需的最小材料集合
    （Developer 的 Skill 消费清单/基线产物/评测报告，不消费测试集）。

    材料顺序：结果槽位最新版本在前（多轮修正时下游首取的才是当前有效
    版本），用户原始材料随后，评估报告恒排末位。
    """
    result_refs = state.agent_result_refs if state is not None else None
    material_refs = state.material_refs if state is not None else ()
    ingestion_refs = result_refs.intent_ingestion if result_refs is not None else ()
    data_factory_refs = result_refs.data_factory if result_refs is not None else ()

    catalogs = _dedupe_refs(
        [
            *_latest_first(ingestion_refs),
            *_user_materials_by_prefix(material_refs, _CATALOG_LOCATOR_PREFIX),
        ]
    )
    testsets = _dedupe_refs(
        [
            *_latest_first(data_factory_refs),
            *_user_materials_by_prefix(material_refs, _TESTSET_LOCATOR_PREFIX),
        ]
    )
    report_refs = [verdict.report_ref] if verdict.report_ref is not None else []
    report = verdict.report_locator or "评估报告引用缺失"
    finding = verdict.summary_text or verdict.note or "详见评估报告"

    if category is AttributionCategory.INTENT_MANIFEST:
        refs = _dedupe_refs([*catalogs, *report_refs])
        instruction = (
            "请复核 Intent 目录的类别定义、边界、冲突与重叠，生成新的可追踪 "
            "Intent 清单版本，并返回其工作区相对路径或 URL 引用。"
        )
    elif category is AttributionCategory.DATA:
        refs = _dedupe_refs([*catalogs, *testsets, *report_refs])
        instruction = (
            "请根据当前 Intent 清单与失败证据修正测试数据，生成新的可追踪"
            "数据集版本，并返回其工作区相对路径或 URL 引用。"
        )
    else:
        refs = _dedupe_refs([*catalogs, artifact_ref, *report_refs])
        instruction = (
            "请根据当前 Intent 清单与失败证据修正 Agent 产物，生成"
            "新的可追踪产物版本，并返回其工作区相对路径或 URL 引用。"
        )
    goal = (
        f"Evaluation 判定未达标（归因类别：{category.value}）。问题摘要：{finding}；评估报告：{report}。{instruction}"
    )
    return goal, refs


def assemble_evaluation_task(
    state: SessionState | None,
    *,
    artifact_ref: ResourceRef,
    target_endpoint: str,
    agent_app_endpoint: str | None = None,
    preferred_material_refs: Any = (),
    workspace_root: Path | None = None,
    acceptance_rules: Any = None,
    switches: Any = None,
) -> dict[str, Any]:
    """从 Session 工作上下文组装 FEAT-002 ``evaluation_task`` 结构化输入（T002）。

    只组装已确认材料，绝不伪造默认材料：

    - 待测产物：决策动作携带的 ``artifact_ref`` → ``agents``（恰好 1 个）；
    - 测试集：本轮用户明确提供的可信引用优先，其次是 Data Factory 结果槽位
      引用，最后是历史用户材料中 ``testsets/`` 前缀的工作区相对引用；
    - 标准 Intent 清单：本轮用户明确提供的可信引用优先，其次是 Intent
      Ingestion 最新结果，最后是历史用户材料中 ``requirements/`` 前缀的引用；
    - ``preferred_material_refs`` 只接受调用方已核验来源的本轮用户材料，
      不把 Decision Engine 生成的引用直接提升为可信输入；
    - 用户材料中的裸 HTTP URL 不做类型猜测，不归入任一类别（宁可让
      Evaluation 如实反问缺材料，也不猜错类型）；
    - 目标入口：运行控制转交的健康入口（A2A RPC URL）；
    - 规则与开关：用户明确指定时从 launch 动作结构化交接；规则中的测试集
      引用只允许映射到本次已选测试集的稳定 ``testset_id``。未指定时才省略，
      由 Evaluation 应用有版本号的默认值。

    材料缺失时对应键省略——Evaluation 输入校验（FEAT-002）如实给出反问项，
    经 INPUT_REQUIRED 既有 clarify 链路转达用户，不产生误判。
    """
    result_refs = state.agent_result_refs if state is not None else None
    data_factory_refs = result_refs.data_factory if result_refs is not None else ()
    ingestion_refs = result_refs.intent_ingestion if result_refs is not None else ()
    material_refs = state.material_refs if state is not None else ()

    # 本轮用户明确提供的材料优先，其次是专业 Agent 最新结果，最后才是
    # Session 历史用户材料。本轮材料单独传入，避免它们在登记进 Session 后
    # 丢失来源时序，也避免旧结果槽位覆盖用户刚指定的新版本。
    testset_sources = [
        *_user_materials_by_prefix(preferred_material_refs, _TESTSET_LOCATOR_PREFIX),
        *_latest_first(data_factory_refs),
        *_user_materials_by_prefix(material_refs, _TESTSET_LOCATOR_PREFIX),
    ]
    candidate_testsets: list[ResourceRef] = []
    for ref in _dedupe_refs(testset_sources):
        if _is_evaluation_testset_ref(ref):
            candidate_testsets.append(ref)
    if acceptance_rules is None:
        testsets = candidate_testsets
    else:
        # Quantified acceptance rules already carry the authoritative testset
        # role.  Restrict the Evaluation payload to rule-bound refs that also
        # came through the trusted Session/material channels above.  This
        # prevents lineage-owned knowledge assets under ``testsets/`` from
        # being promoted to runnable Evaluation datasets merely by prefix.
        candidates_by_key: dict[tuple[str, str], ResourceRef] = {}
        for ref in candidate_testsets:
            candidates_by_key[(ref.kind.value, ref.locator)] = ref
        bound_testsets: list[ResourceRef] = []
        for condition in acceptance_rules.conditions:
            testset_key = (
                condition.testset_ref.kind.value,
                condition.testset_ref.locator,
            )
            candidate = candidates_by_key.get(testset_key)
            if candidate is not None:
                bound_testsets.append(candidate)
        testsets = _dedupe_refs(bound_testsets)
    catalogs = _dedupe_refs(
        [
            *_user_materials_by_prefix(preferred_material_refs, _CATALOG_LOCATOR_PREFIX),
            *_latest_first(ingestion_refs),
            *_user_materials_by_prefix(material_refs, _CATALOG_LOCATOR_PREFIX),
        ]
    )
    locator = artifact_ref.locator
    agent_id = PurePosixPath(locator).name or artifact_ref.name or locator
    task: dict[str, Any] = {
        "agents": [
            {
                "agent_id": agent_id,
                "source": _material_source_payload(artifact_ref),
                "config": {},
            }
        ],
        "target_endpoint": target_endpoint,
    }
    if agent_app_endpoint is not None:
        task["agent_app_endpoint"] = agent_app_endpoint
    if testsets:
        task["testsets"] = [_material_source_payload(ref) for ref in testsets]
    if catalogs:
        task["intent_catalog"] = _material_source_payload(catalogs[0])
    if acceptance_rules is not None:
        selected_by_locator = {ref.locator: ref for ref in testsets}
        conditions: list[dict[str, Any]] = []
        for condition in acceptance_rules.conditions:
            locator = condition.testset_ref.locator
            testset_id = f"unresolved:{locator}"
            if workspace_root is not None and locator in selected_by_locator:
                resolved_testset_id = _read_workspace_testset_id(workspace_root, locator)
                if resolved_testset_id is not None:
                    testset_id = resolved_testset_id
            conditions.append(
                {
                    "testset_id": testset_id,
                    "metric": condition.metric,
                    "operator": condition.operator,
                    "threshold": condition.threshold,
                }
            )
        task["acceptance_rules"] = {
            "version": acceptance_rules.version,
            "logic": acceptance_rules.logic,
            "conditions": conditions,
        }
    if switches is not None:
        task["switches"] = switches.model_dump(mode="json")
    return task


def _waiting_text(event: DownstreamEvent) -> str:
    """反问终态的用户可读问题文本（终态聚合文本优先，回退交接 notes）。"""
    text = event.text.strip() or "\n".join(event.handover.notes).strip()
    if not text:
        return "- 下游 Agent 请求补充材料或业务判断，请回复后继续。"
    return "\n".join(f"- {line}" for line in text.splitlines() if line.strip())


@dataclass(frozen=True)
class RetainedEvaluationRun:
    """反问保留的 Evaluation Run 关联（续答所需最小上下文）。

    内存态登记（``OrchestratorAgent.evaluation_run_handles``，按 Session）：
    进程重启后与 RunController 句柄一同失效——停止请求对未知句柄如实返回
    False，不伪装存活/清理成功。
    """

    handle_id: str
    artifact_locator: str
    evaluation_run_id: str


@dataclass
class EvaluationTerminalOutcome:
    """Evaluation 完成终态的共享处理结果。

    kind：``finished``（终止并写回结论）/ ``waiting``（反问用户）/
    ``cancelled``（取消，写回已完成）/ ``correction-dispatched``（修正已转交，
    调用方继续编排：首轮回循环再决策、续答轮继续决策循环）。
    """

    kind: str
    reply: str = ""
    passed: bool | None = None
    error_code: str = ""


async def process_evaluation_terminal(
    host: Any,
    *,
    session_key: str,
    session_generation: int,
    event: DownstreamEvent,
    artifact: Any,
    workspace_root: Path,
    cancel_event: asyncio.Event | None,
    emit: Callable[[ProgressEvent], None] | None,
    execution: dict[str, Any],
    finalize: Any,
    release_run: Any,
) -> EvaluationTerminalOutcome:
    """Evaluation 完成终态的共享处理入口——首次调用与续答**只有这一套**评测规则。

    结论解析（报告内容，缺失/无引用不视为成功）→ 归因与最佳候选写回 →
    达标/无法判定/预算耗尽如实终止；FAILED 归因重路由：**先停止待测实例**
    （``release_run``，Run 结束即停止），再消耗一轮预算并派发修正 Agent。
    ``finalize(reply)`` 由调用方提供（首轮：时点一写回；续答轮：清除已答
    问题并写回）；取消路径的写回在本入口内完成。
    """
    from orchestrator.agent import DispatchSuppressedError

    verdict = read_evaluation_verdict(event, workspace_root)
    if verdict is None:
        reply = "Evaluation 未给出可读的三态结论与报告引用；评估材料不完整，不视为成功，本轮结束。"
        await finalize(reply)
        return EvaluationTerminalOutcome(
            kind="finished",
            reply=reply,
            error_code="orchestrator.decision_evaluation_report_missing",
        )
    # 明确根因仍走既有确定性分类；FEAT-005 类别事实只用于动态选择修正假设，
    # 不冒充 FEAT-006 模块级归因。
    category: AttributionCategory | None = None
    if verdict.conclusion is EvaluationVerdictConclusion.FAILED:
        category = classify_attribution(verdict.summary_text, verdict.note)
    passed = verdict.conclusion is EvaluationVerdictConclusion.PASSED and verdict.completed
    if passed and not verdict.report_locator:
        # 达标结论必须伴随有效报告引用；缺引用按材料不完整处理（VER-003/005）。
        reply = "Evaluation 给出达标结论但缺少有效报告引用；评估材料不完整，不视为成功，本轮结束。"
        await finalize(reply)
        return EvaluationTerminalOutcome(
            kind="finished",
            reply=reply,
            error_code="orchestrator.decision_evaluation_report_missing",
        )
    # 归因只记录未达标/无法判定的评测结果（达标轮不覆盖既有归因留痕）；
    # 最佳候选产物每轮评测都更新为受测产物。
    attribution = None
    if not passed:
        attribution = EvaluationAttribution(
            summary=(verdict.diagnostic_summary or verdict.summary_text or verdict.note)[:500],
            categories=([category.value] if category is not None else list(verdict.diagnostic_categories)),
            related_agent=reroute_target(category) if category is not None else None,
        )
    written = await host.write_back_evaluation_outcome(
        session_key,
        session_generation,
        attribution=attribution,
        best_candidate=artifact,
    )
    if not written:
        execution["dropped_after_session_clear"] = True
    report = verdict.report_locator or "（报告引用缺失）"
    if passed:
        reply = f"评测达标。达标产物：{artifact.locator}；评估报告：{report}。"
        await finalize(reply)
        return EvaluationTerminalOutcome(kind="finished", reply=reply, passed=True)
    if not verdict.completed or verdict.conclusion is EvaluationVerdictConclusion.INDETERMINATE:
        # 未完成 Run / 无法判定：不进入修正循环，如实结束（VER-002/005）。
        reply = f"评估无法判定或未完成（{verdict.note or '无说明'}），不进入修正循环；评估报告：{report}。"
        await finalize(reply)
        return EvaluationTerminalOutcome(kind="finished", reply=reply, passed=None)
    # FAILED + 已完成：预算语义与归因重路由。
    state = host.sessions.get(session_key)
    budget = state.correction_budget if state is not None else None
    used = budget.used_rounds if budget is not None else 0
    limit = budget.effective_limit if budget is not None else 0
    if used >= limit:
        # 预算耗尽：如实结束（未达标 + 最佳候选 + 报告），不再发起新修正，
        # 也不再咨询决策引擎（VER-003）。
        reply = (
            f"修正预算已耗尽（{used}/{limit}），评测未达标。"
            f"当前最佳候选产物：{artifact.locator}；评估报告：{report}。"
            "不再发起新修正。"
        )
        await finalize(reply)
        return EvaluationTerminalOutcome(kind="finished", reply=reply, passed=False)
    if category is None and verdict.diagnostic_categories:
        # 有类别事实但没有模块级根因：先结束待测 Run，再交回通用动态决策循环。
        # 决策层选择一个专业 Agent 作为待验证假设；此时尚未派发，不消耗预算。
        await release_run()
        return EvaluationTerminalOutcome(kind="correction-decision-ready")
    if category is None:
        # 归因缺失/不可分类：反问用户，绝不随机选 Agent 重试（VER-002）。
        questions = [
            PendingQuestion(
                question=(
                    "评测未达标，但报告内容无法归类问题归属"
                    f"（{verdict.note or '无说明'}）。请指示修正方向"
                    "（Intent 清单 / 数据 / 产物）或补充材料。"
                ),
                reason="attribution-unclassified",
            )
        ]
        forwarded = await host.request_user_input(
            session_key,
            questions,
            at_step="decision:evaluate",
            expected_generation=session_generation,
        )
        if not forwarded:
            execution["dropped_after_session_clear"] = True
        return EvaluationTerminalOutcome(kind="waiting", reply=questions[0].question)
    # 已取得 completed 评测结论：先停止待测实例（Run 结束即停止，不保留到
    # 修正结束），再消耗一轮预算并派发修正 Agent。
    await release_run()
    consumed = await host.write_back_evaluation_outcome(session_key, session_generation, consume_round=True)
    if not consumed:
        execution["dropped_after_session_clear"] = True
    target = reroute_target(category)
    stage = f"decision:correct:{target}"
    correction_goal, correction_refs = assemble_correction_request(
        state,
        category=category,
        verdict=verdict,
        artifact_ref=artifact,
    )
    try:
        correction = await host.dispatch_downstream(
            session_key=session_key,
            session_generation=session_generation,
            agent_id=target,
            goal=correction_goal,
            material_refs=correction_refs,
            stage=stage,
            workspace_root=str(workspace_root),
            cancel_event=cancel_event,
            emit=emit,
        )
    except DispatchSuppressedError:
        # 取消发生在派发前：级联未运行（实例已在上方停止），写回取消。
        await host.write_back_turn_end(session_key, session_generation, cancelled=True, at_step=stage)
        return EvaluationTerminalOutcome(kind="cancelled", reply="本轮已取消，修正未派发。")
    except DownstreamError as exc:
        reply = f"修正 Agent {target} 调用未完成（{exc.detail.code}）；不视为成功，本轮结束。"
        await finalize(reply)
        return EvaluationTerminalOutcome(kind="finished", reply=reply, error_code=exc.detail.code)
    if correction.state is DownstreamState.CANCELLED:
        # dispatch 内部取消级联与取消写回已完成（实例此前已停止，无重复清理）。
        return EvaluationTerminalOutcome(kind="cancelled", reply="修正任务已取消。")
    if correction.state is DownstreamState.WAITING_INPUT:
        return EvaluationTerminalOutcome(
            kind="waiting",
            reply="修正 Agent 请求补充信息：\n" + _waiting_text(correction),
        )
    return EvaluationTerminalOutcome(kind="correction-dispatched")


async def run_decision_loop(
    host: Any,
    *,
    engine: DecisionEngine,
    session_key: str,
    session_generation: int,
    query: str,
    workspace_root: Path,
    cancel_event: asyncio.Event,
    emit: Callable[[ProgressEvent], None] | None = None,
    task_id: str,
) -> LoopOutcome:
    """编排循环执行体：决策 → 执行 → 写回 → 再决策，直到结束/等待/取消/预算耗尽。

    ``host`` 是 Orchestrator 业务实例（结构化约定，避免循环导入）：消费其
    ``sessions``、``dispatch_downstream``、``run_control``、三时点写回入口与
    FEAT-004 新增的评估/预算写回入口。所有写回沿用 FEAT-002 临界区 + 代际
    复检 + copy-on-write 纪律链路，本循环不新造持久化路径。
    """
    # DispatchSuppressedError 定义在 agent.py（FEAT-003 交付件），延迟导入规避循环依赖。
    from orchestrator.agent import DispatchSuppressedError

    execution = host.executions[task_id] = {
        "started": True,
        "stopped_by_cancel": False,
        "completed": False,
        "dropped_after_session_clear": False,
        "session": session_key,
        "decisions": [],
    }
    decisions: list[dict[str, str]] = execution["decisions"]
    current_step = "decision"
    # DF-04 熔断状态：每轮步数上限 + 同动作无进展计数（真实实验空转 2485 次的教训）
    decision_cfg = getattr(getattr(host, "config", None), "decision", None)
    max_steps = int(getattr(decision_cfg, "max_steps_per_turn", 12) or 12)
    max_repeat = int(getattr(decision_cfg, "max_repeat_no_progress", 4) or 4)
    step_count = 0
    last_signature: tuple[str, str] | None = None
    last_results: tuple[str, ...] = ()
    repeat_no_progress = 0
    seen_no_progress_states: dict[tuple[tuple[str, str], tuple[str, ...]], int] = {}
    persisted_state = host.sessions.get(session_key)
    persisted_diagnosis = _persisted_wrong_route_diagnosis_result(persisted_state, workspace_root)
    turn_agent_results: list[FrozenAgentResultSummary] = []
    if persisted_state is not None:
        turn_agent_results.extend(
            FrozenAgentResultSummary.model_validate(item.model_dump()) for item in persisted_state.recent_agent_results
        )
    # A registered diagnosis is the current cross-turn decision input, not one
    # more item in the generic history window. Append it last so three valid
    # recent summaries cannot evict it during the bounded-context trim.
    if persisted_diagnosis is not None:
        turn_agent_results.append(persisted_diagnosis)
    del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
    registered_ingestion_finding_ids: set[str] = set()
    dispatched_ingestion_current_reviews: set[tuple[tuple[tuple[str, str], str], ...]] = set()

    def _results_signature() -> tuple[str, ...]:
        state = host.sessions.get(session_key)
        if state is None:
            return ()
        refs = state.agent_result_refs
        locators: list[str] = []
        result_ref_slots = (
            refs.intent_ingestion,
            refs.data_factory,
            refs.intent_agent_developer,
            refs.evaluation,
        )
        for slot in result_ref_slots:
            for ref in slot:
                locators.append(ref.locator)
        locators.extend(ref.locator for ref in state.artifact_refs)
        if turn_agent_results:
            result = turn_agent_results[-1]
            locators.append(f"turn:{result.agent_id}:{result.state}:{result.payload_json}")
        return tuple(sorted(locators))

    def _lineage_results_signature() -> tuple[str, ...]:
        """Compare lineage outcomes while ignoring duplicate refs and clocks."""

        state = host.sessions.get(session_key)
        if state is None:
            return ()
        refs = state.agent_result_refs
        locators: set[str] = set()
        result_ref_slots = (
            refs.intent_ingestion,
            refs.data_factory,
            refs.intent_agent_developer,
            refs.evaluation,
        )
        for slot in result_ref_slots:
            for ref in slot:
                locators.add(ref.locator)
        locators.update(ref.locator for ref in state.artifact_refs)
        if turn_agent_results:
            result = turn_agent_results[-1]
            try:
                payload = json.loads(result.payload_json)
            except (TypeError, json.JSONDecodeError):
                stable_payload = result.payload_json
            else:
                stable_payload = json.dumps(
                    _without_volatile_result_fields(payload),
                    ensure_ascii=False,
                    sort_keys=True,
                    separators=(",", ":"),
                )
            locators.add(f"turn:{result.agent_id}:{result.state}:{stable_payload}")
        return tuple(sorted(locators))

    async def _finish(reply: str, *, passed: bool | None = None, error_code: str = "") -> LoopOutcome:
        written = await host.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
        if not written:
            execution["dropped_after_session_clear"] = True
        execution["completed"] = True
        return LoopOutcome(
            kind="finished",
            reply=reply,
            passed=passed,
            error_code=error_code,
            decisions=decisions,
        )

    async def _cancel() -> LoopOutcome:
        execution["stopped_by_cancel"] = True
        written = await host.write_back_turn_end(session_key, session_generation, cancelled=True, at_step=current_step)
        if not written:
            execution["dropped_after_session_clear"] = True
        return LoopOutcome(
            kind="cancelled",
            reply="执行已按取消信号停止，已写入的工作区文件与状态保留。",
            decisions=decisions,
        )

    async def _alignment_gate_before_build(
        preferred_material_refs: Any = (),
    ) -> LoopOutcome | None:
        """Prevent stale data from reaching Developer or Evaluation."""

        status = _effective_catalog_alignment_status(
            turn_agent_results,
            state=host.sessions.get(session_key),
            workspace_root=workspace_root,
            preferred_material_refs=preferred_material_refs,
        )
        if status == "unknown":
            question = PendingQuestion(
                question=(
                    "当前数据缺少可验证的 lineage，无法确认它与最新 Intent 目录一致。"
                    "请提供 data_lineage_manifest.json，或确认先由 Data Factory "
                    "执行一次迁移审计。"
                ),
                reason="catalog-data-lineage-unknown",
            )
            forwarded = await host.request_user_input(
                session_key,
                [question],
                at_step=current_step,
                expected_generation=session_generation,
            )
            if not forwarded:
                execution["dropped_after_session_clear"] = True
            return LoopOutcome(
                kind="waiting",
                reply="需要用户补充信息：\n- " + question.question,
                decisions=decisions,
            )
        if status == "affected":
            turn_agent_results.append(
                FrozenAgentResultSummary(
                    agent_id="orchestrator-policy",
                    state="completed",
                    payload_json=json.dumps(
                        {
                            "catalog_alignment_gate": {
                                "status": "affected",
                                "blocked_target": "developer-or-evaluation",
                                "required_next": (
                                    "call data-factory to update only affected intents, then rerun lineage alignment"
                                ),
                            }
                        },
                        ensure_ascii=False,
                    ),
                )
            )
            del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
        return None

    async def _execute_call_agent(action: Any) -> LoopOutcome | None:
        """call_agent：经 FEAT-003 入口执行；终态等待/取消/失败如实收口。"""
        nonlocal current_step
        current_step = f"decision:call:{action.target_agent}"
        active_ingestion_finding_ids = (
            _latest_complete_active_ingestion_finding_ids(turn_agent_results)
            if action.target_agent == AGENT_ID_INTENT_INGESTION
            else None
        )
        trusted_material_refs = _current_user_material_refs(query, action.material_refs)
        review_targets_to_dispatch = list(action.review_targets or ())
        review_catalog_locator = ""
        current_review_signature = None
        if action.ingestion_operation == "review_current":
            state = host.sessions.get(session_key)
            review_catalog_locator, _digest = _current_catalog_identity(
                state,
                workspace_root=workspace_root,
                preferred_material_refs=trusted_material_refs,
            )
            catalog_work_id = _work_id_from_catalog_locator(review_catalog_locator)
            if catalog_work_id is not None and catalog_work_id != action.work_id:
                turn_agent_results.append(
                    FrozenAgentResultSummary(
                        agent_id="orchestrator-policy",
                        state="completed",
                        payload_json=json.dumps(
                            {
                                "ingestion_review_guard": {
                                    "status": "blocked",
                                    "reason": (
                                        "the structured work_id does not match the current trusted Intent catalog"
                                    ),
                                    "current_catalog": review_catalog_locator,
                                }
                            },
                            ensure_ascii=False,
                        ),
                    )
                )
                del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
                return None
            catalog_names = (
                _catalog_intent_names(workspace_root, review_catalog_locator) if review_catalog_locator else None
            )
            if catalog_names is None:
                turn_agent_results.append(
                    FrozenAgentResultSummary(
                        agent_id="orchestrator-policy",
                        state="completed",
                        payload_json=json.dumps(
                            {
                                "ingestion_review_guard": {
                                    "status": "blocked",
                                    "reason": (
                                        "the current trusted Intent catalog could not "
                                        "be read as a bounded CSV/XLSX catalog"
                                    ),
                                    "current_catalog": review_catalog_locator,
                                }
                            },
                            ensure_ascii=False,
                        ),
                    )
                )
                del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
                return None
            rejected_name_set: set[str] = set()
            for item in review_targets_to_dispatch:
                for name in item.intent_names:
                    if name not in catalog_names:
                        rejected_name_set.add(name)
            rejected_names = sorted(rejected_name_set)
            review_targets_to_dispatch = [
                item for item in review_targets_to_dispatch if all(name in catalog_names for name in item.intent_names)
            ]
            if rejected_names:
                turn_agent_results.append(
                    FrozenAgentResultSummary(
                        agent_id="orchestrator-policy",
                        state="completed",
                        payload_json=json.dumps(
                            {
                                "ingestion_review_guard": {
                                    "status": ("filtered" if review_targets_to_dispatch else "blocked"),
                                    "reason": (
                                        "review targets must use exact Intent names from the current trusted catalog"
                                    ),
                                    "current_catalog": review_catalog_locator,
                                    "unknown_intent_names": rejected_names[:20],
                                }
                            },
                            ensure_ascii=False,
                        ),
                    )
                )
                del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
            if not review_targets_to_dispatch:
                return None
            current_review_signature = tuple(
                sorted(
                    (
                        tuple(sorted(item.intent_names)),
                        item.boundary_rule,
                    )
                    for item in review_targets_to_dispatch
                )
            )
            if current_review_signature in dispatched_ingestion_current_reviews:
                turn_agent_results.append(
                    FrozenAgentResultSummary(
                        agent_id="orchestrator-policy",
                        state="completed",
                        payload_json=json.dumps(
                            {
                                "ingestion_review_guard": {
                                    "status": "suppressed",
                                    "reason": ("the same current-catalog review target already ran in this user turn"),
                                }
                            },
                            ensure_ascii=False,
                        ),
                    )
                )
                del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
                return None
        is_ingestion_action = action.target_agent == AGENT_ID_INTENT_INGESTION
        finding_id = action.finding_id
        has_finding_id = finding_id is not None
        is_registered_finding = finding_id in registered_ingestion_finding_ids
        is_inactive_finding = (
            active_ingestion_finding_ids is not None and finding_id not in active_ingestion_finding_ids
        )
        should_suppress_finding = is_registered_finding or is_inactive_finding
        if all((is_ingestion_action, has_finding_id, should_suppress_finding)):
            # 一个用户轮次可依次登记多个 finding，但不得让模型对同一 ID
            # 重复产生带新时间戳的下游写入；否则结果签名持续变化，会绕过
            # 既有无进展熔断并污染 Ingestion 审计记录。
            return None
        ingestion_decisions_to_dispatch = list(action.decisions or ())
        if ingestion_decisions_to_dispatch:
            active_decisions = []
            for item in ingestion_decisions_to_dispatch:
                is_unregistered = item.finding_id not in registered_ingestion_finding_ids
                is_current = active_ingestion_finding_ids is None or item.finding_id in active_ingestion_finding_ids
                if is_unregistered and is_current:
                    active_decisions.append(item)
            ingestion_decisions_to_dispatch = active_decisions
            if not ingestion_decisions_to_dispatch:
                turn_agent_results.append(
                    FrozenAgentResultSummary(
                        agent_id="orchestrator-policy",
                        state="completed",
                        payload_json=json.dumps(
                            {
                                "ingestion_decision_guard": {
                                    "status": "suppressed",
                                    "reason": "no submitted finding is currently active",
                                }
                            },
                            ensure_ascii=False,
                        ),
                    )
                )
                del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
                return None
        is_unstructured_data_factory_action = (
            action.target_agent == AGENT_ID_DATA_FACTORY
            and action.lineage_operation is None
            and action.diagnosis_operation is None
        )
        current_state = host.sessions.get(session_key)
        existing_data_factory_refs = current_state.agent_result_refs.data_factory if current_state is not None else ()
        is_followup_data_mutation = bool(existing_data_factory_refs)
        automatic_data_mutation_allowed = _latest_diagnosis_allows_automatic_data_mutation(turn_agent_results)
        requires_data_mutation_authorization = is_unstructured_data_factory_action and is_followup_data_mutation
        if requires_data_mutation_authorization and not automatic_data_mutation_allowed:
            turn_agent_results.append(
                FrozenAgentResultSummary(
                    agent_id="orchestrator-policy",
                    state="completed",
                    payload_json=json.dumps(
                        {
                            "action_rejected": "automatic_data_mutation_not_allowed",
                            "required_next_action": (
                                "choose another hypothesis or wait for a separate explicit repair operation"
                            ),
                        },
                        ensure_ascii=False,
                    ),
                )
            )
            del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
            return None
        if action.target_agent == AGENT_ID_INTENT_AGENT_DEVELOPER:
            blocked = await _alignment_gate_before_build(trusted_material_refs)
            if blocked is not None:
                return blocked
            if (
                _effective_catalog_alignment_status(
                    turn_agent_results,
                    state=host.sessions.get(session_key),
                    workspace_root=workspace_root,
                    preferred_material_refs=trusted_material_refs,
                )
                == "affected"
            ):
                return None
        registered = await host.register_provided_materials(session_key, session_generation, trusted_material_refs)
        if not registered:
            return await _cancel()
        try:
            state_before_dispatch = host.sessions.get(session_key)
            pending_attribution = (
                state_before_dispatch.evaluation_attribution if state_before_dispatch is not None else None
            )
            evidence_driven_correction = (
                action.target_agent in _CORRECTION_AGENT_IDS
                and pending_attribution is not None
                and bool(pending_attribution.categories)
                and pending_attribution.related_agent is None
            )
            finding_metadata = None
            effective_work_id = (
                action.work_id or _work_id_from_user_query(query) or _latest_ingestion_work_id(turn_agent_results)
            )
            if action.target_agent == AGENT_ID_INTENT_INGESTION and effective_work_id is not None:
                finding_metadata = {"work_id": effective_work_id}
            if action.ingestion_operation is not None:
                finding_metadata = {
                    **(finding_metadata or {}),
                    "operation": action.ingestion_operation,
                    "review_targets": [item.model_dump(mode="json") for item in review_targets_to_dispatch],
                }
            if action.finding_id is not None and action.decision is not None:
                finding_metadata = {
                    **(finding_metadata or {}),
                    "finding_id": action.finding_id,
                    "decision": action.decision,
                }
                if action.note is not None:
                    finding_metadata["note"] = action.note
            if ingestion_decisions_to_dispatch:
                finding_metadata = {
                    **(finding_metadata or {}),
                    "decisions": [
                        item.model_dump(mode="json", exclude_none=True) for item in ingestion_decisions_to_dispatch
                    ],
                }
            if action.target_agent == AGENT_ID_DATA_FACTORY:
                lineage_operation = action.lineage_operation
                diagnosis_operation = action.diagnosis_operation
                has_pending_wrong_route = (
                    pending_attribution is not None and "wrong_route" in pending_attribution.categories
                )
                has_no_diagnosis = diagnosis_operation is None
                has_no_lineage = lineage_operation is None
                needs_wrong_route_diagnosis = all((has_no_diagnosis, has_no_lineage, has_pending_wrong_route))
                if needs_wrong_route_diagnosis:
                    diagnosis_operation = "diagnose_wrong_routes"
                has_no_lineage = lineage_operation is None
                has_no_diagnosis = diagnosis_operation is None
                alignment_status = _effective_catalog_alignment_status(
                    turn_agent_results,
                    state=host.sessions.get(session_key),
                    workspace_root=workspace_root,
                    preferred_material_refs=trusted_material_refs,
                )
                needs_catalog_reconciliation = all(
                    (
                        has_no_lineage,
                        has_no_diagnosis,
                        alignment_status == "affected",
                    )
                )
                if needs_catalog_reconciliation:
                    lineage_operation = "reconcile_affected_data"
                if lineage_operation is not None:
                    finding_metadata = {
                        **(finding_metadata or {}),
                        "data_part": {"lineage_operation": lineage_operation},
                    }
                elif diagnosis_operation is not None:
                    finding_metadata = {
                        **(finding_metadata or {}),
                        "data_part": {"diagnosis_operation": diagnosis_operation},
                    }
            dispatch_material_refs = action.material_refs
            dispatch_goal = action.goal
            if evidence_driven_correction:
                evaluation_refs = (
                    state_before_dispatch.agent_result_refs.evaluation if state_before_dispatch is not None else ()
                )
                report_refs = [
                    ref for ref in _latest_first(evaluation_refs) if ref.locator.endswith(("summary.json", "report.md"))
                ][:_MAX_RESULT_DATA_PARTS]
                dispatch_material_refs = _dedupe_refs([*action.material_refs, *report_refs])
                dispatch_goal = (
                    "Evaluation 类别级观察证据（不是模块根因）："
                    f"{pending_attribution.summary}\n"
                    "请先验证该修正假设，再执行职责范围内的最小修正。\n"
                    f"{action.goal}"
                )
                if action.target_agent == AGENT_ID_INTENT_INGESTION:
                    # Evaluation 触发的是一个新的目录复核任务。目标文本中必然
                    # 包含“修正假设”等字样，不能再让 Ingestion 依赖关键词
                    # 推断操作，否则会误判成需要既有 work_id 的 revise。
                    finding_metadata = {
                        **(finding_metadata or {}),
                        "operation": "start",
                    }
            if action.target_agent == AGENT_ID_INTENT_AGENT_DEVELOPER:
                dispatch_material_refs, dispatch_goal = _developer_dispatch_inputs(
                    host.sessions.get(session_key),
                    action.material_refs,
                    action.goal,
                    workspace_root=workspace_root,
                    preferred_material_refs=trusted_material_refs,
                )
            if action.target_agent == AGENT_ID_DATA_FACTORY and lineage_operation is not None:
                dispatch_material_refs = _lineage_material_refs(
                    host.sessions.get(session_key),
                    action.material_refs,
                    workspace_root=workspace_root,
                    preferred_material_refs=trusted_material_refs,
                )
            elif action.target_agent == AGENT_ID_DATA_FACTORY and diagnosis_operation is not None:
                dispatch_material_refs = _wrong_route_diagnosis_material_refs(
                    host.sessions.get(session_key),
                    workspace_root=workspace_root,
                    preferred_material_refs=trusted_material_refs,
                )
            if evidence_driven_correction:
                selected_attribution = pending_attribution.model_copy(update={"related_agent": action.target_agent})
                consumed = await host.write_back_evaluation_outcome(
                    session_key,
                    session_generation,
                    attribution=selected_attribution,
                    consume_round=True,
                )
                if not consumed:
                    execution["dropped_after_session_clear"] = True
                    return await _cancel()
            event = await host.dispatch_downstream(
                session_key=session_key,
                session_generation=session_generation,
                agent_id=action.target_agent,
                goal=dispatch_goal,
                material_refs=dispatch_material_refs,
                stage=current_step,
                workspace_root=str(workspace_root),
                cancel_event=cancel_event,
                emit=emit,
                extra_metadata=finding_metadata,
                register_materials=False,
            )
            if action.target_agent == AGENT_ID_INTENT_INGESTION and action.finding_id is not None:
                registered_ingestion_finding_ids.add(action.finding_id)
            registered_ingestion_finding_ids.update(item.finding_id for item in ingestion_decisions_to_dispatch)
            if current_review_signature is not None:
                dispatched_ingestion_current_reviews.add(current_review_signature)
        except DispatchSuppressedError:
            return await _cancel()
        except DownstreamError as exc:
            return await _finish(
                f"下游 {action.target_agent} 调用未完成（{exc.detail.code}）；不视为成功，本轮结束。",
                error_code=exc.detail.code,
            )
        if event.state is DownstreamState.CANCELLED:
            execution["stopped_by_cancel"] = True
            return LoopOutcome(kind="cancelled", reply="下游任务已取消。", decisions=decisions)
        if event.state is DownstreamState.WAITING_INPUT:
            return LoopOutcome(
                kind="waiting",
                reply="下游 Agent 请求补充信息：\n" + _waiting_text(event),
                decisions=decisions,
            )
        if event.handover.data_parts:
            summary = FrozenAgentResultSummary(
                agent_id=action.target_agent,
                state=event.state.value,
                payload_json=_agent_result_payload_json(event.handover.data_parts),
            )
            turn_agent_results.append(summary)
            del turn_agent_results[:-_MAX_TURN_AGENT_RESULTS]
            await host.record_downstream_summary(
                session_key,
                session_generation,
                summary=AgentResultSummary.model_validate(summary.model_dump()),
            )
        if _requests_single_professional_action(query):
            decisions.append(
                {
                    "kind": NextActionKind.FINISH_TURN.value,
                    "target": "",
                    "reason": "latest_query limits this turn to one professional Agent action",
                }
            )
            return await _finish(_single_action_completion_reply(action, event))
        return None

    async def _execute_evaluation_round(action: Any) -> LoopOutcome | None:
        """launch_for_evaluation：拉起 → 转交 Evaluation → 读报告 → 闭环语义。

        实例清理（Runtime FEAT-003 已接受约束：一个 Evaluation Run 一个独立
        实例，结束/取消/失败后停止，不跨 Run 复用）：拉起成功后，无论本轮
        走向哪个终态（达标/未达标/无法判定/报告缺失/调用失败/取消），
        ``finally`` 集中停止本 Run 实例且恰好一次；取消级联
        （``stop_runs_for_session``）已覆盖本 handle 的路径不再重复停止。
        已取得 completed 评测结论且进入修正路径时，先停止待测实例再派发修正
        Agent（Run 结束即停止，不保留到修正结束）。

        反问（WAITING_INPUT）选型：**保留并关联**——实例保持存活，Run 句柄
        经 ``host.retain_evaluation_run`` 按 Session 登记（与 clarify 路由同
        生命周期），续答经 FEAT-003 clarify 路由回到 Evaluation 原 A2A Task
        时待测入口仍可用；续答终态（完成/失败/中断）由答轮
        ``release_evaluation_run`` 停止，取消与 Session 清理由级联
        ``stop_runs_for_session`` 覆盖并移除登记。重启恢复语义：句柄与登记
        均为内存态，进程重启后明确失效——停止请求对未知句柄如实返回 False，
        续答依赖的待测入口失效由 Evaluation 侧如实报错，不伪装存活。

        达标门禁：PASSED 结论必须伴随有效报告引用（``report_locator`` 非空），
        否则按评估材料不完整处理，不视为成功（VER-003/005）。
        """
        nonlocal current_step
        current_step = "decision:evaluate"
        state_before_evaluation = host.sessions.get(session_key)
        pending_attribution = (
            state_before_evaluation.evaluation_attribution if state_before_evaluation is not None else None
        )
        previous_candidate = (
            state_before_evaluation.best_candidate_artifact if state_before_evaluation is not None else None
        )
        has_unassigned_attribution = (
            pending_attribution is not None
            and pending_attribution.categories
            and pending_attribution.related_agent is None
        )
        candidate_repeats_previous = (
            previous_candidate is not None
            and previous_candidate.kind == action.artifact_ref.kind
            and previous_candidate.locator == action.artifact_ref.locator
        )
        if has_unassigned_attribution and candidate_repeats_previous:
            # 已有结构化错误证据但尚未选择修正对象时，不允许对同一候选
            # 直接重复评测。回到动态决策，让 Orchestrator 先选择专业 Agent
            # 验证修正假设；新候选产物仍可正常进入评测。
            return None
        trusted_material_refs = _current_user_material_refs(query, action.material_refs)
        blocked = await _alignment_gate_before_build(trusted_material_refs)
        if blocked is not None:
            return blocked
        if (
            _effective_catalog_alignment_status(
                turn_agent_results,
                state=host.sessions.get(session_key),
                workspace_root=workspace_root,
                preferred_material_refs=trusted_material_refs,
            )
            == "affected"
        ):
            return None
        # Decision Engine 只能复述用户本轮实际写出的引用，不能把模型生成的
        # 合法形状路径提升为用户材料。运行控制派生的 artifact 引用同样不走
        # 此入口，避免内部产物污染用户材料。
        registered = await host.register_provided_materials(session_key, session_generation, trusted_material_refs)
        if not registered:
            return await _cancel()
        artifact = action.artifact_ref
        run_id = f"eval-{uuid.uuid4().hex[:12]}"
        try:
            launch = await host.run_control.launch_for_evaluation(
                workspace_root=workspace_root,
                session_id=session_key,
                evaluation_run_id=run_id,
                artifact_path=artifact.locator,
            )
        except RunControlLaunchError as exc:
            return await _finish(
                f"待测实例拉起失败（{exc.phase}）；本轮未产生评测结论，如实结束。",
                error_code=exc.detail.code,
            )
        handle_id = launch.handle_id
        # 取消级联已停止本 handle 的路径置位，避免 finally 重复清理；
        # handle_released 标记"已提前停止"或"反问保留"（均不再需要 finally 停止）。
        cascade_stopped = False
        handle_released = False
        stop_reason = StopReason.COMPLETED
        try:
            goal = action.goal.strip() or f"评测待测产物 {artifact.locator}（Run {run_id}）"
            # FEAT-004（DF-01 修复）：评测转交携带符合 FEAT-002 契约的
            # ``evaluation_task`` 结构化输入（从工作上下文组装；缺材料不伪造，
            # Evaluation 校验反问经既有 clarify 链路转达）。
            evaluation_task = assemble_evaluation_task(
                host.sessions.get(session_key),
                artifact_ref=artifact,
                target_endpoint=launch.a2a_rpc_url,
                agent_app_endpoint=launch.app_base_url,
                preferred_material_refs=trusted_material_refs,
                workspace_root=workspace_root,
                acceptance_rules=action.acceptance_rules,
                switches=action.switches,
            )
            try:
                event = await host.dispatch_downstream(
                    session_key=session_key,
                    session_generation=session_generation,
                    agent_id=AGENT_ID_EVALUATION,
                    goal=goal,
                    material_refs=[artifact],
                    stage=current_step,
                    workspace_root=str(workspace_root),
                    cancel_event=cancel_event,
                    emit=emit,
                    extra_metadata={
                        "evaluation_run_id": run_id,
                        "launched_entry": {
                            "a2a_rpc_url": launch.a2a_rpc_url,
                            "app_base_url": launch.app_base_url,
                        },
                        "evaluation_task": evaluation_task,
                    },
                )
            except DispatchSuppressedError:
                # 取消发生在拉起之后、派发之前：级联未运行，finally 停止本实例。
                stop_reason = StopReason.CANCELLED
                return await _cancel()
            except DownstreamError as exc:
                stop_reason = StopReason.CALL_ERROR
                return await _finish(
                    f"Evaluation 调用未完成（{exc.detail.code}）；不视为成功，本轮结束。",
                    error_code=exc.detail.code,
                )
            if event.state is DownstreamState.CANCELLED:
                # dispatch 内部取消级联（stop_runs_for_session）已覆盖本 handle。
                cascade_stopped = True
                execution["stopped_by_cancel"] = True
                return LoopOutcome(kind="cancelled", reply="评测任务已取消。", decisions=decisions)
            if event.state is DownstreamState.WAITING_INPUT:
                # 反问：保留实例并登记 Run 关联（finally 不再停止）；续答终态/
                # 清理由答轮释放，取消由级联覆盖（见 docstring）。
                # 登记与反问路由写入共享同一代际复检（临界区在 host 侧）：
                # 代际已推进（Session 已清理）则拒绝登记并就地停止实例，不残留。
                retained = RetainedEvaluationRun(
                    handle_id=handle_id,
                    artifact_locator=artifact.locator,
                    evaluation_run_id=run_id,
                )
                registered = await host.retain_evaluation_run(
                    session_key, retained, expected_generation=session_generation
                )
                handle_released = True
                if not registered:
                    await host.run_control.stop_run(handle_id, reason=StopReason.CANCELLED)
                    return LoopOutcome(
                        kind="cancelled",
                        reply="会话已清理，本轮编排结束。",
                        decisions=decisions,
                    )
                return LoopOutcome(
                    kind="waiting",
                    reply="Evaluation 请求补充信息：\n" + _waiting_text(event),
                    decisions=decisions,
                )

            # 完成终态：与 Evaluation 续答共享同一结论解析/写回/预算/重路由
            # 入口（process_evaluation_terminal），不存在第二套评测规则。
            async def _finalize(reply: str) -> bool:
                written = await host.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
                if not written:
                    execution["dropped_after_session_clear"] = True
                return written

            async def _release() -> None:
                nonlocal handle_released
                await host.run_control.stop_run(handle_id, reason=StopReason.COMPLETED)
                handle_released = True

            outcome = await process_evaluation_terminal(
                host,
                session_key=session_key,
                session_generation=session_generation,
                event=event,
                artifact=artifact,
                workspace_root=workspace_root,
                cancel_event=cancel_event,
                emit=emit,
                execution=execution,
                finalize=_finalize,
                release_run=_release,
            )
            if outcome.kind in {
                "correction-dispatched",
                "correction-decision-ready",
            }:
                # 修正完成：回到循环再决策（重新评估由决策引擎驱动）。
                return None
            if outcome.kind == "finished":
                execution["completed"] = True
            if outcome.kind == "cancelled":
                execution["stopped_by_cancel"] = True
            return LoopOutcome(
                kind=outcome.kind,
                reply=outcome.reply,
                passed=outcome.passed,
                error_code=outcome.error_code,
                decisions=decisions,
            )
        finally:
            if not cascade_stopped and not handle_released:
                # 集中清理：本 Run 实例恰好停止一次（句柄按 Run 独立，不影响
                # 其它 Run）；停止失败不上抛（bridge 如实返回 False）。
                await host.run_control.stop_run(handle_id, reason=stop_reason)

    try:
        while True:
            if cancel_event.is_set():
                return await _cancel()
            if step_count >= max_steps:
                return await _finish(
                    "本轮决策步数已达上限（"
                    f"orchestrator.decision_step_budget_exceeded，{max_steps} 步）；"
                    "如实结束，可拆分任务后重试。",
                    error_code="orchestrator.decision_step_budget_exceeded",
                )
            state = host.sessions.get(session_key)
            if state is None:
                return await _finish(
                    "会话状态不可用，本轮如实结束。",
                    error_code="orchestrator.decision_state_missing",
                )
            context = build_working_context(state, latest_query=query)
            # 注入本轮已执行动作序列（瞬态），决策层据此避免重复同一操作。
            context = context.model_copy(
                update={
                    "turn_actions": tuple(f"{item['kind']}:{item['target']}" for item in decisions),
                    "turn_agent_results": tuple(turn_agent_results),
                }
            )
            try:
                action = await engine.decide(context)
            except InvalidDecisionOutputError as exc:
                return await _finish(
                    f"决策输出非法（{exc.detail.code}），已显式拒绝；本轮结束，可补充说明后重试。",
                    error_code=exc.detail.code,
                )
            except DecisionScriptExhaustedError as exc:
                return await _finish(
                    "决策引擎无可用决策（规则脚本耗尽），本轮如实结束。",
                    error_code=exc.detail.code,
                )
            decisions.append(
                {
                    "kind": action.kind.value,
                    "target": action.target_agent or "",
                    "reason": action.reason[:200],
                }
            )
            step_count += 1
            signature = (action.kind.value, action.target_agent or "")
            current_results = _results_signature()
            # 同一动作且结果集合未变化才算无进展；多步操作（start→continue→accept）
            # 每步产生新结果时会正常重置计数。
            if signature == last_signature and current_results == last_results:
                repeat_no_progress += 1
                if repeat_no_progress >= max_repeat:
                    return await _finish(
                        "同一下游动作连续无进展（"
                        f"orchestrator.decision_no_progress，{signature[1] or signature[0]} "
                        f"连续 {repeat_no_progress + 1} 次）；如实结束，请检查后重试。",
                        error_code="orchestrator.decision_no_progress",
                    )
            else:
                repeat_no_progress = 0
            if action.target_agent == AGENT_ID_DATA_FACTORY and action.lineage_operation is not None:
                state_key = (signature, _lineage_results_signature())
                seen_count = seen_no_progress_states.get(state_key, 0) + 1
                seen_no_progress_states[state_key] = seen_count
                if seen_count > max_repeat:
                    return await _finish(
                        "目录—数据操作回到此前相同结果，未产生可验证进展（"
                        "orchestrator.decision_no_progress，data-factory "
                        f"相同状态出现 {seen_count} 次）；如实结束，请检查后重试。",
                        error_code="orchestrator.decision_no_progress",
                    )
            last_signature = signature
            last_results = current_results
            if action.kind is NextActionKind.CALL_AGENT:
                outcome = await _execute_call_agent(action)
                if outcome is not None:
                    return outcome
                continue
            if action.kind is NextActionKind.LAUNCH_FOR_EVALUATION:
                outcome = await _execute_evaluation_round(action)
                if outcome is not None:
                    return outcome
                continue
            if action.kind is NextActionKind.ASK_USER:
                forwarded = await host.request_user_input(
                    session_key,
                    list(action.questions),
                    at_step=current_step,
                    expected_generation=session_generation,
                )
                if not forwarded:
                    execution["dropped_after_session_clear"] = True
                return LoopOutcome(
                    kind="waiting",
                    reply="需要用户补充信息：\n" + "\n".join(f"- {item.question}" for item in action.questions),
                    decisions=decisions,
                )
            # FINISH_TURN：结束本轮（reply 为必填结论；passed 如实标注）。
            return await _finish(action.reply, passed=action.passed)
    except asyncio.CancelledError:
        # 执行任务被取消：如实标记，不再等 I/O（同 FEAT-001 崩溃恢复语义）。
        execution["stopped_by_cancel"] = True
        raise
