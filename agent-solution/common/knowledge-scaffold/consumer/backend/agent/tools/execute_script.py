# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Execute ontology operation script tool."""

from __future__ import annotations

import hashlib
import json
import os
import re
from copy import deepcopy
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Set

from agent.script_argument_errors import script_argument_error_content
from agent.script_execution.binding import (
    bind_script_cli_args,
    parameter_name,
)
from agent.script_execution.environment import (
    BUSINESS_DATA_CONNECTION_UNAVAILABLE_ERROR as _BUSINESS_DATA_CONNECTION_UNAVAILABLE_ERROR,
    WORKSPACE_PROVIDER_DATA_ACCESS as _WORKSPACE_PROVIDER_DATA_ACCESS,
    build_script_env_overrides as _build_script_env_overrides,
)
from agent.script_execution.models import ScriptRunRequest
from agent.script_execution.pipeline import execute_script_pipeline
from agent.script_execution.validation import (
    PUBLIC_SCRIPT_ERROR_MESSAGE_MAX_LENGTH as _PUBLIC_SCRIPT_ERROR_MESSAGE_MAX_LENGTH,
    SCRIPT_ERROR_CODE_FAILED,
    SCRIPT_EXECUTION_INTERNAL_ERROR,
    classify_script_output,
)
from agent.tools.base import ToolCaller, ToolContext, ToolOutcome
from agent.tools.business_data.resolver import BusinessDataConnectionError
from agent.tools.execute_script_evidence import (
    _current_turn_business_data_evidence,
    _latest_user_request,
    _parse_tool_call_arguments,
    _successful_evidence_records,
    _tool_payload_failed,
    _validate_structured_arguments_against_request,
    _validate_structured_result_consistency,
)
from agent.script_execution.parameters import (
    is_runtime_parameter,
)
from integration.sandbox.package_revision import verified_package_execution
from ontology.ontologies import OntologyManifest, OntologyRegistry
from ontology.ontology_catalog import (
    find_script_entry,
    get_ontology_manifest,
    load_script_catalog,
    resolve_ontology_script_path,
)
from ontology.view_cache import (
    OntologyPackageRevisionError,
    get_ontology_mutation_revision,
    resolve_package_staging_boundary,
    stage_verified_package_revision,
)
from utils.logging import get_logger
from workspace.workspaces import get_workspace_ontologies_root

logger = get_logger("tools.execute_script")

LOG_ARG_PREVIEW_LIMIT = 8
LOG_OUTPUT_PREVIEW_LIMIT = 240
MAX_SUCCESSFUL_EXECUTIONS_PER_OPERATION = 100


_SCRIPT_EXECUTION_INTERNAL_ERROR = SCRIPT_EXECUTION_INTERNAL_ERROR
ONTOLOGY_PREFLIGHT_CHANGED_ERROR = "Error: Ontology package changed after run admission."

EXECUTE_SCRIPT_TOOL_SCHEMA: Dict[str, Any] = {
    "type": "function",
    "function": {
        "name": "execute_script",
        "description": (
            "Execute the maintained script implementation for an ontology operation. "
            "Use this only when the operation appears in the ontology root `script_catalog`. "
            "A successful result is authoritative: reuse it instead of rerunning the same "
            "operation to change rounding, display precision, or informational fields. "
            "A runtime failure is terminal for the requested deterministic calculation: "
            "do not retry with guessed values or provide a calculated conclusion. "
            "If required script arguments are unknown, stop and report the missing "
            "parameters instead of reading object definitions or manually replaying a "
            "script-backed operation."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "ontology_id": {
                    "type": "string",
                    "description": "Ontology id selected via ontology_context(root).",
                },
                "operation_key": {
                    "type": "string",
                    "description": "Operation key whose maintained script is registered in script_catalog.",
                },
                "arguments": {
                    "type": "object",
                    "description": (
                        "Concrete operation input values keyed by the parameter names from "
                        "`script_catalog.parameters`. Required, optional, and multiple-value "
                        "parameters are declared in that catalog; omitted parameters with a "
                        "declared `default` use that value. For `multiple: true` "
                        "parameters, pass an array of values. New inputs must come from the current "
                        "request or supported verified evidence, not ontology examples or copied chat history. "
                        "For unchanged-input reruns use the available rerun_script tool with a server execution_ref."
                    ),
                },
            },
            "required": ["ontology_id", "operation_key", "arguments"],
        },
    },
}


def build_execute_script_tool_schema(
    selected_ontology_id: Optional[str] = None,
    *,
    selected_ontology_version: Optional[str] = None,
    workspace_id: Optional[str] = None,
) -> Dict[str, Any]:
    """Build an immutable request-scoped schema from script descriptors.

    A flat union keeps the schema compatible with the model providers used by the
    runtime. Parameters required by every available operation remain required in
    the union; operation-specific requirements are still validated immediately
    before the selected script is executed.
    """
    schema = deepcopy(EXECUTE_SCRIPT_TOOL_SCHEMA)
    ontology_id = str(selected_ontology_id or "").strip()

    try:
        ontologies, error = _get_schema_ontology_manifests(
            ontology_id,
            ontology_version=selected_ontology_version,
            workspace_id=workspace_id,
        )
        if error or not ontologies:
            logger.warning(
                "Cannot specialize execute_script schema for ontology %s in workspace %s: %s",
                ontology_id or "<workspace fallback>",
                str(workspace_id or "").strip() or "<current>",
                error or "no enabled ontology with bound scripts found",
            )
            return schema

        catalog: List[Dict[str, Any]] = []
        scripted_ontologies: List[OntologyManifest] = []
        for ontology in ontologies:
            ontology_catalog = []
            for entry in load_script_catalog(Path(ontology.ontology_dir).resolve()):
                operation_key = str(entry.get("operation_key") or "").strip()
                if (
                    bool(entry.get("_is_bound_operation", True))
                    and not entry.get("_is_deterministic_handler")
                    and operation_key
                ):
                    ontology_catalog.append(entry)
            if not ontology_catalog:
                continue
            scripted_ontologies.append(ontology)
            catalog.extend(ontology_catalog)
        if not catalog:
            return schema

        return build_execute_script_tool_schema_from_catalog(
            ontology_ids=tuple(ontology.id for ontology in scripted_ontologies),
            script_catalog=tuple(catalog),
        )
    except Exception:
        logger.warning(
            "Failed to specialize execute_script schema for ontology %s in workspace %s",
            ontology_id or "<workspace fallback>",
            str(workspace_id or "").strip() or "<current>",
            exc_info=True,
        )
        return schema


def build_execute_script_tool_schema_from_catalog(
    *,
    ontology_ids: Sequence[str],
    script_catalog: Sequence[Mapping[str, Any]],
) -> Dict[str, Any]:
    """Build a specialized schema from one already-admitted catalog."""

    schema = deepcopy(EXECUTE_SCRIPT_TOOL_SCHEMA)
    catalog = []
    for entry in script_catalog:
        if not isinstance(entry, Mapping):
            continue
        if not bool(entry.get("_is_bound_operation", True)):
            continue
        if entry.get("_is_deterministic_handler"):
            continue
        if str(entry.get("operation_key") or "").strip():
            catalog.append(entry)
    if not catalog:
        return schema

    parameters = schema["function"]["parameters"]
    properties = parameters["properties"]
    properties["ontology_id"]["enum"] = list(
        dict.fromkeys(str(ontology_id or "").strip() for ontology_id in ontology_ids if str(ontology_id or "").strip())
    )
    properties["operation_key"]["enum"] = list(
        dict.fromkeys(str(entry.get("operation_key") or "").strip() for entry in catalog)
    )

    argument_properties: Dict[str, Dict[str, Any]] = {}
    required_by_operation: List[Set[str]] = []
    operation_parameter_summaries: List[str] = []
    for entry in catalog:
        operation_required: Set[str] = set()
        parameter_names: List[str] = []
        for parameter in list(entry.get("parameters") or []):
            if not isinstance(parameter, Mapping):
                continue
            # Runtime identity/context values are injected by the backend.
            if is_runtime_parameter(parameter):
                continue
            name = parameter_name(parameter)
            if not name:
                continue
            parameter_names.append(name)
            if bool(parameter.get("required", True)):
                operation_required.add(name)
            argument_properties[name] = _merge_script_parameter_property_schema(
                argument_properties.get(name),
                _script_parameter_property_schema(parameter),
            )
        required_by_operation.append(operation_required)
        operation_parameter_summaries.append(
            "{}: {}".format(
                str(entry.get("operation_key") or "").strip(),
                ", ".join(parameter_names) if parameter_names else "no arguments",
            )
        )
        generated_identifiers = entry.get("generated_identifiers")
        if isinstance(generated_identifiers, Mapping) and generated_identifiers:
            operation_parameter_summaries.append(
                "{} creates UUID4 result identifiers at: {}".format(
                    entry.get("operation_key"), ", ".join(sorted(generated_identifiers))
                )
            )

    common_required = set.intersection(*required_by_operation) if required_by_operation else set()
    argument_schema = properties["arguments"]
    argument_schema["properties"] = argument_properties
    argument_schema["required"] = [name for name in argument_properties if name in common_required]
    argument_schema["additionalProperties"] = False
    if operation_parameter_summaries:
        argument_schema["description"] = "{} Available operation inputs: {}.".format(
            str(argument_schema.get("description") or "").rstrip(". "),
            "; ".join(operation_parameter_summaries),
        ).strip()
    return schema


def _get_schema_ontology_manifests(
    ontology_id: str,
    *,
    ontology_version: Optional[str],
    workspace_id: Optional[str],
) -> tuple[List[OntologyManifest], Optional[str]]:
    """Resolve schema metadata without mutating the process-wide registry."""
    normalized_workspace_id = str(workspace_id or "").strip()
    if not normalized_workspace_id:
        if not ontology_id:
            return [], None
        kwargs = {}
        if str(ontology_version or "").strip():
            kwargs["version"] = ontology_version
        ontology, error = get_ontology_manifest(ontology_id, **kwargs)
        return ([ontology] if ontology is not None else []), error

    registry = OntologyRegistry(ontology_dirs=[get_workspace_ontologies_root(normalized_workspace_id)])
    registry.discover_ontologies()
    if not ontology_id:
        ontologies: List[OntologyManifest] = []
        for item in sorted(registry.list_enabled_ontologies()):
            ontology = registry.get_ontology(item)
            if ontology is not None:
                ontologies.append(ontology)
        return ontologies, None

    manifest_kwargs = {"workspace_id": workspace_id}
    if str(ontology_version or "").strip():
        manifest_kwargs["version"] = ontology_version
    ontology, error = get_ontology_manifest(ontology_id, **manifest_kwargs)
    if ontology is None:
        return [], error or "Error: Ontology '{}' not found.".format(ontology_id)
    return [ontology], None


def _script_parameter_property_schema(parameter: Mapping[str, Any]) -> Dict[str, Any]:
    parameter_type = str(parameter.get("type") or "string").strip().lower()
    json_type = {
        "int": "integer",
        "integer": "integer",
        "float": "number",
        "number": "number",
        "bool": "boolean",
        "boolean": "boolean",
        "object": "object",
        "array": "array",
        "string": "string",
    }.get(parameter_type, "string")
    if bool(parameter.get("multiple", False)):
        property_schema: Dict[str, Any] = {
            "type": "array",
            "items": {"type": json_type},
        }
    else:
        property_schema = {"type": json_type}
    description = str(parameter.get("description") or "").strip()
    if description:
        property_schema["description"] = description
    return property_schema


def _merge_script_parameter_property_schema(
    existing: Optional[Dict[str, Any]],
    incoming: Dict[str, Any],
) -> Dict[str, Any]:
    if not existing:
        return deepcopy(incoming)
    if existing.get("type") != incoming.get("type") or existing.get("items") != incoming.get("items"):
        # A false constraint is worse than leaving a conflicting union property untyped.
        merged: Dict[str, Any] = {}
    else:
        merged = {key: deepcopy(value) for key, value in existing.items() if key != "description"}
    descriptions: List[str] = []
    description_texts = (
        str(existing.get("description") or "").strip(),
        str(incoming.get("description") or "").strip(),
    )
    for text in description_texts:
        for part in text.split(" / "):
            normalized_part = part.strip()
            if normalized_part and normalized_part not in descriptions:
                descriptions.append(normalized_part)
    if descriptions:
        merged["description"] = " / ".join(descriptions)
    return merged


def _is_successful_script_output(content: Any) -> bool:
    text = str(content or "").strip()
    if not text or text.lower().startswith("error:"):
        return False
    normalized = " ".join(text.casefold().split())
    non_execution_markers = (
        "operation selection blocked:",
        "the script did not run",
        "this deterministic operation already succeeded",
        "this deterministic operation has already returned successful results",
    )
    if any(marker in normalized for marker in non_execution_markers):
        return False
    try:
        payload = json.loads(text)
    except (TypeError, ValueError):
        return True
    return not _tool_payload_failed(payload)


def _prior_successful_operation_calls(
    messages: Sequence[Mapping[str, Any]],
    *,
    ontology_id: str,
    operation_key: str,
    current_tool_call_id: Optional[str],
) -> List[Dict[str, Any]]:
    latest_user_index = next((
        index for index in range(len(messages) - 1, -1, -1)
        if str(messages[index].get("role") or "").lower() == "user"
    ), -1)
    messages = messages[latest_user_index + 1:]
    outputs = {}
    for message in messages:
        tool_call_id = str(message.get("tool_call_id") or "").strip()
        if message.get("role") == "tool" and message.get("name") == "execute_script" and tool_call_id:
            outputs[tool_call_id] = str(message.get("content") or "")
    successful: List[Dict[str, Any]] = []
    current_id = str(current_tool_call_id or "").strip()
    for message in messages:
        if message.get("role") != "assistant":
            continue
        for tool_call in message.get("tool_calls") or []:
            if not isinstance(tool_call, Mapping):
                continue
            call_id = str(tool_call.get("id") or "").strip()
            if not call_id or call_id == current_id:
                continue
            function = tool_call.get("function")
            function = function if isinstance(function, Mapping) else tool_call
            if str(function.get("name") or "").strip() != "execute_script":
                continue
            arguments = _parse_tool_call_arguments(function.get("arguments"))
            if not arguments:
                continue
            if str(arguments.get("ontology_id") or "").strip() != ontology_id:
                continue
            if str(arguments.get("operation_key") or "").strip() != operation_key:
                continue
            output = outputs.get(call_id)
            if output is None or not _is_successful_script_output(output):
                continue
            successful.append({"arguments": arguments, "content": output})
    return successful


def _canonical_tool_arguments(arguments: Mapping[str, Any]) -> str:
    return json.dumps(arguments, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def handle_execute_script(
    *,
    ontology_id: str,
    ontology_version: Optional[str] = None,
    operation_key: str,
    arguments: Optional[Mapping[str, Any]] = None,
    base_path: Optional[Path] = None,
    timeout_seconds: int = 300,
    tool_call_id: Optional[str] = None,
    caller: Optional[str] = None,
    run_id: Optional[str] = None,
    session_id: Optional[str] = None,
    turn_id: Optional[int] = None,
    workspace_id: Optional[str] = None,
    runtime_context: Optional[Mapping[str, Any]] = None,
    argument_validation_context: Optional[tuple[str, str]] = None,
    argument_continuation: Any = None,
    data_access: str = "live",
    expected_script_path: Optional[Path] = None,
    expected_script_digest: Optional[str] = None,
    preflight_ontology_manifest: Optional[Mapping[str, Any]] = None,
    preflight_ontology_source_signature: Optional[tuple[object, ...]] = None,
    preflight_ontology_content_revision: Optional[str] = None,
    preflight_ontology_script_entry: Optional[Mapping[str, Any]] = None,
    preflight_ontology_mutation_revision: Optional[int] = None,
    _resolved_ontology_dir: Optional[Path] = None,
    _resolved_ontology_id: Optional[str] = None,
    _resolved_script_entry: Optional[Mapping[str, Any]] = None,
) -> str:
    pinned_digest: Optional[str] = None
    preflight_supplied = any(
        (
            preflight_ontology_manifest is not None,
            preflight_ontology_source_signature is not None,
            preflight_ontology_content_revision is not None,
            preflight_ontology_script_entry is not None,
            preflight_ontology_mutation_revision is not None,
        )
    )
    resolved_package_supplied = any(
        (
            _resolved_ontology_dir is not None,
            _resolved_ontology_id is not None,
            _resolved_script_entry is not None,
        )
    )
    if resolved_package_supplied:
        if _resolved_ontology_dir is None:
            return _SCRIPT_EXECUTION_INTERNAL_ERROR
        if not str(_resolved_ontology_id or "").strip():
            return _SCRIPT_EXECUTION_INTERNAL_ERROR
        if not isinstance(_resolved_script_entry, Mapping):
            return _SCRIPT_EXECUTION_INTERNAL_ERROR
        ontology_dir = Path(_resolved_ontology_dir).resolve()
        resolved_ontology_id = str(_resolved_ontology_id).strip()
        script_entry = _resolved_script_entry
    elif preflight_supplied:
        if not isinstance(preflight_ontology_manifest, Mapping):
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if not isinstance(preflight_ontology_source_signature, tuple):
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if preflight_ontology_content_revision is None:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if not isinstance(preflight_ontology_script_entry, Mapping):
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if not isinstance(preflight_ontology_mutation_revision, int):
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if isinstance(preflight_ontology_mutation_revision, bool):
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if preflight_ontology_mutation_revision < 0:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if not workspace_id:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        normalized_ontology_id = str(ontology_id or "").strip()
        normalized_ontology_version = str(ontology_version or "").strip()
        manifest_id = str(preflight_ontology_manifest.get("id") or "").strip()
        if manifest_id != normalized_ontology_id:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        manifest_version = str(preflight_ontology_manifest.get("version") or "").strip()
        if manifest_version != normalized_ontology_version:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        entry_operation_key = str(preflight_ontology_script_entry.get("operation_key") or "").strip()
        if entry_operation_key != str(operation_key or "").strip():
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if not bool(preflight_ontology_script_entry.get("_is_bound_operation")):
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        raw_ontology_dir = str(preflight_ontology_manifest.get("ontology_dir") or "").strip()
        if not raw_ontology_dir:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        source_ontology_dir = Path(os.path.abspath(raw_ontology_dir))
        raw_script_path = str(preflight_ontology_script_entry.get("_script_path") or "").strip()
        pinned_path = str(
            preflight_ontology_script_entry.get("_expected_script_path")
            or preflight_ontology_script_entry.get("_resolved_script_path")
            or ""
        ).strip()
        pinned_digest = str(preflight_ontology_script_entry.get("_expected_script_digest") or "").strip()
        source_script_path = resolve_ontology_script_path(
            source_ontology_dir,
            raw_script_path,
        )
        if not raw_script_path:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if source_script_path is None:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if not pinned_path:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if Path(pinned_path).resolve() != source_script_path:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if not re.fullmatch(r"sha256:[0-9a-f]{64}", pinned_digest):
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
        if expected_script_path is not None and (source_script_path != Path(expected_script_path).resolve()):
            return "Error: Bound script identity changed for operation '{}'".format(operation_key)
        project_root = Path(os.path.abspath(os.fspath(base_path))) if base_path else None
        if project_root is None:
            return "Error: Project base path not configured"

        def mutation_revision_matches() -> bool:
            try:
                return (
                    get_ontology_mutation_revision(
                        str(workspace_id),
                        normalized_ontology_id,
                    )
                    == preflight_ontology_mutation_revision
                )
            except Exception:
                return False

        try:
            staging_boundary = resolve_package_staging_boundary(
                project_root=project_root,
                workspace_id=str(workspace_id),
            )
            with stage_verified_package_revision(
                source_root=source_ontology_dir,
                expected_content_revision=preflight_ontology_content_revision,
                staging_root=staging_boundary,
                revision_guard=mutation_revision_matches,
            ) as staged_ontology_dir:
                staged_script_path = resolve_ontology_script_path(
                    staged_ontology_dir,
                    raw_script_path,
                )
                if staged_script_path is None:
                    return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
                staged_entry = dict(preflight_ontology_script_entry)
                staged_entry["_expected_script_path"] = str(staged_script_path)
                with verified_package_execution(
                    staged_ontology_dir, workspace_id=str(workspace_id),
                    ontology_id=normalized_ontology_id, run_id=run_id,
                ):
                    return handle_execute_script(
                        ontology_id=ontology_id,
                        ontology_version=ontology_version,
                        operation_key=operation_key,
                        arguments=arguments,
                        base_path=staging_boundary,
                        timeout_seconds=timeout_seconds,
                        tool_call_id=tool_call_id,
                        caller=caller,
                        run_id=run_id,
                        session_id=session_id,
                        turn_id=turn_id,
                        workspace_id=workspace_id,
                        runtime_context=runtime_context,
                        argument_validation_context=argument_validation_context,
                        argument_continuation=argument_continuation,
                        data_access=data_access,
                        expected_script_path=staged_script_path,
                        expected_script_digest=pinned_digest,
                        _resolved_ontology_dir=staged_ontology_dir,
                        _resolved_ontology_id=normalized_ontology_id,
                        _resolved_script_entry=staged_entry,
                    )
        except OntologyPackageRevisionError:
            return ONTOLOGY_PREFLIGHT_CHANGED_ERROR
    else:
        manifest_kwargs = {"workspace_id": workspace_id}
        if str(ontology_version or "").strip():
            manifest_kwargs["version"] = ontology_version
        ontology, error = get_ontology_manifest(ontology_id, **manifest_kwargs)
        if error:
            return error
        if ontology is None:
            return "Error: ontology manifest is unavailable."
        ontology_dir = Path(ontology.ontology_dir).resolve()
        resolved_ontology_id = ontology.id
        script_entry = None

    try:
        from ontology.operation_execution import is_deterministic_operation

        if caller != "deterministic_service" and is_deterministic_operation(ontology_dir, operation_key):
            return "Error: deterministic_operation_protected"
    except Exception:
        logger.exception(
            "Failed to classify deterministic operation protection: ontology_id=%s operation_key=%s",
            resolved_ontology_id,
            operation_key,
        )
        return "Error: deterministic_operation_protection_unavailable"
    if not preflight_supplied and not resolved_package_supplied:
        script_catalog = load_script_catalog(ontology_dir)
        script_entry = find_script_entry(
            script_catalog,
            operation_key,
            bound_only=True,
        )
    if script_entry is None:
        return (
            "Error: Operation '{}' in ontology '{}' has no registered script implementation or is not a bound"
            " operation."
        ).format(operation_key, resolved_ontology_id)

    raw_script_path = str(script_entry.get("_script_path") or "").strip()
    if not raw_script_path:
        return "Error: Registered script path missing for operation '{}'.".format(operation_key)

    project_root = Path(base_path).resolve() if base_path else None
    if project_root is None:
        return "Error: Project base path not configured"

    resolved_script_path = resolve_ontology_script_path(ontology_dir, raw_script_path)
    if resolved_script_path is None:
        return "Error: Registered script for operation '{}' is outside ontology scripts directory.".format(
            operation_key
        )
    if data_access not in {"live", "frozen_snapshot"}:
        return "Error: Unsupported script data access mode"
    if expected_script_path is not None and resolved_script_path != Path(expected_script_path).resolve():
        return "Error: Bound script identity changed for operation '{}'".format(operation_key)
    if expected_script_digest:
        actual_digest = "sha256:" + hashlib.sha256(resolved_script_path.read_bytes()).hexdigest()
        if actual_digest != str(expected_script_digest).strip():
            return "Error: Bound script digest changed for operation '{}'".format(operation_key)
    try:
        script_path = str(resolved_script_path.relative_to(project_root)).replace("\\", "/")
    except ValueError:
        return "Error: Registered script for operation '{}' is outside project root.".format(operation_key)

    continuation_binding = None
    if argument_continuation is not None:
        from agent.argument_continuation import script_binding_identity
        continuation_binding = script_binding_identity(resolved_script_path, script_entry)
    if argument_validation_context is not None:
        request_text, trusted_evidence = argument_validation_context
        issues: List[Dict[str, str]] = []
        _validate_structured_arguments_against_request(
            dict(arguments or {}), request_text, trusted_evidence,
            generated_identifiers=script_entry.get("generated_identifiers"),
            issues=issues,
        )
        if argument_continuation is not None:
            issues = argument_continuation.validate(
                arguments=dict(arguments or {}), operation=operation_key,
                binding=continuation_binding, request=request_text, evidence=trusted_evidence,
                generated=script_entry.get("generated_identifiers") or {},
                validator=_validate_structured_arguments_against_request, current_issues=issues,
                allow_session_grounding=caller == "main",
            )
        if issues:
            if argument_continuation is not None:
                argument_continuation.record_validation_failure(operation_key, issues)
            refs = getattr(argument_continuation, "execution_references", None)
            matching_ref = None
            if caller == "main" and refs is not None and refs.enabled:
                if all(problem["code"] == "ungrounded_identity" for problem in issues):
                    matching_ref = refs.matching_input_reference(
                        operation_key,
                        continuation_binding,
                        dict(arguments or {}),
                    )
            return script_argument_error_content(issues, same_input_execution_ref=matching_ref)

    binding = bind_script_cli_args(
        script_args=list(script_entry.get("arguments") or []),
        script_parameters=list(script_entry.get("parameters") or []),
        arguments=dict(arguments or {}),
        runtime_context=runtime_context,
    )
    if binding.invalid:
        return "Error: Invalid script argument(s) for operation '{}': {}.".format(
            operation_key,
            "; ".join(binding.invalid),
        )
    if binding.missing:
        return "Error: Missing required script argument(s) for operation '{}': {}.".format(
            operation_key,
            ", ".join(binding.missing),
        )
    requires_business_data = (
        str(script_entry.get("data_access") or "none").strip().casefold() == _WORKSPACE_PROVIDER_DATA_ACCESS
    )
    try:
        env_overrides = _build_script_env_overrides(
            workspace_id=workspace_id,
            ontology_id=ontology_id,
            required=requires_business_data,
        )
    except BusinessDataConnectionError:
        return _BUSINESS_DATA_CONNECTION_UNAVAILABLE_ERROR

    if argument_continuation is not None:
        replay = argument_continuation.begin(
            call_id=str(tool_call_id or ""),
            operation=operation_key,
            arguments=dict(arguments or {}),
            binding=continuation_binding,
            generated=script_entry.get("generated_identifiers") or {},
        )
        if replay is not None:
            return replay

    result = execute_script_pipeline(
        binding=binding,
        request=ScriptRunRequest(
            script_path=script_path,
            base_path=base_path,
            timeout_seconds=timeout_seconds,
            tool_call_id=tool_call_id,
            caller=caller,
            run_id=run_id,
            session_id=session_id,
            turn_id=turn_id,
            extra_pythonpath_dirs=[ontology_dir],
            env_overrides=env_overrides,
            workspace_id=workspace_id,
            ontology_id=ontology_id,
            ontology_dir=ontology_dir,
            data_access=data_access,
            include_stderr_on_success=False,
        ),
    ).output
    consistency_error = _validate_structured_result_consistency(result)
    content = consistency_error or _with_stage_execution_note(
        result, script_entry=script_entry, operation_key=operation_key,
    )
    if argument_continuation is not None:
        try:
            payload = json.loads(result)
        except (TypeError, ValueError):
            payload = None
        failed = (
            bool(consistency_error)
            or str(result).lstrip().lower().startswith("error:")
            or _tool_payload_failed(payload)
        )
        argument_continuation.finish(
            str(tool_call_id or ""), content=content, failed=failed,
            records=_successful_evidence_records(payload) if not failed else [],
        )
    return content


def _with_stage_execution_note(
    result: str,
    *,
    script_entry: Mapping[str, Any],
    operation_key: str,
) -> str:
    """Tell the Agent how a stage script result relates to its parent flow.

    Only a JSON object result is annotated; any other output is returned
    unchanged so error handling and evidence parsing keep working.
    """
    note = _stage_execution_note(script_entry, operation_key)
    if not note:
        return result
    try:
        payload = json.loads(str(result or "").strip())
    except ValueError:
        return result
    if not isinstance(payload, dict):
        return result
    payload["_execution_note"] = note
    return json.dumps(payload, ensure_ascii=False)


def _stage_execution_note(script_entry: Mapping[str, Any], operation_key: str) -> str:
    stage = str(operation_key or "").strip()
    owner = str(script_entry.get("_borrowed_from") or "").strip()
    if owner:
        return (
            "Operation '{stage}' is a stage of '{owner}'; the full '{owner}' script ran. Use steps['{stage}'] for "
            "this stage, or the whole result when the full flow was requested."
        ).format(stage=stage, owner=owner)
    parents = _quoted_stage_keys(script_entry.get("_stage_of"), " or ")
    if not parents:
        return ""
    owners = _quoted_stage_keys(script_entry.get("_stage_owners"), " or ")
    if owners:
        return (
            "This result covers only the '{stage}' stage of {parents}. If the user asked for the complete result "
            "of that flow, execute {owners} instead."
        ).format(stage=stage, parents=parents, owners=owners)
    return (
        "This result covers only the '{stage}' stage of {parents}. When the complete {parents} result is "
        "requested, continue with the remaining documented stages of {parents}."
    ).format(stage=stage, parents=parents)


def _quoted_stage_keys(value: Any, separator: str) -> str:
    if not isinstance(value, (list, tuple)):
        return ""
    keys = [text for text in (str(item or "").strip() for item in value) if text]
    return separator.join("'{}'".format(key) for key in keys)


@dataclass(frozen=True)
class ExecuteScriptTool:
    name: str = "execute_script"
    schema: Dict[str, Any] = None  # type: ignore[assignment]
    allowed_callers: Set[ToolCaller] = None  # type: ignore[assignment]
    concurrency_safe: bool = False
    max_parallelism: Optional[int] = None
    category: str = "regular"

    def __post_init__(self) -> None:
        object.__setattr__(self, "schema", EXECUTE_SCRIPT_TOOL_SCHEMA)
        object.__setattr__(self, "allowed_callers", {"main", "subagent", "acp"})

    # pylint: disable-next=add-staticmethod-or-classmethod-decorator
    def execute(
        self,
        *,
        args: Dict[str, Any],
        context: ToolContext,
        tool_call_id: Optional[str] = None,
        event_emitter: Optional[Callable[..., Any]] = None,
    ) -> ToolOutcome:
        del event_emitter
        ontology_id = str(args.get("ontology_id") or "").strip()
        operation_key = str(args.get("operation_key") or "").strip()
        context_messages = getattr(context, "messages", ()) or ()
        recorder = getattr(context, "argument_continuation", None)
        if recorder is not None and not recorder.matches_scope(
            workspace_id=context.workspace_id, user_id=context.user_id, session_id=context.session_id,
            ontology_id=ontology_id, ontology_version=context.selected_ontology_version,
        ):
            recorder.record_validation_failure(operation_key)
            return ToolOutcome(content=script_argument_error_content([
                {"code": "continuation_source_changed", "path": "arguments"},
            ]))
        if ontology_id and operation_key:
            successful_calls = _prior_successful_operation_calls(
                context_messages,
                ontology_id=ontology_id,
                operation_key=operation_key,
                current_tool_call_id=tool_call_id,
            )
            current_fingerprint = _canonical_tool_arguments(args)
            repeated_identically = any(
                _canonical_tool_arguments(call["arguments"]) == current_fingerprint for call in successful_calls
            )
            if repeated_identically:
                logger.warning(
                    "blocked identical successful execute_script replay: run_id=%s operation_key=%s",
                    context.run_id or "n/a",
                    operation_key,
                )
                prior_content = next(
                    (
                        str(call.get("content") or "")
                        for call in successful_calls
                        if _canonical_tool_arguments(call["arguments"]) == current_fingerprint
                    ),
                    "",
                )
                content = (
                    "This deterministic operation already succeeded with exactly the same inputs. "
                    "Reuse the previous successful tool result and produce the final user answer now. "
                    "Do not call execute_script again for rounding, formatting, or verification."
                )
                if prior_content:
                    content += "\nPrevious successful result (truncated):\n" + prior_content[:512]
                return ToolOutcome(content=content)
            if len(successful_calls) >= MAX_SUCCESSFUL_EXECUTIONS_PER_OPERATION:
                logger.warning(
                    "blocked excessive successful execute_script replays: run_id=%s operation_key=%s count=%s",
                    context.run_id or "n/a",
                    operation_key,
                    len(successful_calls),
                )
                return ToolOutcome(
                    content=(
                        "This deterministic operation has already returned successful results multiple times. "
                        "Stop changing informational or display-only inputs. Reuse the latest successful "
                        "result and produce the final user answer now. Only a new, explicitly requested "
                        "independent scenario justifies another execution."
                    )
                )
        call_args = {
            key: args[key]
            for key in ("ontology_id", "operation_key", "arguments")
            if key in args
        }
        if getattr(context, "argument_continuation", None) is not None:
            call_args["argument_continuation"] = context.argument_continuation
        if isinstance(args.get("arguments"), Mapping):
            call_args["argument_validation_context"] = (
                _latest_user_request(context_messages),
                _current_turn_business_data_evidence(context_messages, ontology_id=ontology_id,
                                                     argument_continuation=recorder),
            )
        if context.project_root:
            # Keep the caller's path representation intact; normalize it at the
            # execution boundary so POSIX-style paths remain observable on
            # Windows test/adapter seams.
            call_args["base_path"] = context.project_root
        call_args["tool_call_id"] = tool_call_id
        call_args["caller"] = context.caller
        call_args["run_id"] = context.run_id
        call_args["session_id"] = context.session_id
        call_args["turn_id"] = context.turn_id
        call_args["timeout_seconds"] = context.agent_config.execute_script_timeout
        call_args["workspace_id"] = context.workspace_id
        call_args["runtime_context"] = {
            "session_id": context.session_id,
            "run_id": context.run_id,
            "turn_id": str(context.turn_id),
            "user_id": getattr(context, "user_id", None),
            "workspace_id": context.workspace_id,
            "selected_ontology_id": context.selected_ontology_id,
            "ontology_id": context.selected_ontology_id,
        }
        selected_ontology_version = getattr(context, "selected_ontology_version", None)
        if selected_ontology_version:
            call_args["runtime_context"]["selected_ontology_version"] = selected_ontology_version
            call_args["runtime_context"]["ontology_version"] = selected_ontology_version
        if (
            context.selected_ontology_id
            and context.selected_ontology_id == str(call_args.get("ontology_id") or "").strip()
        ):
            call_args["ontology_version"] = selected_ontology_version
            manifest = getattr(context, "preflight_ontology_manifest", None)
            manifest_matches_selection = bool(selected_ontology_version)
            if not isinstance(manifest, Mapping):
                manifest_matches_selection = False
            elif str(manifest.get("id") or "").strip() != context.selected_ontology_id:
                manifest_matches_selection = False
            elif str(manifest.get("version") or "").strip() != selected_ontology_version:
                manifest_matches_selection = False
            if manifest_matches_selection:
                bindings = getattr(
                    context,
                    "preflight_ontology_script_bindings",
                    None,
                )
                script_entry = bindings.get(operation_key) if isinstance(bindings, Mapping) else None
                call_args.update(
                    {
                        "preflight_ontology_manifest": manifest,
                        "preflight_ontology_source_signature": getattr(
                            context,
                            "preflight_ontology_source_signature",
                            None,
                        ),
                        "preflight_ontology_content_revision": getattr(
                            context,
                            "preflight_ontology_content_revision",
                            None,
                        ),
                        "preflight_ontology_script_entry": script_entry,
                        "preflight_ontology_mutation_revision": getattr(
                            context,
                            "preflight_ontology_mutation_revision",
                            None,
                        ),
                    }
                )
        logger.info(
            "execute_script tool invoked: tool_call_id=%s caller=%s "
            "run_id=%s session_id=%s turn_id=%s ontology_id=%s ontology_version=%s operation_key=%s",
            tool_call_id or "n/a",
            context.caller,
            context.run_id or "n/a",
            context.session_id or "n/a",
            context.turn_id,
            call_args.get("ontology_id"),
            call_args.get("ontology_version") or "n/a",
            call_args.get("operation_key"),
        )
        try:
            content = handle_execute_script(**call_args)
        except Exception:
            if recorder is not None:
                recorder.record_validation_failure(operation_key)
            raise
        if recorder is not None:
            try:
                payload = json.loads(content)
            except (TypeError, ValueError):
                payload = None
            if str(content).lstrip().lower().startswith("error:") or _tool_payload_failed(payload):
                recorder.record_validation_failure(operation_key)
        terminal_error = _terminal_execute_script_error(content)
        return ToolOutcome(
            content=content,
            state_updates={"terminal_error": terminal_error} if terminal_error else {},
            terminal=terminal_error is not None,
        )


def _terminal_execute_script_error(content: str) -> Optional[Dict[str, str]]:
    status = classify_script_output(
        content,
        extra_terminal_prefixes=(
            _BUSINESS_DATA_CONNECTION_UNAVAILABLE_ERROR,
            ONTOLOGY_PREFLIGHT_CHANGED_ERROR,
        ),
    )
    if not status.terminal:
        return None
    public_reason = " ".join(str(content or "").split())
    if len(public_reason) > _PUBLIC_SCRIPT_ERROR_MESSAGE_MAX_LENGTH:
        public_reason = public_reason[:_PUBLIC_SCRIPT_ERROR_MESSAGE_MAX_LENGTH].rstrip()
    return {
        "error_code": SCRIPT_ERROR_CODE_FAILED,
        "message": "The deterministic operation failed: {}".format(public_reason),
        "tool_name": "execute_script",
    }
