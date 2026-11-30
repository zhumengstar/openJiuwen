# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Bounded public diagnostics for script argument evidence validation."""

from __future__ import annotations

import json
import re
from collections.abc import Mapping
from typing import Any

from utils.security.redaction import redact_sensitive_text


SCRIPT_ARGUMENT_VALIDATION_FAILED = "SCRIPT_ARGUMENT_VALIDATION_FAILED"
_ISSUE_CODES = frozenset({
    "ungrounded_identity",
    "invalid_generated_identifier",
    "request_field_mismatch",
    "request_item_order",
    "request_record_mismatch",
    "evidence_record_mismatch",
    "continuation_source_missing",
    "continuation_source_expired",
    "continuation_source_changed",
    "continuation_source_ambiguous",
    "continuation_argument_mismatch",
    "continuation_execution_unknown",
    "continuation_cancelled",
    "continuation_reference_invalid",
    "continuation_feature_unavailable",
    "continuation_limit_exceeded",
})
_MESSAGE = "Script arguments failed validation; the script did not run."
_PATH_PATTERN = re.compile(r"^arguments(?:\.[\w-]{1,64}|\[\d{1,6}\])*$")


def safe_script_argument_error(value: Any) -> dict[str, Any] | None:
    """Allow only our error category, field paths and correction flag across boundaries."""
    if not isinstance(value, Mapping):
        return None
    if value.get("code") != SCRIPT_ARGUMENT_VALIDATION_FAILED:
        return None
    raw_issues = value.get("issues")
    if not isinstance(raw_issues, list):
        return None
    issues = []
    for issue in raw_issues[:20]:
        if not isinstance(issue, Mapping):
            continue
        code = issue.get("code")
        if not isinstance(code, str) or code not in _ISSUE_CODES:
            continue
        path = str(issue.get("path") or "")
        if (
            len(path) > 240
            or not _PATH_PATTERN.fullmatch(path)
            or redact_sensitive_text(path) != path
        ):
            path = "arguments"
        issues.append({"code": issue["code"], "path": path})
    if not issues:
        return None
    issues = [
        {"code": code, "path": path}
        for code, path in sorted({(issue["code"], issue["path"]) for issue in issues})
    ]
    return {
        "code": SCRIPT_ARGUMENT_VALIDATION_FAILED,
        "message": _MESSAGE,
        "correctable": True,
        "issues": issues,
    }


def script_argument_error_content(issues: list[dict[str, str]], *, same_input_execution_ref: str | None = None) -> str:
    error = safe_script_argument_error({
        "code": SCRIPT_ARGUMENT_VALIDATION_FAILED,
        "issues": issues,
    })
    guidance = (
        "Correct the indicated fields using the current request, successful "
        "tool results, or server-verified continuation inputs. If a continuation source "
        "is available for an explicit same-input rerun, use rerun_script(execution_ref) "
        "instead of copying history. If a source "
        "is missing, changed, ambiguous, expired or uncertain, ask for clarification "
        "instead of repeating the same call. For changed inputs or a new task with missing identity "
        "evidence, use available request_user_interaction(type=input) to obtain the missing values, "
        "or type=approval with continuation_target and continuation_arguments to confirm the complete "
        "proposed input. A failed execution is not a completed calculation. Preserve "
        "record associations and item order. Only "
        "declared generated identifiers may use new UUID4 values. Do not "
        "claim execution or calculated results until the script succeeds."
    )
    if any(problem.get("code") == "ungrounded_identity" for problem in (error or {}).get("issues", [])):
        guidance += (
            " An ungrounded_identity value could not be grounded in the current user request or in "
            "a server-accepted source; values recalled from assistant text, tool output or other "
            "earlier requests do not count. Do not resubmit the same values. If "
            "request_user_interaction is available, ask "
            "now: type=approval with continuation_target and the complete continuation_arguments so "
            "the user can confirm them, or type=input naming the listed fields. Otherwise tell the "
            "user which listed fields need their values."
        )
    payload = {
        "ok": False,
        "error": error,
        "guidance": guidance,
    }
    if same_input_execution_ref is not None:
        payload["same_input_execution_ref"] = same_input_execution_ref
        payload["guidance"] = (
            "This execute_script call was rejected and did not run. The server found a successful "
            "execution with exactly these typed inputs. If the current user asks to rerun unchanged inputs, "
            "call rerun_script(execution_ref=same_input_execution_ref) now; do not retry execute_script or "
            "ask the user to restate unchanged inputs. Honor any required business approval. "
            "The reference is a candidate, not a user request. "
            "For changed inputs or a new task, obtain the required current evidence instead. "
            "Only a successful current-turn execution supports a new result."
        )
    return json.dumps(payload, ensure_ascii=False)


def session_input_note(provenance: Any) -> str:
    """User-facing note when identity inputs were grounded in an earlier request of the session."""
    turns = sorted({
        entry["source_turn_id"] for entry in (provenance or [])
        if isinstance(entry, Mapping) and isinstance(entry.get("source_turn_id"), int)
    })
    if not turns:
        return ""
    return "> 说明：本次计算所用的条目标识（如名称、编号）取自您在本会话第 {} 轮的提问原文，经服务端核对后使用。".format(
        "、".join(str(turn) for turn in turns)
    )


GENERIC_INCOMPLETE_NOTICE = "未完成计算：目标脚本尚未成功执行，或仍有未解决的执行错误。请确认操作和完整参数后重试。"
GENERIC_OPERATION_INCOMPLETE_NOTICE = (
    "未完成操作：目标操作尚未成功执行，或仍有未解决的执行错误。请确认操作和完整参数后重试。"
)
_ISSUE_REASONS = {
    "ungrounded_identity": "无法核验来源",
    "invalid_generated_identifier": "生成的标识格式无效",
    "request_field_mismatch": "与请求中对应条目的取值不一致",
    "request_record_mismatch": "与请求中对应条目的取值不一致",
    "evidence_record_mismatch": "混用了不同记录的取值",
    "request_item_order": "条目顺序与请求不一致",
}
_STATE_TEXT = {"failed": "执行失败", "unknown": "执行状态未知", "not_run": "尚未执行", "rejected": "未执行"}
_GROUP_PATH_PATTERN = re.compile(r"^arguments(?:\.[\w-]{1,64}|\[\])*$")
_OPERATION_NAME_PATTERN = re.compile(r"^[\w .:()（）-]{1,60}$")
_MAX_NOTICE_OPERATIONS = 3
_MAX_NOTICE_PATHS = 4


def _notice_operation(entry: Mapping) -> str:
    """Name only operations the server resolved to a bound script, never free model text."""
    if entry.get("named") is not True:
        return ""
    name = " ".join(str(entry.get("operation_key") or "").split())
    if not _OPERATION_NAME_PATTERN.fullmatch(name) or redact_sensitive_text(name) != name:
        return ""
    return name


def _notice_path(value: Any) -> str:
    path = str(value or "")
    if len(path) > 240 or not _GROUP_PATH_PATTERN.fullmatch(path) or redact_sensitive_text(path) != path:
        return ""
    # Mapping keys inside an argument may themselves be business identifiers (for
    # example a record keyed by its code); keep only segments that read as field names.
    segments = path.removeprefix("arguments").lstrip(".").split(".")
    masked = []
    for segment in segments:
        name = segment.removesuffix("[]" * segment.count("[]"))
        masked.append(segment if not any(ch.isdigit() for ch in name) else "*" + segment[len(name):])
    return ".".join(masked)


def incomplete_script_notice(summary: Any) -> str:
    """User-facing reason a script-backed answer was withheld: operations and field paths, never values."""
    return _incomplete_notice(summary, generic_notice=GENERIC_INCOMPLETE_NOTICE, prefix="未完成计算：")


def incomplete_operation_notice(summary: Any) -> str:
    """User-facing reason a bound non-script operation did not complete successfully."""
    return _incomplete_notice(
        summary,
        generic_notice=GENERIC_OPERATION_INCOMPLETE_NOTICE,
        prefix="未完成操作：",
    )


def _incomplete_notice(summary: Any, *, generic_notice: str, prefix: str) -> str:
    sentences = []
    needs_values = False
    entries = [entry for entry in (summary or []) if isinstance(entry, Mapping)]
    named = [entry for entry in entries if _notice_operation(entry)]
    for entry in named[:_MAX_NOTICE_OPERATIONS]:
        name = _notice_operation(entry)
        reasons: dict[str, list[str]] = {}
        for problem in entry.get("issues") or []:
            code = str((problem or {}).get("code") or "")
            reason = _ISSUE_REASONS.get(code) or ("续接来源不可用或已变化" if code.startswith("continuation_") else "")
            path = _notice_path((problem or {}).get("path"))
            if not reason:
                continue
            needs_values = needs_values or code == "ungrounded_identity"
            paths = reasons.setdefault(reason, [])
            if path and path not in paths:
                paths.append(path)
        if reasons:
            details = "，".join(
                "参数 {} {}".format("、".join(paths[:_MAX_NOTICE_PATHS]), reason) if paths else reason
                for reason, paths in reasons.items()
            )
            sentences.append("「{}」未执行：{}".format(name, details))
        else:
            sentences.append("「{}」{}".format(name, _STATE_TEXT.get(str(entry.get("state")), "未成功执行")))
    if not sentences:
        return generic_notice
    if len(entries) > len(sentences):
        sentences.append("另有 {} 个操作未完成".format(len(entries) - len(sentences)))
    advice = (
        "请在新消息中写明上述参数的取值（例如逐条列出要计算的条目），然后重试。"
        if needs_values else "请确认操作和完整参数后重试。"
    )
    return prefix + "；".join(sentences) + "。" + advice
