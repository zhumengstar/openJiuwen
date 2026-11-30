# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Deterministic Agent termination for public solver results.

Every solver card call ends in one of three ways:

* ``authoritative_terminal``: a verified result completes the solve; the host
  pins its rendered answer for the user and lets the main agent finish the
  rest of the request (or ends the Run there when so configured);
* ``failure_terminal``: any error, cancellation or still-running Job ends the
  Run as failed with a stable error code, never as model-written text;
* ``model_recoverable``: missing or ambiguous input goes back to the model so
  it can ask the user and call the card again.
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
import json
from typing import Any

from plugin_api.tools import ToolOutcome, failure_terminal_outcome


_CODE_ALIASES = {
    "verification_runtime_failed": "verification_failed",
}
_ERROR_MESSAGES = {
    "agent_model_timeout": "模型连接超时，求解请求尚未执行。",
    "solver_unavailable": "求解服务暂不可用。",
    "solver_timed_out": "求解服务执行超时。",
    "solver_still_running": "求解仍在进行，本次请求已停止，请稍后重试。",
    "solver_capacity_exhausted": "求解并发已满，请稍后重试。",
    "solver_execution_failed": "求解执行失败。",
    "cancelled": "求解已取消。",
    "fact_snapshot_invalid": "求解所需事实快照无效。",
    "knowledge_package_solver_contract_incompatible": (
        "知识包求解器契约版本不兼容，请升级或重新导入知识包。"
    ),
    "solver_contract_drift": "求解契约已变化，本次请求已停止。",
    "solver_result_rejected": "求解结果未通过发布校验。",
    "verification_failed": "求解结果独立验证失败。",
    "input_alias_conflict": "求解输入中的等价字段存在冲突。",
    "invalid_solver_input": "求解输入无效。",
    "artifact_persist_failed": "求解结果工件保存失败。",
    "quality_requirement_not_met": "求解结果未达到要求的质量等级。",
    "solver_binding_not_configured": "当前工作区尚未登记可用的求解服务，请联系工作区管理员登记。",
    "solver_binding_ambiguous": "当前工作区登记了多个可用的求解服务，请联系工作区管理员停用多余的登记。",
    "solver_binding_incompatible": "当前工作区登记的求解服务与该操作不兼容，请联系工作区管理员。",
    "solver_credential_unavailable": "求解服务凭据不可用，请联系管理员检查凭据配置。",
    "solver_contract_invalid": "该操作的求解契约未通过校验，请联系管理员修正知识包后重新导入。",
}
_NONTERMINAL_STATUSES = {
    "accepted",
    "pending",
    "queued",
    "running",
    "submitted",
    "waiting",
    "waiting_solver",
}
_RECOVERABLE_STATUSES = {"awaiting_input"}
# Fields a protocol client (MCP) may receive as the authoritative result.
_PUBLIC_RESULT_FIELDS = frozenset(
    {
        "run_id",
        "job_id",
        "attempt_id",
        "event_seq",
        "status",
        "authoritative",
        "feasibility",
        "optimality",
        "proof_kind",
        "summary",
        "result_artifact_ref",
        "verification_evidence_ref",
        "candidate_results_artifact_ref",
        "candidate_results_artifact_digest",
        "knowledge_revision_id",
        "fact_snapshot_digest",
        "problem_digest",
    }
)


@dataclass(frozen=True)
class SolverTerminalOutcomeProjector:
    def project(self, payload: Mapping[str, Any], *, tool_name: str = "") -> ToolOutcome:
        if not isinstance(payload, Mapping):
            return self.error(
                code="solver_result_rejected",
                phase="publish",
                retryable=False,
                tool_name=tool_name,
            )
        public = {str(key): value for key, value in payload.items()}
        raw_code = str(public.get("code") or "").strip()
        if raw_code:
            public["code"] = _CODE_ALIASES.get(raw_code, raw_code)
        status = str(public.get("status") or "").strip().lower()
        if public.get("authoritative") is True:
            final_output = self._final_output(public)
            return ToolOutcome(
                content=_dump(public),
                state_updates={
                    "final_output": final_output,
                    "results": {
                        "output": final_output,
                        "solver": public,
                    },
                },
                terminal=True,
                outcome_class="authoritative_terminal",
                public_result=_public_result(public),
            )
        if status in _RECOVERABLE_STATUSES:
            return ToolOutcome(
                content=_dump(public),
                state_updates={"results": {"solver": public}},
                outcome_class="model_recoverable",
            )
        if status in _NONTERMINAL_STATUSES:
            public["status"] = "error"
            public["code"] = "solver_still_running"
            public["retryable"] = True
        elif status == "cancelled" and not public.get("code"):
            public["code"] = "cancelled"
        code = str(public.get("code") or "solver_result_rejected").strip()
        outcome = failure_terminal_outcome(
            code=code,
            message=self._failure_message(code),
            tool_name=tool_name,
            retryable=public.get("retryable") is True,
            details={key: value for key, value in public.items() if key not in {"code", "retryable"}},
        )
        outcome.state_updates["results"] = {"solver": public}
        return outcome

    def error(
        self,
        *,
        code: str,
        phase: str,
        retryable: bool,
        run_id: str = "",
        job_id: str = "",
        tool_name: str = "",
    ) -> ToolOutcome:
        payload: dict[str, Any] = {
            "status": "error",
            "code": code,
            "phase": phase,
            "retryable": retryable,
        }
        if run_id:
            payload["run_id"] = run_id
        if job_id:
            payload["job_id"] = job_id
        return self.project(payload, tool_name=tool_name)

    @staticmethod
    def _failure_message(code: str) -> str:
        return _ERROR_MESSAGES.get(code, "求解未完成，错误码：{}。".format(code))

    @staticmethod
    def _final_output(payload: Mapping[str, Any]) -> str:
        summary = payload.get("summary")
        if isinstance(summary, Mapping):
            rendered = summary.get("text")
            if isinstance(rendered, str) and rendered.strip():
                return rendered.strip()
        feasibility = str(payload.get("feasibility") or "").strip()
        if feasibility == "infeasible":
            return "求解完成：独立验证已证明当前问题不可行。"
        candidate_id = ""
        if isinstance(summary, Mapping):
            candidate_id = str(summary.get("candidate_id") or "").strip()
        suffix = " 最优候选：{}。".format(candidate_id) if candidate_id else ""
        return "求解完成，结果已通过独立验证。{}".format(suffix).strip()


def _public_result(payload: Mapping[str, Any]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in payload.items():
        if key in _PUBLIC_RESULT_FIELDS:
            result[key] = value
    return result


def _dump(payload: Mapping[str, Any]) -> str:
    return json.dumps(
        payload,
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )


__all__ = ["SolverTerminalOutcomeProjector"]
