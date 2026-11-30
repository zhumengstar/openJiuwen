# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Solver plugin HTTP endpoints.

* candidate results backing the chat solver card (owner-scoped history);
* workspace binding administration (owner or global admin): list, register
  and disable immutable binding revisions;
* workspace readiness (any member), computed from local state only.
"""

from __future__ import annotations

from collections.abc import Mapping
import logging
import re
from typing import Any
import uuid

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse

from plugin_api.http import get_current_user, read_json_object
from plugin_api.http import require_workspace_id, require_workspace_owner_or_admin_id, run_in_runtime_pool
from solver_coordination.bindings import (
    DEPLOYMENT_DEFAULT_REVISION_PREFIX,
    UNCONFIGURED_BINDING_SENTINEL,
    BindingContractError,
    SolverBindingRevision,
)
from solver_coordination.canonical import sha256_digest
from solver_coordination.candidate_results import CandidateResultsArtifact
from solver_coordination.contracts import SolverContractError
from solver_coordination.errors import ArtifactPersistError, error_payload
from solver_coordination.job_store import (
    MAX_DISABLE_REASON_LENGTH,
    JobStoreConflict,
    JobStoreError,
)
from solver_coordination.readiness import (
    invalidate_service_readiness,
    service_workspace_readiness,
)

logger = logging.getLogger(__name__)

_BINDING_REVISION_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
# Every configuration field except ``enabled``, which the server sets.
_REGISTRATION_FIELDS = frozenset(
    {
        "endpoint",
        "connector_type",
        "service_api_version",
        "service_credential_ref",
        "capability_fingerprint",
        "allowed_families",
        "neutral_limits",
        "execution_profile_ref",
    }
)
_OPTIONAL_REGISTRATION_FIELDS = frozenset({"binding_revision_id", "execution_profile_ref"})


solver_coordination_public_router = APIRouter(
    prefix="/api/solver",
)


def _response(payload: Mapping[str, object] | list[object], status_code: int = 200):
    return JSONResponse(content=payload, status_code=status_code)


def _coordination_service(request: Request):
    services = getattr(request.app.state, "services", {})
    return services.get("SOLVER_COORDINATION_SERVICE") if isinstance(services, Mapping) else None


def _solver_history_scope(request: Request):
    user = get_current_user()
    owner_id = str(getattr(user, "username", "") or "").strip()
    if not owner_id:
        return None, None, _response({"error": "Unauthorized"}, 401)
    service = _coordination_service(request)
    if service is None or getattr(service, "store", None) is None:
        return None, None, _response(error_payload("solver_unavailable"), 503)
    return owner_id, service, None


@solver_coordination_public_router.get(
    "/history/{job_id}/candidate-results"
)
async def get_solver_history_candidate_results_api(
    request: Request,
    job_id: str,
    workspace_id: str = Depends(require_workspace_id),
):
    """Return one verifier-backed candidate presentation artifact."""
    owner_id, service, failure = _solver_history_scope(request)
    if failure is not None:
        return failure
    return await run_in_runtime_pool(
        request,
        "short_io",
        _solver_history_candidate_results_response,
        service=service,
        workspace_id=workspace_id,
        owner_id=owner_id,
        job_id=job_id,
    )


def _solver_history_candidate_results_response(
    *,
    service,
    workspace_id: str,
    owner_id: str,
    job_id: str,
):
    try:
        job = service.store.get_job(
            job_id, workspace_id=workspace_id, owner_id=owner_id
        )
        if job is None:
            return _response(error_payload("run_not_found"), 404)
        if job.get("status") != "completed":
            return _response(error_payload("solver_result_rejected"), 409)

        events = service.store.read_events(
            job_id, workspace_id=workspace_id, owner_id=owner_id
        )
        authoritative = None
        for event in reversed(events):
            if event.get("event_type") != "solver.result.authoritative":
                continue
            event_payload = event.get("payload")
            if not isinstance(event_payload, Mapping):
                continue
            if event_payload.get("authoritative") is not True:
                continue
            if event_payload.get("job_id") == job_id:
                authoritative = event_payload
                break
        if authoritative is None:
            return _response(error_payload("solver_result_rejected"), 409)

        artifact_ref = authoritative.get("candidate_results_artifact_ref")
        artifact_digest = authoritative.get("candidate_results_artifact_digest")
        if artifact_ref is None and artifact_digest is None:
            return _response(error_payload("candidate_not_found"), 404)
        if not isinstance(artifact_ref, str) or not artifact_ref.strip():
            return _response(error_payload("candidate_digest_mismatch"), 409)
        if not isinstance(artifact_digest, str) or not artifact_digest.strip():
            return _response(error_payload("candidate_digest_mismatch"), 409)

        matching_artifacts = []
        artifacts = service.store.list_artifacts(
            job_id, workspace_id=workspace_id, owner_id=owner_id
        )
        for artifact in artifacts:
            if artifact.get("artifact_type") != "candidate_results":
                continue
            if artifact.get("artifact_ref") == artifact_ref:
                matching_artifacts.append(artifact)
        if (
            len(matching_artifacts) != 1
            or matching_artifacts[0].get("artifact_digest") != artifact_digest
        ):
            return _response(error_payload("candidate_digest_mismatch"), 409)

        artifact_reader = getattr(service.artifact_store, "get", None)
        if not callable(artifact_reader):
            return _response(error_payload("artifact_persist_failed"), 503)
        payload = artifact_reader(artifact_ref)
        if not isinstance(payload, Mapping) or sha256_digest(payload) != artifact_digest:
            return _response(error_payload("candidate_digest_mismatch"), 409)
        artifact = CandidateResultsArtifact.from_dict(payload)
        if (
            artifact.digest != artifact_digest
            or artifact.problem_digest != authoritative.get("problem_digest")
            or artifact.problem_digest != job.get("problem_digest")
        ):
            return _response(error_payload("candidate_digest_mismatch"), 409)
        return _response(artifact.to_dict(), 200)
    except SolverContractError:
        return _response(error_payload("candidate_digest_mismatch"), 409)
    except (ArtifactPersistError, OSError):
        return _response(error_payload("artifact_persist_failed"), 503)
    except JobStoreError:
        return _response(error_payload("artifact_persist_failed"), 503)
    except (TypeError, ValueError):
        return _response(error_payload("candidate_digest_mismatch"), 409)


def _binding_service(request: Request):
    service = _coordination_service(request)
    store = getattr(service, "store", None)
    if not callable(getattr(store, "list_binding_revisions", None)):
        return None
    return service


def _current_actor() -> str:
    return str(getattr(get_current_user(), "username", "") or "").strip()


def _binding_view(row: Mapping[str, Any]) -> dict[str, Any]:
    """Administrator view of one revision: configuration, never a secret.

    A revision stores only an opaque credential reference; the secret itself
    lives in the deployment environment and is never part of a row.
    """

    configuration = row.get("configuration")
    configured_off = isinstance(configuration, Mapping) and configuration.get("enabled") is False
    disabled = row.get("disabled_at") is not None or configured_off
    return {
        "binding_revision_id": row.get("binding_revision_id"),
        "status": "disabled" if disabled else "enabled",
        "configuration_digest": row.get("configuration_digest"),
        "created_at": row.get("created_at"),
        "registered_by": row.get("registered_by"),
        "disabled_at": row.get("disabled_at"),
        "disabled_by": row.get("disabled_by"),
        "disabled_reason": row.get("disabled_reason"),
        "configuration": dict(configuration) if isinstance(configuration, Mapping) else None,
    }


def _readiness_view(service, workspace_id: str) -> dict[str, Any]:
    state = service_workspace_readiness(service, workspace_id)
    return {"ready": state.ready, "code": state.code or None}


def _registration_configuration(payload: Mapping[str, Any]) -> tuple[str, dict[str, Any]]:
    """Split a registration body into the revision id and a full configuration."""

    unknown = set(payload) - _REGISTRATION_FIELDS - {"binding_revision_id"}
    missing = _REGISTRATION_FIELDS - _OPTIONAL_REGISTRATION_FIELDS - set(payload)
    if unknown or missing:
        raise BindingContractError("binding configuration fields are invalid")
    revision = payload.get("binding_revision_id")
    if revision is None:
        revision = "sbr_{}".format(uuid.uuid4().hex)
    elif not isinstance(revision, str) or not _BINDING_REVISION_ID_RE.fullmatch(revision):
        raise BindingContractError("binding_revision_id is invalid")
    # Rows under the deployment-default prefix are ignored by selection, so an
    # administrator revision there would silently never be used.
    if revision == UNCONFIGURED_BINDING_SENTINEL or revision.startswith(DEPLOYMENT_DEFAULT_REVISION_PREFIX):
        raise BindingContractError("binding_revision_id is reserved")
    configuration = {name: payload.get(name) for name in _REGISTRATION_FIELDS}
    configuration["enabled"] = True
    return revision, configuration


def _disable_reason(payload: Mapping[str, Any]) -> str | None:
    if set(payload) - {"reason"}:
        raise BindingContractError("disable request fields are invalid")
    reason = payload.get("reason")
    if reason is None:
        return None
    if not isinstance(reason, str) or len(reason) > MAX_DISABLE_REASON_LENGTH:
        raise BindingContractError("reason must be a string of at most 200 characters")
    return reason.strip() or None


@solver_coordination_public_router.get("/bindings")
async def list_solver_bindings_api(
    request: Request,
    workspace_id: str = Depends(require_workspace_owner_or_admin_id),
):
    """List the binding revisions of the workspace, disabled ones included."""
    service = _binding_service(request)
    if service is None:
        return _response(error_payload("solver_unavailable"), 503)
    return await run_in_runtime_pool(
        request,
        "short_io",
        _list_bindings_response,
        service=service,
        workspace_id=workspace_id,
    )


def _list_bindings_response(*, service, workspace_id: str):
    try:
        rows = service.store.list_binding_revisions(workspace_id=workspace_id)
    except JobStoreError:
        return _response(error_payload("solver_unavailable"), 503)
    return _response(
        {
            "bindings": [_binding_view(row) for row in rows],
            "readiness": _readiness_view(service, workspace_id),
        },
        200,
    )


@solver_coordination_public_router.post("/bindings")
async def register_solver_binding_api(
    request: Request,
    workspace_id: str = Depends(require_workspace_owner_or_admin_id),
):
    """Register one immutable binding revision for every member of the workspace.

    Registration validates against the administrator endpoint policy only; it
    never contacts the Solver Service.  A credential reference this process
    cannot resolve is accepted and shows up in readiness.
    """
    service = _binding_service(request)
    if service is None:
        return _response(error_payload("solver_unavailable"), 503)
    actor = _current_actor()
    if not actor:
        return _response({"error": "Unauthorized"}, 401)
    payload = await read_json_object(request)
    return await run_in_runtime_pool(
        request,
        "short_io",
        _register_binding_response,
        service=service,
        workspace_id=workspace_id,
        payload=payload,
        actor=actor,
    )


def _register_binding_response(*, service, workspace_id: str, payload: Mapping[str, Any], actor: str):
    try:
        revision, configuration = _registration_configuration(payload)
        binding = SolverBindingRevision.from_configuration(
            revision_id=revision,
            workspace_id=workspace_id,
            configuration=configuration,
            endpoint_policy=getattr(service, "endpoint_policy", None),
        )
    except BindingContractError as exc:
        return _response(error_payload("solver_binding_invalid", str(exc)), 422)
    try:
        row, created = service.store.create_or_get_binding_revision(
            workspace_id=workspace_id,
            binding_revision_id=binding.revision_id,
            configuration=binding.to_configuration(),
            registered_by=actor,
        )
    except JobStoreConflict:
        return _response(
            error_payload(
                "solver_binding_conflict",
                "binding revision id is already registered with a different configuration",
            ),
            409,
        )
    except JobStoreError:
        return _response(error_payload("solver_unavailable"), 503)
    invalidate_service_readiness(service, workspace_id)
    if created:
        logger.info("Solver binding revision %s registered in workspace %s", binding.revision_id, workspace_id)
    return _response(
        {"binding": _binding_view(row), "readiness": _readiness_view(service, workspace_id)},
        201 if created else 200,
    )


@solver_coordination_public_router.post("/bindings/{binding_revision_id}/disable")
async def disable_solver_binding_api(
    request: Request,
    binding_revision_id: str,
    workspace_id: str = Depends(require_workspace_owner_or_admin_id),
):
    """Disable a revision for new runs; one-way and idempotent.

    In-flight jobs keep their frozen configuration.  To rotate an endpoint,
    register a new revision first, then disable the old one.
    """
    service = _binding_service(request)
    if service is None:
        return _response(error_payload("solver_unavailable"), 503)
    actor = _current_actor()
    if not actor:
        return _response({"error": "Unauthorized"}, 401)
    body = await request.body()
    payload = await read_json_object(request) if body.strip() else {}
    return await run_in_runtime_pool(
        request,
        "short_io",
        _disable_binding_response,
        service=service,
        workspace_id=workspace_id,
        binding_revision_id=binding_revision_id,
        payload=payload,
        actor=actor,
    )


def _disable_binding_response(
    *,
    service,
    workspace_id: str,
    binding_revision_id: str,
    payload: Mapping[str, Any],
    actor: str,
):
    try:
        reason = _disable_reason(payload)
    except BindingContractError as exc:
        return _response(error_payload("solver_binding_invalid", str(exc)), 422)
    try:
        row = service.store.disable_binding_revision(
            binding_revision_id,
            workspace_id=workspace_id,
            disabled_by=actor,
            reason=reason,
        )
    except JobStoreError:
        # BindingRevisionNotFound, or an identifier the store cannot even
        # hold: either way no such revision exists in this workspace.
        return _response(error_payload("solver_binding_not_found"), 404)
    invalidate_service_readiness(service, workspace_id)
    logger.info("Solver binding revision %s disabled in workspace %s", binding_revision_id, workspace_id)
    return _response(
        {"binding": _binding_view(row), "readiness": _readiness_view(service, workspace_id)},
        200,
    )


@solver_coordination_public_router.get("/readiness")
async def get_solver_readiness_api(
    request: Request,
    workspace_id: str = Depends(require_workspace_id),
):
    """Workspace-level solver readiness from local state (any member)."""
    return await run_in_runtime_pool(
        request,
        "short_io",
        _readiness_response,
        service=_coordination_service(request),
        workspace_id=workspace_id,
    )


def _readiness_response(*, service, workspace_id: str):
    state = service_workspace_readiness(service, workspace_id)
    return _response(
        {
            "workspace_id": workspace_id,
            "ready": state.ready,
            "code": state.code or None,
            "reason": state.reason or None,
        },
        200,
    )
