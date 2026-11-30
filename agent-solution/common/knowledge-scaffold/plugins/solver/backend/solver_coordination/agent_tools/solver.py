# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Request-scoped Solver ToolCards backed by one stable dispatcher."""

from __future__ import annotations

from collections import Counter
from collections.abc import Callable, Mapping, Sequence
from dataclasses import asdict, dataclass, is_dataclass
from hashlib import sha256
import logging
import os
from pathlib import Path
import re
from types import MappingProxyType
import unicodedata
from typing import Any, Dict, Optional, Set

from plugin_api.tools import (
    RESULT_POLICY_AUTHORITATIVE,
    ToolCaller,
    ToolContext,
    ToolOutcome,
    build_unavailable_tool,
    emit_protocol_event,
)
from solver_coordination.agent_tools.solver_terminal import SolverTerminalOutcomeProjector
from solver_coordination.canonical import json_schema_digest
from solver_coordination.host_contributions import SOLVER_EVENT_COMPONENT, SOLVER_EVENT_NAMES
from solver_coordination.readiness import (
    SOLVER_UNAVAILABLE,
    bind_readiness_service,
    service_operation_readiness,
)


logger = logging.getLogger(__name__)

_SOLVER_COORDINATION_SERVICE: Any = None
_TERMINAL_OUTCOME_PROJECTOR = SolverTerminalOutcomeProjector()

# Conservative defaults: a solver Job deadline is 300 s, so the card waits a
# little longer; at most two solver calls run at once across all Runs.
_DEFAULT_TOOL_TIMEOUT_SECONDS = 360.0
_DEFAULT_MAX_CONCURRENT_CALLS = 2
_SOLVER_EXECUTION_MODE = "solver_workflow"
_PLACEHOLDER_DESCRIPTION = (
    "Solver operation \"{label}\" (operation key: {operation}) cannot run in this workspace right now "
    "({code}). If the user asks for this operation's result, call this tool so the request ends with a "
    "clear error; never compute, estimate or approximate the result yourself."
)


_CARD_NAME_PATTERN = re.compile(r"^[A-Za-z0-9_]+$")
_FORBIDDEN_KEY_PARTS = frozenset(
    {
        "endpoint",
        "token",
        "secret",
        "password",
        "credential",
        "platform",
        "runtimebinding",
        "internalpath",
        "problemir",
    }
)
_PUBLIC_RESULT_FIELDS = frozenset(
    {
        "schema_version",
        "status",
        "code",
        "phase",
        "retryable",
        "run_id",
        "job_id",
        "attempt_id",
        "event_seq",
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
        "missing",
        "ambiguous",
        "errors",
        "questions",
    }
)
_PUBLIC_PROGRESS_FIELDS = frozenset(
    {
        "run_id",
        "job_id",
        "attempt_id",
        "event_seq",
        "phase",
        "status",
        "message",
        "elapsed_ms",
        "percent",
        "code",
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


class SolverToolCatalogError(ValueError):
    """Raised when virtual ToolCards cannot be exposed without ambiguity."""


def configure_solver_tool_service(service: Any) -> None:
    """Install the app-scoped coordination service used by virtual cards.

    Called at startup and on every service refresh; the readiness helpers
    read the same service and its cache starts empty.
    """

    global _SOLVER_COORDINATION_SERVICE
    _SOLVER_COORDINATION_SERVICE = service
    bind_readiness_service(service)


def project_solver_tool_result(result: Mapping[str, Any], *, tool_name: str = "") -> ToolOutcome:
    """Project a persisted or freshly returned Solver result identically."""

    public = {
        str(key): _thaw_json(value)
        for key, value in result.items()
        if str(key) in _PUBLIC_RESULT_FIELDS
    }
    return _TERMINAL_OUTCOME_PROJECTOR.project(public, tool_name=tool_name)


def _cancel_probe(context: Any) -> Callable[[], bool] | None:
    """Return the executor-owned cancellation check for this call, if any."""

    token = getattr(context, "cancel_token", None)
    is_set = getattr(token, "is_set", None)
    return is_set if callable(is_set) else None


def _env_positive_number(name: str, default: float) -> float:
    raw = (os.environ.get(name) or "").strip()
    if not raw:
        return default
    try:
        value = float(raw)
    except ValueError:
        logger.warning("%s is not a number; using %s", name, default)
        return default
    return value if value > 0 else default


def get_solver_tool_specs_for_context(
    *,
    selected_ontology_id: Optional[str],
    selected_ontology_version: Optional[str],
    workspace_id: Optional[str],
) -> tuple[Any, ...]:
    """Real solver cards for ready operations, same-named placeholders otherwise."""

    package_id = str(selected_ontology_id or "").strip()
    revision = str(selected_ontology_version or "").strip()
    workspace = str(workspace_id or "").strip()
    # Cards are revision-bound, so an incomplete identity yields no tools at
    # all. Name the missing part instead of letting the cards vanish without a
    # trace, because the symptom points nowhere near the cause.
    if not workspace or not package_id:
        logger.debug(
            "Solver tool cards unavailable: workspace=%r package=%r",
            workspace,
            package_id,
        )
        return ()
    if not revision:
        logger.warning(
            "Solver tool cards unavailable: package %s in workspace %s resolved no revision",
            package_id,
            workspace,
        )
        return ()
    admitted_capabilities = _admitted_public_capabilities(
        package_id=package_id,
        package_revision=revision,
        workspace_id=workspace,
    )
    capabilities = (
        admitted_capabilities
        if admitted_capabilities is not None
        else _load_public_capabilities(
            package_id=package_id,
            package_revision=revision,
            workspace_id=workspace,
        )
    )
    if not capabilities:
        logger.debug(
            "Solver tool cards unavailable: package %s@%s declares no public capabilities",
            package_id,
            revision,
        )
        return ()
    service = _SOLVER_COORDINATION_SERVICE
    dispatcher = None
    if service is not None:
        dispatcher = SolverToolDispatcher(
            service=service,
            binding_resolver=resolve_solver_tool_binding,
        )
    try:
        specs = build_solver_tool_specs(capabilities, dispatcher=dispatcher)
    except SolverToolCatalogError:
        logger.warning(
            "Solver tool cards unavailable: package %s@%s has an invalid capability catalog",
            package_id,
            revision,
            exc_info=True,
        )
        return ()
    if service is None:
        # The plugin is registered but its service is not bound (for example
        # the MCP process): end each call with a stable code instead of
        # letting the operations vanish from the tool list.
        logger.debug("Solver tool cards unavailable: coordination service not configured")
        return tuple(_placeholder_card(spec, SOLVER_UNAVAILABLE) for spec in specs)
    readiness = service_operation_readiness(
        service,
        workspace_id=workspace,
        capabilities=capabilities,
    )
    cards: list[Any] = []
    for spec in specs:
        state = readiness.get(spec.binding.operation_key)
        if state is None or state.ready:
            cards.append(spec)
        else:
            cards.append(_placeholder_card(spec, state.code or SOLVER_UNAVAILABLE))
    return tuple(cards)


def _failure_message(code: str) -> str:
    """The Chinese message the terminal projector shows for ``code``."""

    outcome = _TERMINAL_OUTCOME_PROJECTOR.error(code=code, phase="select", retryable=False)
    terminal = outcome.state_updates.get("terminal_error")
    message = terminal.get("message") if isinstance(terminal, Mapping) else None
    return str(message or "")


def _placeholder_card(spec: "SolverToolSpec", code: str) -> Any:
    """A card that keeps the real ``solve_*`` name but ends the Run with ``code``.

    Keeping the name means a card that turns unavailable between schema
    exposure and execution is still found by the executor.  It never
    delegates to the dispatcher and takes no solver concurrency slot.
    """

    binding = spec.binding
    return build_unavailable_tool(
        binding.operation_key,
        code=code,
        message=_failure_message(code),
        name=spec.name,
        execution_mode=_SOLVER_EXECUTION_MODE,
        description=_PLACEHOLDER_DESCRIPTION.format(
            label=binding.title or binding.operation_key,
            operation=binding.operation_key,
            code=code,
        ),
    )


def resolve_solver_tool_binding(
    *,
    workspace_id: str,
    package_id: str,
    package_revision: str,
    card_name: str,
) -> Optional["SolverToolBinding"]:
    admitted_capabilities = _admitted_public_capabilities(
        package_id=package_id,
        package_revision=package_revision,
        workspace_id=workspace_id,
    )
    capabilities = (
        admitted_capabilities
        if admitted_capabilities is not None
        else _load_public_capabilities(
            package_id=package_id,
            package_revision=package_revision,
            workspace_id=workspace_id,
        )
    )
    try:
        specs = build_solver_tool_specs(capabilities)
    except SolverToolCatalogError:
        return None
    matches = [spec.binding for spec in specs if spec.name == card_name]
    return matches[0] if len(matches) == 1 else None


def _admitted_public_capabilities(
    *,
    package_id: str,
    package_revision: str,
    workspace_id: str,
) -> tuple[Mapping[str, Any], ...] | None:
    from plugin_api.tools import (
        current_ontology_preflight_tool_products_for_context,
    )

    admitted = current_ontology_preflight_tool_products_for_context(
        workspace_id=workspace_id,
        ontology_id=package_id,
        ontology_version=package_revision,
    )
    if admitted is None:
        return None
    capabilities = admitted.solver_capabilities
    if not isinstance(capabilities, (list, tuple)):
        return ()
    public = tuple(
        capability
        for capability in capabilities
        if isinstance(capability, Mapping)
    )
    if len(public) != len(capabilities) or any(
        str(capability.get("package_id") or "").strip() != package_id
        or str(capability.get("package_revision") or "").strip()
        != package_revision
        for capability in public
    ):
        return ()
    # A preflight product is the private execution surface.  If a caller
    # accidentally binds the lightweight ``solver_summary`` here, fail closed
    # rather than attempting a live package read or exposing an underspecified
    # ToolCard.
    if any(
        not isinstance(capability.get("input_schema"), Mapping)
        for capability in public
    ):
        return ()
    return public


def _load_public_capabilities(
    *, package_id: str, package_revision: str, workspace_id: str
) -> list[Mapping[str, Any]]:
    """Load full ToolCard capabilities from the locked package revision.

    Root ontology context is intentionally progressive and may contain only
    ``solver_summary``.  Solver ToolCards still require the strict input
    schema, therefore this fallback path resolves the exact manifest and uses
    the package-bound full catalog loader instead of reading a model-facing
    root payload.
    """
    try:
        from plugin_api.packages import get_ontology_manifest
        from solver_coordination.capability_catalog import (
            SolverContractResolver,
        )

        ontology, error = get_ontology_manifest(
            package_id,
            version=package_revision,
            workspace_id=workspace_id,
        )
        if error or ontology is None or ontology.version != package_revision:
            return []
        manifest_path = Path(ontology.manifest_path).resolve()
        if not manifest_path.is_file() or manifest_path.is_symlink():
            return []
        import yaml

        manifest = yaml.safe_load(manifest_path.read_text(encoding="utf-8")) or {}
        if not isinstance(manifest, Mapping):
            return []
        catalog = SolverContractResolver(
            Path(ontology.ontology_dir).resolve(),
            manifest,
            package_revision=package_revision,
        ).load_public()
        return [item for item in catalog if isinstance(item, Mapping)]
    except Exception:
        return []


@dataclass(frozen=True)
class SolverToolBinding:
    card_name: str
    package_id: str
    package_revision: str
    operation_key: str
    contract_digest: str
    schema_digest: str
    input_schema: Mapping[str, Any]
    # Card wording only; never compared when re-checking a binding.
    title: str = ""
    summary: str = ""
    aliases: tuple[str, ...] = ()


@dataclass(frozen=True)
class SolverToolSpec:
    name: str
    schema: Dict[str, Any]
    binding: SolverToolBinding
    bindings: Mapping[str, SolverToolBinding]
    dispatcher: Optional["SolverToolDispatcher"] = None
    allowed_callers: Set[ToolCaller] = None  # type: ignore[assignment]
    concurrency_safe: bool = False
    max_parallelism: Optional[int] = 1
    category: str = "solver"
    # Execution policy read by the core executor.
    result_policy: str = RESULT_POLICY_AUTHORITATIVE
    offload_kind: str = "dedicated"
    timeout_seconds: float = _DEFAULT_TOOL_TIMEOUT_SECONDS
    global_concurrency_limit: int = _DEFAULT_MAX_CONCURRENT_CALLS
    concurrency_group: str = "solver"

    def __post_init__(self) -> None:
        # Sub-agents run with no owner identity and share the parent run's
        # tool-call ids, and their output is re-narrated by the parent model,
        # so an authoritative result cannot be delivered intact from there.
        object.__setattr__(self, "allowed_callers", {"main", "acp"})
        object.__setattr__(
            self,
            "timeout_seconds",
            _env_positive_number("SOLVER_TOOL_TIMEOUT_SECONDS", _DEFAULT_TOOL_TIMEOUT_SECONDS),
        )
        object.__setattr__(
            self,
            "global_concurrency_limit",
            int(_env_positive_number("SOLVER_MAX_CONCURRENT_CALLS", _DEFAULT_MAX_CONCURRENT_CALLS)),
        )

    def execute(
        self,
        *,
        args: Dict[str, Any],
        context: ToolContext,
        tool_call_id: Optional[str] = None,
        event_emitter: Optional[Callable[..., Any]] = None,
    ) -> ToolOutcome:
        del event_emitter
        if self.dispatcher is None:
            return _error_outcome(
                "solver_unavailable",
                "submit",
                True,
                run_id=str(getattr(context, "run_id", "") or ""),
                tool_name=self.name,
            )
        return self.dispatcher.dispatch(
            binding=self.binding,
            arguments=args,
            context=context,
            tool_call_id=tool_call_id,
        )


def build_solver_tool_specs(
    capabilities: Sequence[Any],
    *,
    provider_name_limit: int = 64,
    dispatcher: Optional["SolverToolDispatcher"] = None,
) -> tuple[SolverToolSpec, ...]:
    """Build one exact card per operation; a failing operation is skipped.

    An operation whose capability cannot become a strict card, or whose card
    name or key collides with another one, is logged and left out; every
    other operation of the package keeps its card.
    """

    if isinstance(provider_name_limit, bool) or provider_name_limit < 24:
        raise SolverToolCatalogError("provider tool-name limit is too small")
    candidates: list[SolverToolBinding] = []
    for item in capabilities:
        if _capability_value(item, "enabled", True) is False:
            continue
        try:
            candidates.append(_binding_from_capability(item, provider_name_limit=provider_name_limit))
        except SolverToolCatalogError as exc:
            logger.warning(
                "Solver operation %s has no card: %s",
                str(_capability_value(item, "operation_key", "") or "?"),
                exc,
            )
    bindings = _unambiguous_bindings(candidates)
    return tuple(
        SolverToolSpec(
            name=binding.card_name,
            schema=_exact_schema(binding),
            binding=binding,
            bindings=MappingProxyType({binding.operation_key: binding}),
            dispatcher=dispatcher,
        )
        for binding in bindings
    )


def _unambiguous_bindings(candidates: Sequence[SolverToolBinding]) -> tuple[SolverToolBinding, ...]:
    """Drop every operation whose card name or key is not unique (fail closed)."""

    names = Counter(binding.card_name for binding in candidates)
    keys = Counter(binding.operation_key for binding in candidates)
    kept: list[SolverToolBinding] = []
    for binding in candidates:
        if names[binding.card_name] > 1:
            logger.warning("Solver ToolCard name collision: %s", binding.card_name)
            continue
        if keys[binding.operation_key] > 1:
            logger.warning("Duplicate solver operation: %s", binding.operation_key)
            continue
        kept.append(binding)
    return tuple(kept)


def _binding_from_capability(
    capability: Any, *, provider_name_limit: int
) -> SolverToolBinding:
    package_id = _required_capability_text(capability, "package_id")
    package_revision = _required_capability_text(capability, "package_revision")
    operation_key = _required_capability_text(capability, "operation_key")
    contract_digest = _required_capability_text(capability, "contract_digest")
    digest_value = contract_digest.rsplit(":", 1)[-1].lower()
    if not re.fullmatch(r"[0-9a-f]{8,128}", digest_value):
        raise SolverToolCatalogError("contract_digest must contain a hexadecimal digest")
    raw_schema = _capability_value(capability, "input_schema")
    schema = _thaw_json(raw_schema)
    if not isinstance(schema, dict) or schema.get("type") != "object":
        raise SolverToolCatalogError("solver input schema must be an object")
    if schema.get("additionalProperties") is not False:
        raise SolverToolCatalogError(
            "solver input schema must set additionalProperties=false"
        )
    forbidden = _find_forbidden_key(schema)
    if forbidden:
        raise SolverToolCatalogError(
            "solver input schema contains forbidden runtime field: {}".format(forbidden)
        )
    card_name = _card_name(
        operation_key,
        digest_value[:8],
        provider_name_limit=provider_name_limit,
    )
    return SolverToolBinding(
        card_name=card_name,
        package_id=package_id,
        package_revision=package_revision,
        operation_key=operation_key,
        contract_digest=contract_digest,
        schema_digest=json_schema_digest(schema),
        input_schema=_freeze_json(schema),
        title=str(_capability_value(capability, "title", "") or "").strip(),
        summary=str(_capability_value(capability, "summary", "") or "").strip(),
        aliases=_card_aliases(_capability_value(capability, "aliases", ())),
    )


def _card_aliases(value: Any) -> tuple[str, ...]:
    if not isinstance(value, (list, tuple)):
        return ()
    aliases: list[str] = []
    for item in value:
        text = str(item or "").strip()
        if text:
            aliases.append(text)
    return tuple(aliases)


def _card_name(operation_key: str, digest8: str, *, provider_name_limit: int) -> str:
    normalized = unicodedata.normalize("NFKD", operation_key)
    ascii_key = normalized.encode("ascii", "ignore").decode("ascii")
    slug = re.sub(r"[^A-Za-z0-9]+", "_", ascii_key).strip("_").lower()
    if not slug:
        slug = "operation_{}".format(sha256(operation_key.encode("utf-8")).hexdigest()[:8])
    suffix = "_{}".format(digest8)
    available = provider_name_limit - len("solve_") - len(suffix)
    if available < 1:
        raise SolverToolCatalogError("provider tool-name limit is too small")
    slug = slug[:available].rstrip("_") or "operation"[:available]
    name = "solve_{}{}".format(slug, suffix)
    if len(name) > provider_name_limit or not _CARD_NAME_PATTERN.fullmatch(name):
        raise SolverToolCatalogError("solver ToolCard name is invalid")
    return name


def _exact_schema(binding: SolverToolBinding) -> Dict[str, Any]:
    return {
        "type": "function",
        "function": {
            "name": binding.card_name,
            "description": _card_description(binding),
            "parameters": _thaw_json(binding.input_schema),
        },
    }


def _card_description(binding: SolverToolBinding) -> str:
    """Describe one operation so the model can tell when this card applies."""

    label = binding.title or binding.operation_key
    parts = ["Solver operation \"{}\" (operation key: {}).".format(label, binding.operation_key)]
    if binding.summary:
        parts.append(binding.summary)
    if binding.aliases:
        parts.append("Also referred to as: {}.".format("; ".join(binding.aliases)))
    parts.append(
        "Call this tool whenever the user wants this operation's result (a plan, schedule, "
        "selection or other optimized decision). The platform solver computes the result and "
        "an independent verifier checks it; never compute, estimate or approximate the result "
        "yourself and never answer with a plan you derived manually."
    )
    parts.append(
        "Do not call it only to explain the operation or look up data; use the ontology and data "
        "tools for those. Do not call it to check, verify or evaluate a plan whose decisions are "
        "already fixed (the user's message states the chosen option for every item, or this tool "
        "already returned the plan in this conversation), even when the message calls that plan "
        "optimal: this tool chooses the decisions itself and its result ends the run, so the "
        "requested check would never run. Run the package's check operations on that plan "
        "instead. Call it again only when the user asks to re-plan or changes the inputs."
    )
    parts.append(
        "Only properties listed in the schema's required array can block execution. Omit "
        "optional properties that were not provided. If a required value is missing, ask the "
        "user for it and then call this tool."
    )
    return " ".join(parts)


@dataclass(frozen=True)
class SolverToolDispatcher:
    service: Any
    binding_resolver: Callable[..., Any]

    def dispatch(
        self,
        *,
        binding: SolverToolBinding,
        arguments: Mapping[str, Any],
        context: Any,
        tool_call_id: Optional[str],
    ) -> ToolOutcome:
        workspace_id = str(getattr(context, "workspace_id", "") or "").strip()
        owner_id = str(getattr(context, "user_id", "") or "").strip()
        run_id = str(getattr(context, "run_id", "") or "").strip()
        selected_id = str(
            getattr(context, "selected_ontology_id", "") or ""
        ).strip()
        selected_revision = str(
            getattr(context, "selected_ontology_version", "") or ""
        ).strip()
        tool_name = binding.card_name
        if not workspace_id or not owner_id or not run_id:
            return _error_outcome(
                "solver_contract_drift",
                "catalog",
                False,
                run_id=run_id,
                tool_name=tool_name,
            )
        if (
            not tool_call_id
            or selected_id != binding.package_id
            or selected_revision != binding.package_revision
        ):
            return _error_outcome(
                "solver_contract_drift",
                "catalog",
                False,
                run_id=run_id,
                tool_name=tool_name,
            )
        try:
            current = self.binding_resolver(
                workspace_id=workspace_id,
                package_id=selected_id,
                package_revision=selected_revision,
                card_name=binding.card_name,
            )
        except Exception:
            current = None
        if not _same_binding(binding, current):
            return _error_outcome(
                "solver_contract_drift",
                "resume",
                False,
                run_id=run_id,
                tool_name=tool_name,
            )

        def progress_callback(event_type: str, payload: Mapping[str, Any]) -> None:
            try:
                _emit_solver_progress(
                    context=context,
                    event_type=event_type,
                    payload=payload,
                    tool_call_id=tool_call_id,
                    tool_name=binding.card_name,
                )
            except Exception:
                # A detached stream subscriber must never change Job outcome.
                return

        try:
            result = self.service.start_or_resume(
                workspace_id=workspace_id,
                owner_id=owner_id,
                run_id=run_id,
                turn_id=int(getattr(context, "turn_id", 0) or 0),
                tool_call_id=tool_call_id,
                card_name=binding.card_name,
                package_id=binding.package_id,
                package_revision=binding.package_revision,
                operation_key=binding.operation_key,
                contract_digest=binding.contract_digest,
                schema_digest=binding.schema_digest,
                arguments=_thaw_json(arguments),
                traceparent=(
                    str(getattr(context, "traceparent", "") or "").strip() or None
                ),
                progress_callback=progress_callback,
                cancel_requested=_cancel_probe(context),
            )
        except Exception as exc:
            return _error_outcome(
                str(getattr(exc, "code", "solver_unavailable") or "solver_unavailable"),
                str(getattr(exc, "phase", "solve") or "solve"),
                bool(getattr(exc, "retryable", True)),
                run_id=run_id,
                job_id=str(getattr(exc, "job_id", "") or ""),
                tool_name=tool_name,
            )
        payload = _object_payload(result)
        if not isinstance(payload, dict) or _find_forbidden_key(payload):
            job_id = str(payload.get("job_id") or "") if isinstance(payload, dict) else ""
            return _error_outcome(
                "solver_result_rejected",
                "publish",
                False,
                run_id=run_id,
                job_id=job_id,
                tool_name=tool_name,
            )
        public = {
            str(key): _thaw_json(value)
            for key, value in payload.items()
            if str(key) in _PUBLIC_RESULT_FIELDS
        }
        return project_solver_tool_result(public, tool_name=tool_name)


def _same_binding(expected: SolverToolBinding, actual: Any) -> bool:
    if actual is None:
        return False
    fields = (
        "card_name",
        "package_id",
        "package_revision",
        "operation_key",
        "contract_digest",
        "schema_digest",
    )
    return all(
        str(getattr(actual, field, "") or "") == str(getattr(expected, field) or "")
        for field in fields
    )


def _emit_solver_progress(
    *,
    context: Any,
    event_type: str,
    payload: Mapping[str, Any],
    tool_call_id: str,
    tool_name: str,
) -> None:
    if event_type not in SOLVER_EVENT_NAMES:
        event_type = "solver.progress"
    public = {
        str(key): _thaw_json(value)
        for key, value in payload.items()
        if str(key) in _PUBLIC_PROGRESS_FIELDS
    }
    required = ("run_id", "job_id", "attempt_id", "event_seq")
    if any(key not in public for key in required):
        return
    public.update({"tool_call_id": tool_call_id, "tool_name": tool_name})
    emit_protocol_event(
        context=context,
        event_type=event_type,
        source={"node": "agent_loop", "component": SOLVER_EVENT_COMPONENT},
        payload=public,
    )
    emit_protocol_event(
        context=context,
        event_type="tool.progress",
        source={"node": "agent_loop", "component": "tool"},
        payload=public,
    )


def _error_outcome(
    code: str,
    phase: str,
    retryable: bool,
    *,
    run_id: str = "",
    job_id: str = "",
    tool_name: str = "",
) -> ToolOutcome:
    return _TERMINAL_OUTCOME_PROJECTOR.error(
        code=code,
        phase=phase,
        retryable=retryable,
        run_id=run_id,
        job_id=job_id,
        tool_name=tool_name,
    )


def _capability_value(capability: Any, field_name: str, default: Any = None) -> Any:
    if isinstance(capability, Mapping):
        return capability.get(field_name, default)
    return getattr(capability, field_name, default)


def _required_capability_text(capability: Any, field_name: str) -> str:
    value = _capability_value(capability, field_name)
    if not isinstance(value, str) or not value.strip():
        raise SolverToolCatalogError("{} is required".format(field_name))
    return value.strip()


def _object_payload(value: Any) -> Any:
    if isinstance(value, Mapping):
        return _thaw_json(value)
    to_dict = getattr(value, "to_dict", None)
    if callable(to_dict):
        return _thaw_json(to_dict())
    if is_dataclass(value):
        return _thaw_json(asdict(value))
    return None


def _find_forbidden_key(value: Any) -> str:
    if isinstance(value, Mapping):
        for key, item in value.items():
            normalized = re.sub(r"[^a-z0-9]", "", str(key).lower())
            if normalized in {"factsnapshot", "factsnapshotpayload"} or any(
                part in normalized for part in _FORBIDDEN_KEY_PARTS
            ):
                return str(key)
            nested = _find_forbidden_key(item)
            if nested:
                return nested
    elif isinstance(value, (list, tuple)):
        for item in value:
            nested = _find_forbidden_key(item)
            if nested:
                return nested
    return ""


def _thaw_json(value: Any) -> Any:
    if isinstance(value, Mapping):
        return {str(key): _thaw_json(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_thaw_json(item) for item in value]
    return value


def _freeze_json(value: Any) -> Any:
    if isinstance(value, Mapping):
        return MappingProxyType(
            {str(key): _freeze_json(item) for key, item in value.items()}
        )
    if isinstance(value, (list, tuple)):
        return tuple(_freeze_json(item) for item in value)
    return value
