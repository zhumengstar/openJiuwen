# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Tool registration, schema queries, and argument validation."""

from __future__ import annotations

from collections import OrderedDict
from collections.abc import Mapping
import json
from pathlib import Path
import threading
from typing import Any, Callable, Dict, Iterable, List, Optional, Tuple

from agent.tools.base import BaseTool, ToolBatchResult, ToolCaller, ToolContext, ToolOutcome
from agent.tools.business_data_search import BusinessDataSearchTool
from agent.tools.execute_script import ExecuteScriptTool, build_execute_script_tool_schema
from agent.tools.rerun_script import RerunScriptTool
from agent.tools.script_execution_context import ScriptExecutionContextTool
from agent.tools.executor import aexecute_tool_batch  # noqa: F401
from agent.tools.memory import MemoryTool
from agent.tools.ontology_context import OntologyContextTool, get_ontology_context_schema
from agent.tools.ontology_evidence_search import (
    OntologyEvidenceSearchTool,
    is_ontology_evidence_search_visible,
)
from agent.tools.request_user_interaction import RequestUserInteractionTool
from agent.tools.report_business_checkpoint import ReportBusinessCheckpointTool
from agent.tools.skill import SkillTool
from agent.tools.spawn_sub_agent import SpawnSubAgentTool
from agent.tools.web_search_tool import WebSearchTool
from utils.json_utils import _loads_json_object_loose
from utils.logging import get_logger
from utils.skills import get_skill_registry

logger = get_logger("tools.registry")

_ARGUMENT_PARSE_ERROR_KEY = "__tool_argument_parse_error__"


def _build_tool_registry(tools: Iterable[BaseTool]) -> Dict[str, BaseTool]:
    registry: Dict[str, BaseTool] = {}
    for tool in tools:
        parameters = tool.schema.get("function", {}).get("parameters")
        if isinstance(parameters, dict) and parameters.get("type") == "object":
            parameters.setdefault("additionalProperties", False)
        if tool.name in registry:
            raise ValueError("Duplicate tool registration for '{}'".format(tool.name))
        registry[tool.name] = tool
    return registry


TOOL_SPECS: Dict[str, BaseTool] = _build_tool_registry(
    [
        OntologyContextTool(),
        OntologyEvidenceSearchTool(),
        SkillTool(),
        BusinessDataSearchTool(),
        WebSearchTool(),
        ExecuteScriptTool(),
        RerunScriptTool(),
        ScriptExecutionContextTool(),
        RequestUserInteractionTool(),
        ReportBusinessCheckpointTool(),
        MemoryTool(),
        SpawnSubAgentTool(),
    ]
)


# ============================================================================
# Schema queries
# ============================================================================


def get_all_tools_schema(
    *,
    workspace_id: Optional[str] = None,
    selected_ontology_id: Optional[str] = None,
) -> List[Dict[str, Any]]:
    evidence_visible = _evidence_visible(workspace_id, selected_ontology_id)
    return [
        get_tool_schema_for_context(
            spec,
            selected_ontology_id=selected_ontology_id,
            workspace_id=workspace_id,
        )
        for spec in TOOL_SPECS.values()
        if spec.category != "script_reference" and (spec.name != "ontology_evidence_search" or evidence_visible)
    ]


def get_tool_specs_for_caller(
    caller: ToolCaller,
    *,
    include_memory: bool = True,
    include_orchestration: bool = True,
    include_web_search: bool = False,
    include_interaction: bool = True,
    include_business_checkpoint: bool = True,
    include_solver: bool = True,
    include_script_references: bool = False,
    workspace_id: Optional[str] = None,
    selected_ontology_id: Optional[str] = None,
    selected_ontology_version: Optional[str] = None,
) -> List[BaseTool]:
    specs: List[BaseTool] = []
    has_skills = _has_registered_skills(workspace_id=workspace_id)
    evidence_visible = _evidence_visible(workspace_id, selected_ontology_id)
    for spec in TOOL_SPECS.values():
        if caller not in spec.allowed_callers:
            continue
        if spec.category == "script_reference" and not include_script_references:
            continue
        if spec.name == "skill" and not has_skills:
            continue
        if not include_memory and spec.category == "memory":
            continue
        if not include_orchestration and spec.category == "orchestration":
            continue
        if not include_web_search and spec.category == "web_search":
            continue
        if not include_interaction and spec.category == "interaction":
            continue
        if spec.name == "ontology_evidence_search" and not evidence_visible:
            continue
        if spec.category == "business_checkpoint":
            from ontology.capabilities import is_business_checkpoint_available

            if (
                not include_business_checkpoint
                or not selected_ontology_id
                or not is_business_checkpoint_available(
                    selected_ontology_id,
                    ontology_version=selected_ontology_version,
                    workspace_id=workspace_id,
                )
            ):
                continue
        specs.append(spec)
    if include_solver:
        scoped_specs = get_scoped_tool_specs_for_context(
            selected_ontology_id=selected_ontology_id,
            selected_ontology_version=selected_ontology_version,
            workspace_id=workspace_id,
        )
        for spec in scoped_specs:
            if caller in spec.allowed_callers:
                specs.append(spec)
    return specs


def get_tools_schema(
    caller: ToolCaller,
    *,
    include_memory: bool = True,
    include_orchestration: bool = True,
    include_web_search: bool = False,
    include_interaction: bool = True,
    include_business_checkpoint: bool = True,
    include_solver: bool = True,
    include_script_references: bool = False,
    selected_ontology_id: Optional[str] = None,
    selected_ontology_version: Optional[str] = None,
    workspace_id: Optional[str] = None,
) -> List[Dict[str, Any]]:
    tool_specs = get_tool_specs_for_caller(
        caller,
        include_memory=include_memory,
        include_orchestration=include_orchestration,
        include_web_search=include_web_search,
        include_interaction=include_interaction,
        include_business_checkpoint=include_business_checkpoint,
        include_script_references=include_script_references,
        include_solver=include_solver,
        workspace_id=workspace_id,
        selected_ontology_id=selected_ontology_id,
        selected_ontology_version=selected_ontology_version,
    )
    return [
        get_tool_schema_for_context(
            spec,
            selected_ontology_id=selected_ontology_id,
            selected_ontology_version=selected_ontology_version,
            workspace_id=workspace_id,
        )
        for spec in tool_specs
    ]


def get_tool_schema_for_context(
    spec: BaseTool,
    *,
    selected_ontology_id: Optional[str] = None,
    selected_ontology_version: Optional[str] = None,
    workspace_id: Optional[str] = None,
) -> Dict[str, Any]:
    if spec.name == "execute_script":
        from agent.core.shared.tool_context import (
            current_ontology_preflight_tool_products_for_context,
        )

        admitted = current_ontology_preflight_tool_products_for_context(
            workspace_id=workspace_id,
            ontology_id=selected_ontology_id,
            ontology_version=selected_ontology_version,
        )
        if admitted is not None:
            if isinstance(admitted.execute_script_tool_schema, Mapping):
                return _mutable_schema_copy(admitted.execute_script_tool_schema)
            return _mutable_schema_copy(spec.schema)
        return build_execute_script_tool_schema(
            selected_ontology_id,
            selected_ontology_version=selected_ontology_version,
            workspace_id=workspace_id,
        )
    if spec.name == "ontology_context":
        return get_ontology_context_schema(structured_enabled=_evidence_visible(workspace_id, selected_ontology_id))
    if TOOL_SPECS.get(spec.name) is not spec:
        # Request-scoped plugin and placeholder cards: callers may mutate the
        # schema they receive, so never hand out the card's own mapping.
        return _mutable_schema_copy(spec.schema)
    return spec.schema


def _mutable_schema_copy(value: Any) -> Any:
    if isinstance(value, Mapping):
        return {str(key): _mutable_schema_copy(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_mutable_schema_copy(item) for item in value]
    return value


def get_regular_tools_schema(
    *,
    include_memory: bool = False,
    include_web_search: bool = False,
    workspace_id: Optional[str] = None,
    selected_ontology_id: Optional[str] = None,
) -> List[Dict[str, Any]]:
    schemas = []
    has_skills = _has_registered_skills(workspace_id=workspace_id)
    evidence_visible = _evidence_visible(workspace_id, selected_ontology_id)
    for spec in TOOL_SPECS.values():
        if spec.category not in {"regular", "business_data_search", "web_search"}:
            continue
        if spec.name == "skill" and not has_skills:
            continue
        if spec.category == "web_search" and not include_web_search:
            continue
        if spec.name == "ontology_evidence_search" and not evidence_visible:
            continue
        schemas.append(
            get_tool_schema_for_context(
                spec,
                selected_ontology_id=selected_ontology_id,
                workspace_id=workspace_id,
            )
        )
    if include_memory:
        schemas.extend(spec.schema for spec in TOOL_SPECS.values() if spec.category == "memory")
    return schemas


def get_universal_tools_schema(
    *,
    include_memory: bool = True,
    include_web_search: bool = False,
    include_interaction: bool = True,
    workspace_id: Optional[str] = None,
    selected_ontology_id: Optional[str] = None,
) -> List[Dict[str, Any]]:
    return get_tools_schema(
        "main",
        include_memory=include_memory,
        include_web_search=include_web_search,
        include_interaction=include_interaction,
        workspace_id=workspace_id,
        selected_ontology_id=selected_ontology_id,
    )


def _evidence_visible(workspace_id: Optional[str], selected_ontology_id: Optional[str]) -> bool:
    return is_ontology_evidence_search_visible(
        workspace_id=workspace_id,
        selected_ontology_id=selected_ontology_id,
    )


def _has_registered_skills(*, workspace_id: Optional[str] = None) -> bool:
    try:
        registry = get_skill_registry(workspace_id=workspace_id) if workspace_id else get_skill_registry()
        return bool(registry.list_skills())
    except Exception:
        logger.warning("Failed to inspect skill registry while building tool schemas", exc_info=True)
        # Schema generation can run before a default workspace is established.
        # Preserve the base registry in that indeterminate state; an explicitly
        # loaded empty registry still hides the skill tool.
        return True


# ============================================================================
# Tool lookup
# ============================================================================


_SCOPED_TOOL_POLICY_LIMIT = 512
# Request-scoped cards are not in TOOL_SPECS, so the Jiuwen scheduler cannot
# look them up by name alone.  Remember the concurrency metadata of every card
# handed out so scheduling follows what the card declared.
_SCOPED_TOOL_POLICIES: "OrderedDict[str, Tuple[bool, Optional[int]]]" = OrderedDict()
_SCOPED_TOOL_POLICIES_LOCK = threading.Lock()


def remember_scoped_tool_policies(specs: Iterable[BaseTool]) -> None:
    with _SCOPED_TOOL_POLICIES_LOCK:
        for spec in specs:
            _SCOPED_TOOL_POLICIES[str(spec.name)] = (
                bool(getattr(spec, "concurrency_safe", False)),
                getattr(spec, "max_parallelism", None),
            )
            _SCOPED_TOOL_POLICIES.move_to_end(str(spec.name))
        while len(_SCOPED_TOOL_POLICIES) > _SCOPED_TOOL_POLICY_LIMIT:
            _SCOPED_TOOL_POLICIES.popitem(last=False)


def get_scoped_tool_policy(tool_name: str) -> Optional[Tuple[bool, Optional[int]]]:
    with _SCOPED_TOOL_POLICIES_LOCK:
        return _SCOPED_TOOL_POLICIES.get(str(tool_name or ""))


def get_scoped_tool_specs_for_context(
    *,
    selected_ontology_id: Optional[str],
    selected_ontology_version: Optional[str],
    workspace_id: Optional[str],
) -> Tuple[BaseTool, ...]:
    """Cards bound to the selected package: plugin cards plus placeholders."""

    from plugin_api.extensions import get_plugin_registry

    registry = get_plugin_registry()
    specs: List[BaseTool] = []
    for provider in registry.tool_providers:
        specs.extend(
            provider.specs_for_context(
                workspace_id=workspace_id,
                package_id=selected_ontology_id,
                package_revision=selected_ontology_version,
            )
        )
    specs.extend(
        _placeholder_specs_for_context(
            registry,
            selected_ontology_id=selected_ontology_id,
            selected_ontology_version=selected_ontology_version,
            workspace_id=workspace_id,
            provided_specs=tuple(specs),
        )
    )
    remember_scoped_tool_policies(specs)
    return tuple(specs)


def _placeholder_specs_for_context(
    registry: Any,
    *,
    selected_ontology_id: Optional[str],
    selected_ontology_version: Optional[str],
    workspace_id: Optional[str],
    provided_specs: Tuple[BaseTool, ...] = (),
) -> Tuple[BaseTool, ...]:
    """Placeholders for declared plugin operations that cannot be served.

    Operations the admission marks unavailable (contract invalid, rejected)
    come from the pinned preflight product or the stored admission record --
    never from package bytes when a provider exists.  Operations whose mode
    has no provider get ``capability_not_registered``.  A provider card for
    the same operation key always wins over a placeholder.
    """

    package_id = str(selected_ontology_id or "").strip()
    revision = str(selected_ontology_version or "").strip()
    workspace = str(workspace_id or "").strip()
    if not package_id or not revision or not workspace:
        return ()
    from ontology.operation_execution import EXTENSION_EXECUTION_MODES

    provided_keys = _provided_operation_keys(provided_specs)
    placeholders: List[BaseTool] = []
    for operation_key, entry in sorted(
        _unavailable_admitted_operations(workspace, package_id, revision).items()
    ):
        mode = entry.get("execution_mode") or ""
        if operation_key in provided_keys or registry.provider_for_mode(mode) is None:
            continue
        placeholders.append(_admission_placeholder(operation_key, entry))
        provided_keys.add(operation_key)
    # With every plugin-owned mode provided there is nothing more to stand in
    # for, so the package is not read at all.
    if all(registry.provider_for_mode(mode) is not None for mode in EXTENSION_EXECUTION_MODES):
        return tuple(placeholders)
    for card in _unregistered_mode_placeholders(registry, package_id, revision, workspace):
        if card.operation_key not in provided_keys:
            placeholders.append(card)
    return tuple(placeholders)


def _provided_operation_keys(specs: Iterable[Any]) -> set[str]:
    keys: set[str] = set()
    for spec in specs:
        direct = getattr(spec, "operation_key", None)
        if isinstance(direct, str) and direct:
            keys.add(direct)
        binding_key = getattr(getattr(spec, "binding", None), "operation_key", None)
        if isinstance(binding_key, str) and binding_key:
            keys.add(binding_key)
        bindings = getattr(spec, "bindings", None)
        if isinstance(bindings, Mapping):
            for key in bindings:
                keys.add(str(key))
    return keys


def _unavailable_admitted_operations(workspace_id: str, package_id: str, revision: str) -> Dict[str, Dict[str, str]]:
    from agent.core.shared.tool_context import current_ontology_preflight_tool_products_for_context
    from ontology.plugin_admission import read_admission_record, unavailable_operations

    products = current_ontology_preflight_tool_products_for_context(
        workspace_id=workspace_id,
        ontology_id=package_id,
        ontology_version=revision,
    )
    admissions = getattr(products, "extension_admissions", None) if products is not None else None
    if admissions is None:
        try:
            admissions = read_admission_record(workspace_id, package_id, revision)
        except Exception:
            logger.debug("Admission record of %s@%s unreadable", package_id, revision, exc_info=True)
            admissions = None
    return unavailable_operations(admissions)


_ADMISSION_PLACEHOLDER_MESSAGES = {
    "capability_admission_rejected": "操作“{}”所在的知识包未通过插件安全校验，本次请求已停止。请联系管理员处理后重新导入。",
}
_DEFAULT_ADMISSION_PLACEHOLDER_MESSAGE = "操作“{}”的执行契约未通过校验，本次请求已停止。请联系管理员修正知识包后重新导入。"


def _admission_placeholder(operation_key: str, entry: Mapping[str, str]) -> BaseTool:
    from agent.tools.unavailable_capability import build_unavailable_tool

    code = str(entry.get("error_code") or "contract_invalid")
    template = _ADMISSION_PLACEHOLDER_MESSAGES.get(code, _DEFAULT_ADMISSION_PLACEHOLDER_MESSAGE)
    try:
        return build_unavailable_tool(
            operation_key,
            code=code,
            message=template.format(operation_key),
            execution_mode=str(entry.get("execution_mode") or ""),
            reason=code,
        )
    except ValueError:
        # A malformed code from a plugin must not hide the operation.
        return build_unavailable_tool(
            operation_key,
            code="contract_invalid",
            message=_DEFAULT_ADMISSION_PLACEHOLDER_MESSAGE.format(operation_key),
            execution_mode=str(entry.get("execution_mode") or ""),
            reason="contract_invalid",
        )


def _unregistered_mode_placeholders(
    registry: Any,
    package_id: str,
    revision: str,
    workspace_id: str,
) -> Tuple[Any, ...]:
    from agent.tools.unavailable_capability import placeholder_specs_for_package
    from ontology.ontology_catalog import get_ontology_manifest

    try:
        ontology, error = get_ontology_manifest(package_id, version=revision, workspace_id=workspace_id)
    except Exception:
        logger.debug("Placeholder cards skipped: package %s@%s unreadable", package_id, revision, exc_info=True)
        return ()
    if error or ontology is None or str(getattr(ontology, "schema_version", "") or "") != "0.2":
        return ()
    return placeholder_specs_for_package(
        Path(ontology.ontology_dir),
        package_revision=revision,
        has_provider=lambda mode: registry.provider_for_mode(mode) is not None,
    )


def get_tool_spec(
    tool_name: str,
    *,
    selected_ontology_id: Optional[str] = None,
    selected_ontology_version: Optional[str] = None,
    workspace_id: Optional[str] = None,
) -> Optional[BaseTool]:
    normalized_name = str(tool_name or "")
    static = TOOL_SPECS.get(normalized_name)
    if static is not None:
        return static
    matches: List[BaseTool] = []
    scoped_specs = get_scoped_tool_specs_for_context(
        selected_ontology_id=selected_ontology_id,
        selected_ontology_version=selected_ontology_version,
        workspace_id=workspace_id,
    )
    for spec in scoped_specs:
        if spec.name == normalized_name:
            matches.append(spec)
    return matches[0] if len(matches) == 1 else None


def is_builtin_tool_spec(spec: Any) -> bool:
    """Return whether ``spec`` is the registered built-in card, not a scoped or plugin card."""
    return spec is not None and TOOL_SPECS.get(str(getattr(spec, "name", "") or "")) is spec


def get_tool_schema(tool_name: str) -> Optional[Dict[str, Any]]:
    spec = get_tool_spec(tool_name)
    return spec.schema if spec else None


def get_tool_function(tool_name: str) -> Optional[Callable[..., Any]]:
    spec = get_tool_spec(tool_name)
    return spec.handler if spec else None


def get_tool_category(tool_name: str) -> str:
    spec = get_tool_spec(tool_name)
    return spec.category if spec else "unknown"


def is_tool_available(tool_name: str) -> bool:
    return str(tool_name or "") in TOOL_SPECS


def is_tool_allowed(tool_name: str, caller: ToolCaller) -> bool:
    spec = get_tool_spec(tool_name)
    return bool(spec and caller in spec.allowed_callers)


# ============================================================================
# Tool call parsing and validation
# ============================================================================


def parse_tool_call(tool_call: Dict[str, Any]) -> Tuple[str, Dict[str, Any], Optional[str]]:
    func_info = tool_call.get("function", {}) or {}
    name = str(func_info.get("name") or "")
    args_str = func_info.get("arguments", "{}")
    tool_call_id = tool_call.get("id")
    parsed_args = _loads_json_object_loose(args_str)
    if parsed_args is None and str(args_str or "").strip():
        args = {_ARGUMENT_PARSE_ERROR_KEY: str(args_str)}
    else:
        args = parsed_args or {}
    return name, args, tool_call_id


def validate_tool_arguments(
    tool_name: str,
    args: Optional[Dict[str, Any]],
    *,
    tool_schema: Optional[Dict[str, Any]] = None,
) -> Optional[str]:
    schema = tool_schema or get_tool_schema(tool_name)
    if not schema:
        return None

    parameters = schema.get("function", {}).get("parameters") or {}
    properties = parameters.get("properties") or {}
    required_fields = list(parameters.get("required") or [])
    payload = dict(args or {})

    # ontology_context 'asset' is validated by the tool handler (checkpoint key
    # constraint); the request-visible text schema deliberately strips it from
    # the resource enum in evidence-off mode, so exempt it from enum
    # enforcement here to keep the legacy asset resource callable.
    if tool_name == "ontology_context" and str(payload.get("resource") or "").strip() == "asset":
        resource_schema = properties.get("resource")
        if isinstance(resource_schema, dict):
            resource_schema.pop("enum", None)

    parse_error = payload.get(_ARGUMENT_PARSE_ERROR_KEY)
    if parse_error is not None:
        preview = str(parse_error)
        if len(preview) > 240:
            preview = "{}...".format(preview[:240])
        return (
            "Error: Tool '{}' arguments are not valid JSON object. "
            "Call the tool again with arguments matching the schema. Received: {}"
        ).format(tool_name, preview)

    missing_fields = [field for field in required_fields if _is_missing_required_tool_argument(payload.get(field))]
    if missing_fields:
        example_payload = {
            field: (
                payload[field]
                if field in payload and not _is_missing_required_tool_argument(payload.get(field))
                else _example_value_for_property(field, properties.get(field) or {})
            )
            for field in required_fields
        }

        return (
            "Error: Tool '{}' missing required argument(s): {}. "
            "Call the tool again with a non-empty JSON object, for example {}."
        ).format(
            tool_name,
            ", ".join(missing_fields),
            json.dumps(example_payload, ensure_ascii=False),
        )

    validation_errors = _validate_schema_value(payload, parameters, path="arguments")
    if validation_errors:
        return "Error: Tool '{}' invalid argument(s): {}.".format(
            tool_name,
            "; ".join(validation_errors[:5]),
        )
    return None


# ============================================================================
# Internal helpers
# ============================================================================


def _is_missing_required_tool_argument(value: Any) -> bool:
    if value is None:
        return True
    if isinstance(value, str):
        return not value.strip()
    return False


def _example_value_for_property(field_name: str, prop_schema: Dict[str, Any]) -> Any:
    field_type = str(prop_schema.get("type") or "").strip().lower()
    if field_type == "string":
        return "<{}>".format(field_name)
    if field_type == "integer":
        return 1
    if field_type == "number":
        return 1
    if field_type == "boolean":
        return True
    if field_type == "array":
        return []
    if field_type == "object":
        return {}
    return "<value>"


def _validate_schema_value(value: Any, schema: Dict[str, Any], *, path: str) -> List[str]:
    errors: List[str] = []
    one_of = schema.get("oneOf")
    if isinstance(one_of, list):
        branch_errors = [
            _validate_schema_value(value, branch, path=path) for branch in one_of if isinstance(branch, dict)
        ]
        matching = sum(not branch for branch in branch_errors)
        if matching != 1:
            errors.append("{} must match exactly one oneOf branch".format(path))
            return errors

    expected_type = schema.get("type")
    if expected_type and not _matches_json_type(value, str(expected_type)):
        return ["{} must be {}".format(path, expected_type)]

    enum_values = schema.get("enum")
    if isinstance(enum_values, list) and value not in enum_values:
        errors.append("{} must be one of {}".format(path, json.dumps(enum_values, ensure_ascii=False)))
        return errors

    if "const" in schema and value != schema.get("const"):
        return ["{} must equal the oneOf discriminator".format(path)]

    if isinstance(value, (int, float)) and not isinstance(value, bool):
        minimum = schema.get("minimum")
        maximum = schema.get("maximum")
        if isinstance(minimum, (int, float)) and value < minimum:
            errors.append("{} must be at least {}".format(path, minimum))
        if isinstance(maximum, (int, float)) and value > maximum:
            errors.append("{} must be at most {}".format(path, maximum))

    if isinstance(value, dict):
        properties = schema.get("properties") or {}
        required = schema.get("required") or []
        for field in required:
            if field not in value:
                errors.append("{}.{} is required".format(path, field))
        if schema.get("additionalProperties") is False:
            unexpected = sorted(str(key) for key in value if key not in properties)
            if unexpected:
                errors.append("{} has unexpected field(s): {}".format(path, ", ".join(unexpected)))
        for key, item in value.items():
            child_schema = properties.get(key)
            if isinstance(child_schema, dict):
                errors.extend(_validate_schema_value(item, child_schema, path="{}.{}".format(path, key)))

    if isinstance(value, list):
        min_items = schema.get("minItems")
        if isinstance(min_items, int) and len(value) < min_items:
            errors.append("{} must contain at least {} item(s)".format(path, min_items))
        item_schema = schema.get("items")
        if isinstance(item_schema, dict):
            for index, item in enumerate(value):
                errors.extend(_validate_schema_value(item, item_schema, path="{}[{}]".format(path, index)))
    return errors


def _matches_json_type(value: Any, expected_type: str) -> bool:
    if expected_type == "object":
        return isinstance(value, dict)
    if expected_type == "array":
        return isinstance(value, list)
    if expected_type == "string":
        return isinstance(value, str)
    if expected_type == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if expected_type == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool)
    if expected_type == "boolean":
        return isinstance(value, bool)
    if expected_type == "null":
        return value is None
    return True
