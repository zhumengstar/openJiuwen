# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Solver plugin entry point loaded by the Consumer plugin registry.

This is the only module the host names (by string).  Everything the host needs
from the solver -- tool cards, package admission and projections, the
candidate-results router and the recovery worker -- is reached through the
objects returned here.
"""

from __future__ import annotations

import logging
from collections.abc import Mapping, Sequence
from pathlib import Path
from typing import Any, Optional

logger = logging.getLogger(__name__)

SOLVER_EXECUTION_MODES = frozenset({"solver_workflow"})
# Bump whenever an admission rule changes: stored admission records of every
# package then become stale and are re-admitted at the next admission point.
SOLVER_VALIDATOR_VERSION = "solver-admission/1"
_SOLVER_MODE = "solver_workflow"
_SECURITY_CODE = "solver_package_unsafe"
_CONTRACT_INVALID_FALLBACK = "Solver contract did not pass admission"


class SolverToolProvider:
    provider_id = "solver"
    execution_modes = SOLVER_EXECUTION_MODES

    @staticmethod
    def specs_for_context(
        *,
        workspace_id: Optional[str],
        package_id: Optional[str],
        package_revision: Optional[str],
    ) -> Sequence[Any]:
        from solver_coordination.agent_tools.solver import get_solver_tool_specs_for_context

        return tuple(
            get_solver_tool_specs_for_context(
                selected_ontology_id=package_id,
                selected_ontology_version=package_revision,
                workspace_id=workspace_id,
            )
        )


class SolverPackageExtension:
    extension_id = "solver"
    execution_modes = SOLVER_EXECUTION_MODES
    summary_key = "solver_summary"
    catalog_key = "solver_catalog"
    validator_version = SOLVER_VALIDATOR_VERSION

    def admit(self, root: Path, manifest: Mapping[str, Any]) -> Any:
        """Admit a revision's solver operations one by one.

        Unsafe content (links, path escape, runtime binding data) raises
        ``PackageSecurityError``.  Contract problems mark the affected
        operations ``contract_invalid`` with ``solver_contract_invalid``;
        package-level problems mark every solver operation of the package.
        """

        from plugin_api.contracts import AdmissionIssue, AdmissionResult, PackageSecurityError
        from solver_coordination.capability_catalog import (
            SOLVER_CONTRACT_INVALID,
            SolverCapabilityScan,
            SolverContractError,
            SolverPackageSecurityError,
            scan_solver_capabilities,
        )

        try:
            scan = scan_solver_capabilities(root, manifest)
        except SolverPackageSecurityError as exc:
            raise PackageSecurityError(str(exc), code=_SECURITY_CODE) from exc
        except SolverContractError as exc:
            # Not attributable to an operation: the host applies it to all.
            scan = SolverCapabilityScan(package_issues=(str(exc),))
        issues = []
        for message in scan.package_issues:
            issues.append(
                AdmissionIssue(
                    code=SOLVER_CONTRACT_INVALID,
                    message=message,
                    operation_keys=tuple(scan.operation_keys),
                )
            )
        return AdmissionResult(
            extension_id=self.extension_id,
            validator_version=self.validator_version,
            operations=_operation_admissions(scan),
            package_issues=tuple(issues),
        )

    @staticmethod
    def operation_readiness(
        *,
        workspace_id: str,
        package_id: str,
        package_revision: str,
        admission: Any,
    ) -> Mapping[str, Any]:
        """Workspace readiness for each available operation (local state only)."""

        del package_id, package_revision
        from plugin_api.contracts import OPERATION_AVAILABLE

        available = []
        for operation in getattr(admission, "operations", ()) or ():
            if getattr(operation, "status", "") == OPERATION_AVAILABLE:
                available.append(str(operation.operation_key))
        if not available:
            return {}
        from solver_coordination.readiness import current_workspace_readiness

        readiness = current_workspace_readiness(str(workspace_id or ""))
        result = {}
        for operation_key in available:
            result[operation_key] = readiness
        return result

    def projections(
        self,
        root: Path,
        manifest: Mapping[str, Any],
        *,
        package_revision: str,
        include_summary: bool,
        include_catalog: bool,
    ) -> dict[str, list[Any]]:
        from solver_coordination.capability_catalog import (
            SolverPackageSecurityError,
            load_solver_capability_catalog,
            load_solver_summary_catalog,
            public_solver_catalog,
            public_solver_summary,
        )

        payload: dict[str, list[Any]] = {}
        try:
            if include_catalog:
                records = load_solver_capability_catalog(root, manifest, package_revision=package_revision)
                payload[self.catalog_key] = public_solver_catalog(records)
                if include_summary:
                    payload[self.summary_key] = public_solver_summary(records)
            elif include_summary:
                payload[self.summary_key] = load_solver_summary_catalog(
                    root,
                    manifest,
                    package_revision=package_revision,
                )
        except SolverPackageSecurityError:
            # Admission rejects such a revision; a package installed before the
            # plugin was enabled is shown without solver operations.
            logger.warning("Solver projections omitted: package revision %s is unsafe", package_revision)
            return {}
        return payload

    @staticmethod
    def catalog(root: Path, manifest: Mapping[str, Any], *, package_revision: str) -> list[Any]:
        """Full contracts of the available operations only.

        Their ``package_digest`` covers exactly this set, so cards, preflight
        and execution agree on every ``contract_digest``.
        """

        from solver_coordination.capability_catalog import SolverContractResolver

        return SolverContractResolver(root, manifest, package_revision=package_revision or None).load_public()

    @staticmethod
    def format_summary(entries: Any) -> list[str]:
        from solver_coordination.presentation_lines import format_solver_summary

        return format_solver_summary(entries)

    @staticmethod
    def format_catalog(entries: Any) -> list[str]:
        from solver_coordination.presentation_lines import format_solver_catalog

        return format_solver_catalog(entries)


def _operation_admissions(scan: Any) -> tuple[Any, ...]:
    from plugin_api.contracts import OPERATION_AVAILABLE, OPERATION_CONTRACT_INVALID, OperationAdmission
    from solver_coordination.capability_catalog import SOLVER_CONTRACT_INVALID

    available = set()
    for record in scan.records:
        available.add(record.operation_key)
    admissions = []
    for operation_key in scan.operation_keys:
        if operation_key in available and operation_key not in scan.invalid:
            admissions.append(
                OperationAdmission(operation_key=operation_key, execution_mode=_SOLVER_MODE, status=OPERATION_AVAILABLE)
            )
            continue
        admissions.append(
            OperationAdmission(
                operation_key=operation_key,
                execution_mode=_SOLVER_MODE,
                status=OPERATION_CONTRACT_INVALID,
                error_code=SOLVER_CONTRACT_INVALID,
                message=str(scan.invalid.get(operation_key) or _CONTRACT_INVALID_FALLBACK),
            )
        )
    return tuple(admissions)


class SolverRuntimePlugin:
    plugin_id = "solver"
    service_key = "SOLVER_COORDINATION_SERVICE"
    plugin_version = "solver-plugin/1"

    def __init__(self) -> None:
        self._tool_provider = SolverToolProvider()
        self._package_extension = SolverPackageExtension()

    def tool_providers(self) -> Sequence[Any]:
        return (self._tool_provider,)

    def package_extensions(self) -> Sequence[Any]:
        return (self._package_extension,)

    @staticmethod
    def routers() -> Sequence[Any]:
        from solver_coordination.api.routes import solver_coordination_public_router

        return (solver_coordination_public_router,)

    @staticmethod
    def build_services(*, runtime_root: Path) -> Any:
        """Validate SOLVER_* configuration and build the coordination service."""

        from solver_coordination.assembly import build_solver_coordination_service

        return build_solver_coordination_service(runtime_root=runtime_root)

    @staticmethod
    def bind_services(services: Any) -> None:
        from solver_coordination.agent_tools.solver import configure_solver_tool_service

        configure_solver_tool_service(services)

    @staticmethod
    def create_worker(services: Any) -> Any:
        from solver_coordination.assembly import SolverCoordinationRecoveryWorker

        return SolverCoordinationRecoveryWorker(services)

    @staticmethod
    def event_types() -> Sequence[Any]:
        from solver_coordination.host_contributions import SOLVER_EVENT_TYPES

        return SOLVER_EVENT_TYPES

    @staticmethod
    def prompt_fragments(context: Any) -> Sequence[Any]:
        from solver_coordination.host_contributions import solver_prompt_fragments

        return solver_prompt_fragments(context)
