"""Natural-language and structured entry point over the domain Agent."""

from __future__ import annotations

import json
import re
from collections.abc import Mapping, Sequence
from dataclasses import asdict, dataclass, is_dataclass
from pathlib import Path
from typing import Any, Protocol

from ..models import InputIssue
from ..service import DIAGNOSTIC_EVIDENCE_SCHEMA, IntentIngestionService


@dataclass(frozen=True, slots=True)
class AgentResponse:
    """Transport-neutral response shared by direct and Runtime calls."""

    ok: bool
    operation: str | None
    work_id: str | None
    status: str
    result: dict[str, Any] | None = None
    error: dict[str, str] | None = None

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


class CommandInterpreter(Protocol):
    """Interpret an ambiguous user request as one supported operation."""

    async def interpret(
        self,
        message: str,
        *,
        session: Any | None = None,
    ) -> dict[str, Any]:
        ...


class ReActCommandInterpreter:
    """Use a configured openJiuwen ReActAgent for ambiguous command parsing."""

    def __init__(self, react_agent: Any) -> None:
        try:
            from openjiuwen.core.single_agent import ReActAgent
        except ImportError as exc:
            raise RuntimeError("openJiuwen agent-core v0.1.16 is required") from exc
        if not isinstance(react_agent, ReActAgent):
            raise TypeError("react_agent must be an openJiuwen ReActAgent")
        self._react_agent = react_agent

    async def interpret(
        self,
        message: str,
        *,
        session: Any | None = None,
    ) -> dict[str, Any]:
        prompt = (
            "把用户请求映射为 JSON。operation 只能是 start、continue、query、"
            "result、stop、accept、revise、review_current；只输出 JSON，并保留可明确提取的 work_id。"
            "accept 表示提交新清单并立即完成首轮验收。用户请求："
            f"{message}"
        )
        raw = await self._react_agent.invoke({"query": prompt}, session=session)
        payload = _extract_json(raw)
        operation = payload.get("operation")
        if operation not in _OPERATIONS:
            raise ValueError("ReActAgent did not return a supported operation")
        return payload


class IntentIngestionAgent:
    """Expose one online entry while keeping domain behavior in the service."""

    def __init__(
        self,
        domain_agent: IntentIngestionService,
        *,
        react_agent: Any | None = None,
        command_interpreter: CommandInterpreter | None = None,
        allowed_material_roots: Sequence[str | Path] | None = None,
    ) -> None:
        self._domain = domain_agent
        if command_interpreter is None and react_agent is not None:
            command_interpreter = ReActCommandInterpreter(react_agent)
        self._react_agent = react_agent
        self._command_interpreter = command_interpreter
        self._sessions: dict[str, Any] = {}
        self._session_work_ids: dict[str, str] = {}
        self._allowed_material_roots = (
            None if allowed_material_roots is None else tuple(Path(root).resolve() for root in allowed_material_roots)
        )

    @property
    def react_agent(self) -> Any | None:
        """The configured openJiuwen ReActAgent used for natural language."""

        return self._react_agent

    @property
    def material_boundary_configured(self) -> bool:
        """Whether Runtime material paths are restricted to explicit roots."""

        return bool(self._allowed_material_roots)

    def runtime_workspace_root(self, reference: str | Path) -> Path:
        """Resolve a Runtime workspace using the configured material boundary."""

        return Path(self._material_reference(reference, "workspace_root")).resolve()

    def read_formal_result(self, reference: str) -> bytes:
        """Read a formal result for publication by a transport binding."""

        return self._domain.read_formal_result(reference)

    async def handle(
        self,
        message: str,
        attachments: Sequence[Any] | None = None,
        data: Mapping[str, Any] | None = None,
        *,
        conversation_id: str | None = None,
    ) -> AgentResponse:
        """Resolve one operation and return a safe transport-neutral response."""

        arguments = dict(data or {})
        explicit_work_id = _explicit_work_id(message)
        if not arguments.get("work_id") and explicit_work_id:
            arguments["work_id"] = explicit_work_id
        explicit_finding_id, explicit_decision = _explicit_finding_decision(message)
        has_bulk_decisions = "decisions" in arguments
        has_single_decision = "decision" in arguments
        has_single_finding = "finding_id" in arguments
        if has_bulk_decisions and any((has_single_decision, has_single_finding)):
            # 互斥契约在入口层强制：混传时显式报错，而非批量静默胜出
            raise InputIssue(
                material="decisions",
                location="request",
                reason="bulk decisions and a single finding decision are mutually exclusive",
                action="send either the decisions array or finding_id/decision, not both",
            )
        session = self._session(conversation_id)
        try:
            operation = str(arguments.get("operation") or "").strip().lower()
            if not operation:
                operation = _keyword_operation(message)
            if not operation and self._command_interpreter is not None:
                interpreted = await self._command_interpreter.interpret(
                    message,
                    session=session,
                )
                operation = str(interpreted.pop("operation"))
                for key, value in interpreted.items():
                    arguments.setdefault(key, value)
            _merge_finding_decision(
                arguments,
                explicit_finding_id=explicit_finding_id,
                explicit_decision=explicit_decision,
            )
            is_follow_up_operation = operation not in {"start", "accept"}
            has_no_work_id = not arguments.get("work_id")
            has_conversation = bool(conversation_id)
            if all((is_follow_up_operation, has_no_work_id, has_conversation)):
                arguments["work_id"] = self._session_work_ids.get(conversation_id)
            if operation not in _OPERATIONS:
                raise InputIssue(
                    material="operation",
                    location="message",
                    reason="cannot determine the requested task operation",
                    action="specify start, continue, query, result, or stop",
                )
            response = await self._dispatch(
                operation,
                message=message,
                attachments=attachments or (),
                arguments=arguments,
            )
            has_successful_response = response.ok
            has_response_work_id = bool(response.work_id)
            has_conversation = bool(conversation_id)
            if all((has_successful_response, has_response_work_id, has_conversation)):
                self._session_work_ids[conversation_id] = response.work_id
            return response
        except InputIssue as exc:
            error = exc.to_dict()
            location = str(error.get("location", ""))
            if location and Path(location).is_absolute():
                error["location"] = "request material"
            return AgentResponse(
                False,
                locals().get("operation") or None,
                _safe_work_id(arguments.get("work_id")),
                "input_required",
                error=error,
            )
        except Exception as exc:
            return AgentResponse(
                False,
                locals().get("operation") or None,
                _safe_work_id(arguments.get("work_id")),
                "integration_failed",
                error={
                    "material": "integration",
                    "location": "online_agent",
                    "reason": type(exc).__name__,
                    "action": "check Agent configuration and Runtime logs",
                },
            )

    async def clear_session(self, conversation_id: str) -> None:
        """Clear Agent conversation state without deleting the business task."""

        self._sessions.pop(conversation_id, None)
        self._session_work_ids.pop(conversation_id, None)

    def _session(self, conversation_id: str | None) -> Any | None:
        if not conversation_id:
            return None
        if conversation_id not in self._sessions:
            try:
                from openjiuwen.core.session.agent import create_agent_session
            except ImportError as exc:
                raise RuntimeError("openJiuwen agent-core v0.1.16 is required") from exc
            self._sessions[conversation_id] = create_agent_session(session_id=conversation_id)
        return self._sessions[conversation_id]

    async def _dispatch(
        self,
        operation: str,
        *,
        message: str,
        attachments: Sequence[Any],
        arguments: dict[str, Any],
    ) -> AgentResponse:
        if operation in {"start", "accept"}:
            intent_list = arguments.get("intent_list") or _intent_list_attachment(attachments)
            if not intent_list:
                raise _missing("intent_list", "attach a CSV or XLSX Intent list")
            intent_list = self._material_reference(intent_list, "intent_list")
            diagnostic_evidence = self._optional_material_reference(
                arguments.get("diagnostic_evidence"),
                "diagnostic_evidence",
            ) or self._diagnostic_attachment(attachments, intent_list)
            task = self._domain.create_task(
                intent_list,
                layer_principles=self._optional_material_reference(
                    arguments.get("layer_principles"),
                    "layer_principles",
                ),
                agent_config=self._optional_material_reference(
                    arguments.get("agent_config"),
                    "agent_config",
                ),
                diagnostic_evidence=diagnostic_evidence,
                task_description=arguments.get("task_description") or message,
            )
            if operation == "accept":
                arguments["work_id"] = task.work_id
                review = await self._domain.run_review_round(task.work_id)
                status = review.acceptance.conclusion or review.acceptance.run_status
                return _success(operation, task.work_id, status, review)
            return _success(operation, task.work_id, task.status, task)

        work_id = str(arguments.get("work_id") or "").strip()
        if not work_id:
            raise _missing("work_id", "provide the work_id returned when the task started")
        if operation == "query":
            state = self._domain.resume_task(work_id)
            return _success(operation, work_id, state.task.status, state)
        if operation == "result":
            result = self._domain.get_acceptance_result(
                work_id,
                include_report=bool(arguments.get("include_report", False)),
            )
            status = result.conclusion or result.run_status
            return _success(operation, work_id, status, result)
        if operation == "stop":
            reason = str(arguments.get("reason") or message).strip()
            state = self._domain.stop_task(work_id, reason)
            return _success(operation, work_id, state.task.status, state)
        if operation == "revise":
            raw_finding_ids = arguments.get("finding_ids")
            if raw_finding_ids is None:
                finding_ids = None
            elif isinstance(raw_finding_ids, (list, tuple)):
                finding_ids = tuple(str(item) for item in raw_finding_ids)
            else:
                raise InputIssue(
                    material="finding_ids",
                    location="request",
                    reason="finding_ids must be a list when supplied",
                    action="provide a list of current confirmed finding IDs",
                )
            result = await self._domain.revise_confirmed_findings(
                work_id,
                finding_ids=finding_ids,
            )
            status = result.review.acceptance.conclusion or result.review.acceptance.run_status
            return _success(operation, work_id, status, result)
        if operation == "review_current":
            review_targets = arguments.get("review_targets")
            if review_targets is None:
                raise _missing(
                    "review_targets",
                    "provide at least one current-catalog Intent pair and boundary rule",
                )
            review = await self._domain.run_review_round(
                work_id,
                review_targets=review_targets,
            )
            status = review.acceptance.conclusion or review.acceptance.run_status
            payload = review.to_dict()
            payload["target_reviews"] = _target_review_results(
                payload.get("feedback"),
                review_targets,
            )
            return _success(operation, work_id, status, payload)

        # 裁决登记必须先于清单重摄判定：编排层每次调用都会携带当前清单的
        # 材料引用，若先判 intent_list，携带 decision 的调用会被静默吞成
        # 一次重新摄入——真机走查（2026-08-27）中 confirm 连续触发
        # v002→v005 版本推进，旧版本上的裁决全部作废。
        bulk_decisions = arguments.get("decisions")
        if bulk_decisions is not None:
            if not isinstance(bulk_decisions, list) or not all(isinstance(item, dict) for item in bulk_decisions):
                raise InputIssue(
                    material="decisions",
                    location="request",
                    reason="decisions must be a list of {finding_id, decision} objects",
                    action="provide one object per finding with finding_id and decision",
                )
            state = await self._domain.record_decisions(
                work_id,
                decisions=bulk_decisions,
                fallback_note=message,
            )
            payload = _serialize(state)
            if state.decisions:
                payload["decision_registered"] = state.decisions[-1].to_dict()
            return _success(operation, work_id, state.task.status, payload)
        decision = arguments.get("decision")
        if decision:
            state = await self._domain.record_decision(
                work_id,
                decision=str(decision),
                note=str(arguments.get("note") or message),
                finding_id=arguments.get("finding_id"),
            )
            payload = _serialize(state)
            if state.decisions:
                payload["decision_registered"] = state.decisions[-1].to_dict()
            return _success(operation, work_id, state.task.status, payload)
        intent_list = arguments.get("intent_list") or _intent_list_attachment(attachments)
        if intent_list:
            intent_list = self._material_reference(intent_list, "intent_list")
            diagnostic_evidence = self._optional_material_reference(
                arguments.get("diagnostic_evidence"),
                "diagnostic_evidence",
            ) or self._diagnostic_attachment(attachments, intent_list)
            review = await self._domain.run_revision_round(
                work_id,
                intent_list,
                layer_principles=self._optional_material_reference(
                    arguments.get("layer_principles"),
                    "layer_principles",
                ),
                agent_config=self._optional_material_reference(
                    arguments.get("agent_config"),
                    "agent_config",
                ),
                diagnostic_evidence=diagnostic_evidence,
                confirm_baseline_change=bool(arguments.get("confirm_baseline_change", False)),
            )
            status = review.acceptance.conclusion or review.acceptance.run_status
            return _success(operation, work_id, status, review)
        state = self._domain.resume_task(work_id)
        return _success(operation, work_id, state.task.status, state)

    def _optional_material_reference(
        self,
        value: Any,
        material: str,
    ) -> str | None:
        if value is None:
            return None
        return self._material_reference(value, material)

    def _diagnostic_attachment(
        self,
        attachments: Sequence[Any],
        intent_list: str,
    ) -> str | None:
        """Find one schema-marked diagnostic file without filename guessing."""

        matches: list[str] = []
        for item in attachments:
            value = _attachment_reference(item)
            if value is None:
                continue
            reference = self._material_reference(value, "diagnostic_evidence")
            if reference == intent_list or not _has_diagnostic_schema(reference):
                continue
            matches.append(reference)
        if len(matches) > 1:
            raise InputIssue(
                material="diagnostic_evidence",
                location="request attachments",
                reason="multiple diagnostic evidence files were supplied",
                action="provide one diagnostic evidence file per review round",
            )
        return matches[0] if matches else None

    def _material_reference(self, value: Any, material: str) -> str:
        path = Path(str(value))
        if self._allowed_material_roots is None:
            return str(path)
        resolved = path.resolve()
        if not any(resolved == root or root in resolved.parents for root in self._allowed_material_roots):
            raise InputIssue(
                material=material,
                location="request attachment",
                reason="material is outside the configured upload roots",
                action="upload the file through the configured Runtime material area",
            )
        return str(resolved)


_OPERATIONS = {
    "start",
    "continue",
    "query",
    "result",
    "stop",
    "accept",
    "revise",
    "review_current",
}
_EXPLICIT_WORK_ID_PATTERN = re.compile(
    r"(?:\bwork[_ -]?id\b|工作项(?:标识|编号)?)\s*[：:=]?\s*"
    r"([0-9a-f]{32})(?![0-9a-f])",
    re.IGNORECASE,
)
_EXPLICIT_FINDING_ID_PATTERN = re.compile(
    r"(?:\bfinding[_ -]?id\b|问题(?:标识|编号)?)\s*[：:=]?\s*"
    r"([a-z][a-z0-9_-]*-[0-9a-f]{16})(?![0-9a-f])",
    re.IGNORECASE,
)
_EXPLICIT_DECISION_PATTERN = re.compile(
    r"\bdecision\b\s*[：:=]\s*(confirm|reject)\b",
    re.IGNORECASE,
)
_KEYWORDS = (
    ("stop", ("停止", "结束任务", "stop")),
    ("result", ("验收结果", "正式结果", "结果", "result")),
    ("accept", ("验收清单", "进行验收", "帮我验收", "验收这份", "accept")),
    ("revise", ("自动修订目录", "应用已确认问题", "revise")),
    ("query", ("查询", "状态", "恢复任务", "query", "resume")),
    ("start", ("开始", "新任务", "创建任务", "start", "create")),
    ("continue", ("继续", "修订", "确认", "否定", "continue", "revise")),
)


def _keyword_operation(message: str) -> str:
    normalized = message.strip().lower()
    for operation, keywords in _KEYWORDS:
        if any(keyword in normalized for keyword in keywords):
            return operation
    return ""


def _explicit_work_id(message: str) -> str | None:
    """Extract one explicitly labelled persisted task identifier."""

    matched = _EXPLICIT_WORK_ID_PATTERN.search(message)
    return matched.group(1) if matched else None


def _explicit_finding_decision(message: str) -> tuple[str | None, str | None]:
    """Extract only an explicitly labelled finding decision contract."""

    finding = _EXPLICIT_FINDING_ID_PATTERN.search(message)
    decision = _EXPLICIT_DECISION_PATTERN.search(message)
    if finding is None or decision is None:
        return None, None
    return finding.group(1), decision.group(1).lower()


def _merge_finding_decision(
    arguments: dict[str, Any],
    *,
    explicit_finding_id: str | None,
    explicit_decision: str | None,
) -> None:
    """Keep confirm/reject finding decisions atomic; preserve unbound notes."""

    has_structured_field = "finding_id" in arguments or "decision" in arguments
    finding_id = str(arguments.get("finding_id") or "").strip()
    decision = str(arguments.get("decision") or "").strip()
    if has_structured_field:
        if decision == "note":
            if finding_id:
                raise InputIssue(
                    material="finding_decision",
                    location="request",
                    reason="note must not be bound to a finding_id",
                    action="omit finding_id when adding a supplemental note",
                )
            return
        if not finding_id or not decision:
            raise InputIssue(
                material="finding_decision",
                location="request",
                reason="finding_id and confirm/reject decision must be supplied together",
                action=("provide both structured fields, use an unbound note, or omit both to use labelled text"),
            )
        return
    if explicit_finding_id and explicit_decision:
        arguments["finding_id"] = explicit_finding_id
        arguments["decision"] = explicit_decision


def _intent_list_attachment(attachments: Sequence[Any]) -> str | None:
    """Select one supported Intent list without relying on attachment order."""

    matches: list[str] = []
    for item in attachments:
        reference = _attachment_reference(item)
        if reference is None:
            continue
        if Path(reference).suffix.lower() in {".csv", ".xlsx"}:
            matches.append(reference)
    if len(matches) > 1:
        raise InputIssue(
            material="intent_list",
            location="request attachments",
            reason="multiple Intent list files were supplied",
            action="provide one CSV or XLSX Intent list per review round",
        )
    return matches[0] if matches else None


def _attachment_reference(item: Any) -> str | None:
    if isinstance(item, (str, Path)):
        return str(item)
    if isinstance(item, Mapping):
        value = item.get("path") or item.get("reference")
        return None if value is None else str(value)
    return None


def _has_diagnostic_schema(reference: str) -> bool:
    path = Path(reference)
    if path.suffix.lower() != ".json" or not path.is_file():
        return False
    try:
        payload = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return False
    return isinstance(payload, dict) and payload.get("schema") == DIAGNOSTIC_EVIDENCE_SCHEMA


def _missing(material: str, action: str) -> InputIssue:
    return InputIssue(material, "request", f"{material} is required", action)


def _safe_work_id(value: Any) -> str | None:
    text = "" if value is None else str(value)
    return text if len(text) == 32 and text.isalnum() else None


def _success(
    operation: str,
    work_id: str,
    status: str,
    value: Any,
) -> AgentResponse:
    payload = _serialize(value)
    if operation in {"query", "continue"} and isinstance(payload.get("review_rounds"), (list, tuple)):
        payload = _latest_review_only(payload)
    return AgentResponse(
        True,
        operation,
        work_id,
        status,
        result=_compact_review_payload(_public_payload(payload)),
    )


def _serialize(value: Any) -> dict[str, Any]:
    if hasattr(value, "to_dict"):
        return value.to_dict()
    if is_dataclass(value):
        return asdict(value)
    if isinstance(value, dict):
        return dict(value)
    raise TypeError("unsupported Agent response type")


def _public_payload(payload: dict[str, Any]) -> dict[str, Any]:
    """Remove server-local source paths from transport responses."""

    result = dict(payload)
    task = result.get("task")
    if isinstance(task, dict):
        result["task"] = _public_payload(task)
    materials = result.get("materials")
    if isinstance(materials, dict):
        safe_materials = {}
        for name, raw_details in materials.items():
            details = dict(raw_details) if isinstance(raw_details, dict) else {}
            reference = details.get("reference")
            if reference and Path(str(reference)).is_absolute():
                details["reference"] = details.get(
                    "stored_reference",
                    "uploaded-material",
                )
            safe_materials[str(name)] = details
        result["materials"] = safe_materials
    for key, value in tuple(result.items()):
        if key == "materials":
            continue
        if isinstance(value, dict):
            result[key] = _public_payload(value)
        elif isinstance(value, (list, tuple)):
            result[key] = [_public_payload(item) if isinstance(item, dict) else item for item in value]
    return result


def _latest_review_only(payload: dict[str, Any]) -> dict[str, Any]:
    """Keep state responses bounded while retaining current review evidence."""

    result = dict(payload)
    review_rounds = result.get("review_rounds")
    if isinstance(review_rounds, (list, tuple)):
        result["review_round_count"] = len(review_rounds)
        result["review_rounds"] = []
        current_rounds = list(review_rounds)
        task = result.get("task")
        if isinstance(task, dict):
            input_version = task.get("current_input_version")
            baseline = task.get("current_baseline")
            if input_version is not None and baseline is not None:
                current_rounds = []
                for item in review_rounds:
                    if not isinstance(item, dict):
                        continue
                    is_current_round = item.get("input_version") == input_version and item.get("baseline") == baseline
                    if is_current_round:
                        current_rounds.append(item)
        result["current_review_round_count"] = len(current_rounds)
        if current_rounds and isinstance(current_rounds[-1], dict):
            latest = dict(current_rounds[-1])
            latest_result = latest.pop("result", None)
            result["latest_review_round"] = latest
            if isinstance(latest_result, dict):
                for key in ("structure", "semantic", "feedback", "acceptance"):
                    if key in latest_result:
                        result[key] = latest_result[key]
    return result


def _compact_review_payload(payload: dict[str, Any]) -> dict[str, Any]:
    """Return counts and actionable findings; full evidence stays persisted."""

    result = dict(payload)
    for key in ("result", "review"):
        nested = result.get(key)
        if isinstance(nested, dict):
            result[key] = _compact_review_payload(nested)
    review_rounds = result.get("review_rounds")
    if isinstance(review_rounds, (list, tuple)):
        result["review_rounds"] = [
            _compact_review_payload(item) if isinstance(item, dict) else item for item in review_rounds
        ]

    semantic = result.get("semantic")
    feedback = result.get("feedback")
    current_decisions = _current_decisions(result)
    rejected_ids = {finding_id for finding_id, decision in current_decisions.items() if decision == "reject"}
    feedback_items = feedback.get("items") if isinstance(feedback, dict) else None
    semantic_active_count: int | None = None
    if isinstance(feedback_items, (list, tuple)):
        semantic_active_count = 0
        for item in feedback_items:
            if not isinstance(item, dict):
                continue
            finding_id = str(item.get("finding_id") or "")
            is_active_semantic_finding = all(
                (
                    finding_id.startswith("semantic-"),
                    item.get("status") != "not_conflict",
                    finding_id not in rejected_ids,
                )
            )
            if is_active_semantic_finding:
                semantic_active_count += 1
    if isinstance(semantic, dict):
        compact_semantic = dict(semantic)
        candidates = compact_semantic.get("candidates")
        findings = compact_semantic.get("findings")
        if isinstance(candidates, (list, tuple)):
            compact_semantic["candidate_count"] = len(candidates)
            compact_semantic["candidates"] = []
        if isinstance(findings, (list, tuple)):
            active_count = semantic_active_count
            if active_count is None:
                active_count = 0
                for item in findings:
                    is_active_finding = isinstance(item, dict) and item.get("status") != "not_conflict"
                    if is_active_finding:
                        active_count += 1
            compact_semantic["finding_count"] = len(findings)
            compact_semantic["active_finding_count"] = active_count
            compact_semantic["findings"] = []
        result["semantic"] = compact_semantic
    if isinstance(feedback, dict):
        compact_feedback = dict(feedback)
        items = compact_feedback.get("items")
        if isinstance(items, (list, tuple)):
            rejected_count = 0
            active_items: list[Any] = []
            omitted_not_conflict_count = 0
            for item in items:
                if not isinstance(item, dict):
                    active_items.append(_compact_feedback_item(item))
                    continue
                is_not_conflict = item.get("status") == "not_conflict"
                is_rejected = item.get("finding_id") in rejected_ids
                if is_not_conflict:
                    omitted_not_conflict_count += 1
                if is_rejected and not is_not_conflict:
                    rejected_count += 1
                if not is_not_conflict and not is_rejected:
                    active_items.append(_compact_feedback_item(item))
            compact_feedback["total_count"] = len(items)
            compact_feedback["active_count"] = len(active_items)
            compact_feedback["omitted_not_conflict_count"] = omitted_not_conflict_count
            compact_feedback["resolved_by_decision_count"] = rejected_count
            compact_feedback["items"] = active_items
        result["feedback"] = compact_feedback
    summary_source = result.get("review")
    if not isinstance(summary_source, dict):
        summary_source = result
    task = summary_source.get("task")
    acceptance = summary_source.get("acceptance")
    summary_feedback = summary_source.get("feedback")
    if isinstance(task, dict) and "current_input_version" in task:
        result["current_input_version"] = task["current_input_version"]
    if isinstance(acceptance, dict):
        result["acceptance_conclusion"] = acceptance.get("conclusion")
    if isinstance(summary_feedback, dict):
        items = summary_feedback.get("items")
        if isinstance(items, (list, tuple)):
            result["active_findings"] = [_compact_actionable_finding(item) for item in items]
    return result


def _current_decisions(payload: dict[str, Any]) -> dict[str, str]:
    """Return latest decisions bound to the payload's current task snapshot."""

    task = payload.get("task")
    decisions = payload.get("decisions")
    if not isinstance(task, dict) or not isinstance(decisions, (list, tuple)):
        return {}
    input_version = task.get("current_input_version")
    baseline = task.get("current_baseline")
    if input_version is None or baseline is None:
        return {}
    current: dict[str, str] = {}
    for item in decisions:
        if not isinstance(item, dict):
            continue
        is_current_decision = all(
            (
                item.get("input_version") == input_version,
                item.get("baseline") == baseline,
                bool(item.get("finding_id")),
                item.get("decision") != "note",
            )
        )
        if is_current_decision:
            finding_id = str(item.get("finding_id"))
            current[finding_id] = str(item.get("decision") or "")
    return current


def _compact_feedback_item(item: Any) -> Any:
    """Keep fields needed to identify, verify, and decide one finding."""

    if not isinstance(item, dict):
        return item
    compact: dict[str, Any] = {}
    for key in (
        "finding_id",
        "finding_kind",
        "status",
        "affected_intents",
        "locations",
        "evidence",
        "reason",
        "user_action_required",
    ):
        if key in item:
            compact[key] = item[key]
    suggestion = item.get("suggestion")
    if isinstance(suggestion, dict):
        compact_suggestion: dict[str, Any] = {}
        for key in ("action", "confirmation_needed"):
            if key in suggestion:
                compact_suggestion[key] = suggestion[key]
        compact["suggestion"] = compact_suggestion
    return compact


def _target_review_results(
    feedback: Any,
    review_targets: Sequence[Mapping[str, Any]],
) -> list[dict[str, Any]]:
    """Keep each requested pair's verdict visible in bounded A2A responses."""

    items = feedback.get("items") if isinstance(feedback, dict) else None
    if not isinstance(items, (list, tuple)):
        return []
    by_pair: dict[frozenset[str], dict[str, Any]] = {}
    for item in items:
        if not isinstance(item, dict):
            continue
        affected_intents = item.get("affected_intents")
        if not isinstance(affected_intents, (list, tuple)):
            continue
        pair = frozenset(str(name) for name in affected_intents)
        by_pair[pair] = item
    results: list[dict[str, Any]] = []
    for target in review_targets:
        names = target.get("intent_names")
        if not isinstance(names, (list, tuple)):
            continue
        item = by_pair.get(frozenset(str(name) for name in names))
        if item is not None:
            results.append(_compact_feedback_item(item))
    return results


def _compact_actionable_finding(item: Any) -> Any:
    """Expose the minimum fields an orchestrator needs for the next action."""

    if not isinstance(item, dict):
        return item
    compact: dict[str, Any] = {}
    for key in (
        "finding_id",
        "status",
        "affected_intents",
        "reason",
        "user_action_required",
    ):
        if key in item:
            compact[key] = item[key]
    return compact


def _extract_json(value: Any) -> dict[str, Any]:
    if isinstance(value, dict):
        if "operation" in value:
            return dict(value)
        for key in ("content", "output", "result"):
            if key in value:
                return _extract_json(value[key])
    if hasattr(value, "content"):
        return _extract_json(value.content)
    text = str(value).strip()
    if text.startswith("```"):
        text = text.strip("`").removeprefix("json").strip()
    parsed = json.loads(text)
    if not isinstance(parsed, dict):
        raise ValueError("ReActAgent response must be a JSON object")
    return parsed
