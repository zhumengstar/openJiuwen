"""Builder-session Orchestrator for Scheduling Agent adaptation."""

from __future__ import annotations

import json
import uuid
from pathlib import Path

from finance_builder_base.contracts import sanitize_public_text

from .developer import DeveloperClient
from .extension_bundle import SwarmExtensionPackager
from .models import (
    BuilderRequest,
    BuildResult,
    DelegationSummary,
    DeveloperDelegation,
    InputIssue,
    NextAction,
    ResourceRef,
    SessionStatus,
)
from .probe import HttpServiceProbe, ServiceProbe
from .security import UnsafePathError, io_path, resolved_directory


def _write_json(path: Path, value: object) -> None:
    if hasattr(value, "model_dump"):
        data = value.model_dump(mode="json")  # type: ignore[union-attr]
    else:
        data = value
    # Keep the temporary filename short so deeply nested Windows sessions stay
    # below legacy MAX_PATH limits.
    temporary = path.parent / ".write.tmp"
    temporary_io = io_path(temporary)
    temporary_io.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary_io.replace(io_path(path))


class SchedulingAgentOrchestrator:
    def __init__(
        self,
        developer: DeveloperClient,
        *,
        extension_packager: SwarmExtensionPackager | None = None,
        service_probe: ServiceProbe | None = None,
    ) -> None:
        self._developer = developer
        self._extension_packager = extension_packager or SwarmExtensionPackager()
        self._service_probe = service_probe or HttpServiceProbe()

    async def build(self, request: BuilderRequest) -> BuildResult:
        # 128-bit random identifiers in compact hexadecimal form avoid adding
        # unnecessary separators to already deep Builder workspace paths.
        session_id = uuid.uuid4().hex
        try:
            workspace = Path(request.workspace_root).resolve(strict=False)
            io_path(workspace).mkdir(parents=True, exist_ok=True)
            workspace = resolved_directory(workspace)
        except (OSError, UnsafePathError, ValueError) as exc:
            return BuildResult(
                builder_session_id=session_id,
                status=SessionStatus.FAILED,
                input_issues=[InputIssue(code="INVALID_WORKSPACE", message=sanitize_public_text(str(exc)))],
                recommended_next_action=NextAction.FIX_INPUT,
            )

        session = workspace / "sessions" / session_id
        for relative in ("delegations", "artifacts", "validation", "reports"):
            io_path(session / relative).mkdir(parents=True, exist_ok=False)
        _write_json(session / "inputs.json", request)
        self._write_state(session, session_id, SessionStatus.CREATED)

        issues = self._validate_paths(request, workspace, session)
        if issues:
            result = BuildResult(
                builder_session_id=session_id,
                status=SessionStatus.INPUT_REQUIRED,
                input_issues=issues,
                recommended_next_action=NextAction.FIX_INPUT,
            )
            return self._finish(session, result)

        if request.verify_service_connectivity:
            service_issues = await self._service_probe.probe(request)
            if service_issues:
                result = BuildResult(
                    builder_session_id=session_id,
                    status=SessionStatus.INPUT_REQUIRED,
                    input_issues=service_issues,
                    recommended_next_action=NextAction.FIX_INPUT,
                )
                return self._finish(session, result)

        delegation_id = uuid.uuid4().hex
        output = session / "artifacts" / "adapted-solution"
        delegation = DeveloperDelegation(
            builder_session_id=session_id,
            delegation_id=delegation_id,
            task_goal=request.build_goal,
            built_in_solution_ref=request.built_in_solution_ref,
            current_solution_ref=request.current_solution_ref,
            output_solution_ref=ResourceRef(uri=str(output)),
            authorized_output_root_ref=ResourceRef(uri=str(session / "artifacts")),
            schedule_contract_ref=request.schedule_contract_ref,
            identity_contract_ref=request.identity_contract_ref,
            editable_scope=request.editable_scope,
            relationship_graph_descriptor=request.relationship_graph_descriptor,
            schedule_system_descriptor=request.schedule_system_descriptor,
            business_rules=request.business_rules,
            evaluation_findings=request.evaluation_findings,
            local_validation_capability=request.local_validation_capability,
        )
        delegation_path = session / "delegations" / f"{delegation_id}.request.json"
        _write_json(delegation_path, delegation)
        self._write_state(session, session_id, SessionStatus.DEVELOPING, delegation_id)
        try:
            developer_result = await self._developer.develop(delegation)
        except Exception as exc:
            result = BuildResult(
                builder_session_id=session_id,
                status=SessionStatus.FAILED,
                risks=[sanitize_public_text(f"Developer provider failed: {type(exc).__name__}: {exc}")],
                recommended_next_action=NextAction.RETRY_DEVELOPER,
            )
            return self._finish(session, result)

        developer_result_path = session / "delegations" / f"{delegation_id}.result.json"
        _write_json(developer_result_path, developer_result)
        delegation_summary = DelegationSummary(
            delegation_id=delegation_id,
            result_ref=ResourceRef(uri=str(developer_result_path)),
            changes=developer_result.change_summary,
        )
        if developer_result.updated_solution_ref is None:
            status = SessionStatus.INPUT_REQUIRED if developer_result.input_issues else SessionStatus.FAILED
            result = BuildResult(
                builder_session_id=session_id,
                status=status,
                delegations=[delegation_summary],
                validations=developer_result.validation_summary,
                input_issues=developer_result.input_issues,
                solution_gaps=developer_result.solution_gaps,
                unverified_items=developer_result.unverified_items,
                recommended_next_action=developer_result.recommended_next_action,
            )
            return self._finish(session, result)

        validations = list(developer_result.validation_summary)
        failed_checks = [item for item in validations if not item.passed]
        status = SessionStatus.READY_FOR_EVALUATION
        risks: list[str] = []
        has_input_issues = bool(developer_result.input_issues)
        has_solution_gaps = bool(developer_result.solution_gaps)
        has_failed_checks = bool(failed_checks)
        if any((has_input_issues, has_solution_gaps, has_failed_checks)):
            status = SessionStatus.PARTIAL

        extension_bundle = None
        if not failed_checks:
            self._write_state(session, session_id, SessionStatus.VALIDATING, delegation_id)
            extension_bundle, package_validation = self._extension_packager.package(
                Path(developer_result.updated_solution_ref.uri),
                session / "artifacts" / "extension-package",
            )
            validations.append(package_validation)
            if not package_validation.passed:
                status = SessionStatus.PARTIAL
                risks.append(sanitize_public_text(package_validation.summary))

        action = developer_result.recommended_next_action
        if status == SessionStatus.READY_FOR_EVALUATION:
            action = NextAction.RUN_EVALUATION
        elif developer_result.solution_gaps:
            action = NextAction.ARCHITECTURE_REVIEW
        elif extension_bundle is None:
            action = NextAction.RETRY_DEVELOPER
        result = BuildResult(
            builder_session_id=session_id,
            status=status,
            adapted_solution_ref=developer_result.updated_solution_ref,
            extension_bundle=extension_bundle,
            delegations=[delegation_summary],
            validations=validations,
            input_issues=developer_result.input_issues,
            solution_gaps=developer_result.solution_gaps,
            unverified_items=developer_result.unverified_items,
            risks=risks,
            recommended_next_action=action,
        )
        return self._finish(session, result)

    @staticmethod
    def _validate_paths(request: BuilderRequest, workspace: Path, session: Path) -> list[InputIssue]:
        issues: list[InputIssue] = []
        refs = [("built_in_solution_ref", request.built_in_solution_ref)]
        if request.current_solution_ref:
            refs.append(("current_solution_ref", request.current_solution_ref))
        for field, ref in refs:
            try:
                path = resolved_directory(ref.uri)
                overlaps_workspace = path == workspace or path in workspace.parents
                if field == "built_in_solution_ref":
                    overlaps_workspace = overlaps_workspace or workspace in path.parents
                if overlaps_workspace:
                    raise UnsafePathError("solution input must not overlap Builder workspace")
                if path == session or session in path.parents:
                    raise UnsafePathError("solution input must not overlap Builder session")
            except (OSError, UnsafePathError, ValueError) as exc:
                issues.append(
                    InputIssue(code="INVALID_RESOURCE_REF", field=field, message=sanitize_public_text(str(exc)))
                )
        return issues

    @staticmethod
    def _write_state(
        session: Path,
        session_id: str,
        status: SessionStatus,
        delegation_id: str | None = None,
    ) -> None:
        _write_json(
            session / "session.json",
            {
                "schema_version": "1.0",
                "builder_session_id": session_id,
                "status": status.value,
                "active_delegation_id": delegation_id,
            },
        )

    @classmethod
    def _finish(cls, session: Path, result: BuildResult) -> BuildResult:
        report_path = session / "reports" / "build-result.json"
        result.report_ref = ResourceRef(uri=str(report_path))
        _write_json(report_path, result)
        cls._write_state(session, result.builder_session_id, result.status)
        return result
