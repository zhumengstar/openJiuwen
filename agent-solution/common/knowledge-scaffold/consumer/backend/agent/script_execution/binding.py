# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Canonical parameter binding and CLI construction for script execution.

Before this module existed the agent tool (``agent.tools.execute_script``) and
the direct/deterministic branch carried two near-identical implementations of:

* runtime/business parameter separation,
* ``<placeholder>``/``<runtime.xxx>`` resolution,
* type conversion and JSON encoding,
* CLI flag/value assembly,
* reserved runtime-parameter protection.

Both entries now call :func:`bind_script_cli_args`; the adapters only map the
shared :class:`ScriptCliBinding` onto their historical return shapes.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set, Tuple

from agent.script_execution import parameters as script_parameters_module
from agent.script_execution.placeholders import (
    canonical_runtime_key,
    context_lookup,
    is_optional_placeholder,
    is_runtime_placeholder,
    runtime_context_field,
    runtime_placeholder_argument_keys,
    runtime_placeholder_key,
)


@dataclass
class ScriptCliBinding:
    """Result of binding catalog parameters to concrete CLI arguments.

    ``invalid`` holds validation problems (unsupported runtime parameters,
    unknown arguments, conversion failures).  ``missing`` holds required
    business parameter labels the caller did not supply.  Callers render the
    messages differently, so the core keeps the raw lists instead of a single
    pre-formatted error string.
    """

    cli_args: List[str] = field(default_factory=list)
    missing: List[str] = field(default_factory=list)
    invalid: List[str] = field(default_factory=list)


def bind_script_cli_args(
    *,
    script_args: Sequence[str] = (),
    script_parameters: Sequence[Mapping[str, Any]] = (),
    arguments: Optional[Mapping[str, Any]] = None,
    runtime_context: Any = None,
    canonicalize_structured: bool = False,
    default_values: bool = True,
) -> ScriptCliBinding:
    """Build the complete CLI argument list for one script invocation.

    Parameters
    ----------
    script_args:
        Legacy flat catalog (``["--flag", "<placeholder>"]``).
    script_parameters:
        Structured catalog.  Takes precedence when non-empty.
    arguments:
        Business input values keyed by catalog parameter name/alias.
    runtime_context:
        Backend-owned runtime identity/context.  A value supplied here always
        wins over a forged business argument with the same alias.
    canonicalize_structured:
        Encode structured values with the deterministic canonical JSON contract
        instead of the legacy ``json.dumps`` representation.
    default_values:
        Apply catalog ``default`` values for omitted optional parameters.

    Arguments the catalog does not declare are always rejected: forwarding or
    dropping them silently would let a caller execute a script with a CLI the
    catalog never admitted.
    """
    resolved_arguments: Dict[str, Any] = dict(arguments or {})
    if script_parameters:
        return _bind_structured_parameters(
            script_parameters=script_parameters,
            arguments=resolved_arguments,
            runtime_context=runtime_context,
            canonicalize_structured=canonicalize_structured,
            default_values=default_values,
        )
    return _bind_legacy_arguments(
        script_args=script_args,
        arguments=resolved_arguments,
        runtime_context=runtime_context,
        canonicalize_structured=canonicalize_structured,
    )


# ---------------------------------------------------------------------------
# Structured catalog path
# ---------------------------------------------------------------------------


def _bind_structured_parameters(
    *,
    script_parameters: Sequence[Mapping[str, Any]],
    arguments: Mapping[str, Any],
    runtime_context: Any,
    canonicalize_structured: bool,
    default_values: bool,
) -> ScriptCliBinding:
    result: List[str] = []
    consumed: Set[str] = set()
    missing: List[str] = []
    invalid: List[str] = []

    for parameter in script_parameters:
        name = parameter_name(parameter)
        if not name:
            continue
        flag = str(parameter.get("flag") or "").strip()
        required = bool(parameter.get("required", True))
        runtime_owned = script_parameters_module.is_runtime_parameter(parameter)
        runtime_field = (
            script_parameters_module.runtime_parameter_field(parameter)
            if runtime_owned
            else None
        )

        if runtime_owned:
            # User-supplied runtime aliases are consumed but never trusted; the
            # backend runtime context stays authoritative.
            for candidate in script_parameters_module.script_parameter_argument_keys(parameter):
                if candidate in arguments:
                    consumed.add(candidate)
            if not runtime_field:
                invalid.append("Unsupported runtime parameter '{}'".format(name))
                continue
            context_field = runtime_context_field(runtime_field) or runtime_field
            value = context_lookup(runtime_context, context_field)
        else:
            value, matched_key = resolve_parameter_value(parameter, arguments)
            if matched_key:
                consumed.add(matched_key)

        if value is None:
            if runtime_owned:
                if required:
                    invalid.append("Runtime context missing '{}'".format(runtime_field))
                continue
            if default_values and "default" in parameter and parameter.get("default") is not None:
                value = parameter.get("default")
            elif required:
                missing.append(parameter_label(parameter))
                continue
            else:
                continue

        if bool(parameter.get("multiple", False)):
            values = coerce_multiple_values(value)
            if not values:
                if required:
                    missing.append(parameter_label(parameter))
                continue
            for item in values:
                converted, error = convert_parameter_value(
                    item,
                    parameter,
                    canonicalize_structured=canonicalize_structured,
                )
                if error:
                    invalid.append("{}: {}".format(name, error))
                    continue
                script_parameters_module.append_script_parameter_cli_argument(
                    result, parameter=parameter, flag=flag, value=converted
                )
            continue

        if isinstance(value, (list, tuple, set, dict)) and not accepts_structured_value(parameter):
            invalid.append("{} does not accept multiple values".format(name))
            continue
        converted, error = convert_parameter_value(
            value,
            parameter,
            canonicalize_structured=canonicalize_structured,
        )
        if error:
            invalid.append("{}: {}".format(name, error))
            continue
        script_parameters_module.append_script_parameter_cli_argument(
            result, parameter=parameter, flag=flag, value=converted
        )

    _record_unknown_arguments(
        arguments=arguments,
        consumed=consumed,
        invalid=invalid,
    )
    return ScriptCliBinding(cli_args=result, missing=missing, invalid=invalid)


def _record_unknown_arguments(
    *,
    arguments: Mapping[str, Any],
    consumed: Set[str],
    invalid: List[str],
) -> None:
    """Report arguments the structured catalog never declared."""
    for key, value in arguments.items():
        if value is None or str(key) in consumed:
            continue
        invalid.append("Unknown argument '{}'".format(key))


# ---------------------------------------------------------------------------
# Legacy flat catalog path
# ---------------------------------------------------------------------------


def _bind_legacy_arguments(
    *,
    script_args: Sequence[str],
    arguments: Mapping[str, Any],
    runtime_context: Any,
    canonicalize_structured: bool,
) -> ScriptCliBinding:
    if not script_args and arguments:
        unknown = sorted(str(key) for key, value in arguments.items() if value is not None)
        if unknown:
            return ScriptCliBinding(
                cli_args=[],
                missing=[],
                invalid=["Operation '{}' declares no parameters".format(unknown[0])],
            )

    result: List[str] = []
    consumed: Set[str] = set()
    missing: List[str] = []
    invalid: List[str] = []
    index = 0
    while index < len(script_args):
        item = str(script_args[index])
        if not item.startswith("--"):
            index += 1
            continue

        result.append(item)
        placeholder = str(script_args[index + 1]) if index + 1 < len(script_args) else ""
        value, matched_key = resolve_placeholder(
            placeholder=placeholder,
            arguments=arguments,
            runtime_context=runtime_context,
        )
        if value is not None:
            converted, error = convert_legacy_value(value, canonicalize_structured=canonicalize_structured)
            if error:
                invalid.append(error)
            else:
                result.append(converted)
                if matched_key:
                    consumed.add(matched_key)
        elif is_runtime_placeholder(placeholder):
            # Runtime values are backend-owned.  Pop the flag that was already
            # added and report an incomplete backend context.
            if result and result[-1] == item:
                result.pop()
            raw_key = runtime_placeholder_key(placeholder)
            declared_runtime_key = (
                canonical_runtime_key(raw_key) if raw_key else str(placeholder).strip()
            )
            runtime_key = script_parameters_module.runtime_parameter_field(
                {"runtime": True, "placeholder": placeholder}
            )
            if runtime_key is None:
                invalid.append("Unsupported runtime parameter '{}'".format(declared_runtime_key))
            elif context_lookup(runtime_context, runtime_context_field(runtime_key) or runtime_key) is None:
                invalid.append("Runtime context missing '{}'".format(runtime_key))
            for candidate in {
                declared_runtime_key,
                declared_runtime_key.replace("_", "-"),
                "--" + declared_runtime_key.replace("_", "-"),
                *runtime_placeholder_argument_keys(placeholder, flag=item),
            }:
                if candidate in arguments:
                    consumed.add(candidate)
        elif is_optional_placeholder(placeholder):
            # Optional parameter not provided -- remove the flag and skip.
            if result and result[-1] == item:
                result.pop()
        elif placeholder.startswith("<") and placeholder.endswith(">"):
            missing.append(placeholder[1:-1].strip())
        index += 2 if placeholder and not placeholder.startswith("--") else 1

    if invalid:
        return ScriptCliBinding(cli_args=[], missing=missing, invalid=invalid)
    if result:
        # Unified legacy contract: once a declared flag resolved, unconsumed
        # business keys are ignored rather than appended as unknown flags.
        return ScriptCliBinding(cli_args=result, missing=missing, invalid=[])

    for key, value in arguments.items():
        if value is None or str(key) in consumed:
            continue
        converted, error = convert_legacy_value(value, canonicalize_structured=canonicalize_structured)
        if error:
            invalid.append(error)
            continue
        result.extend(_flag_value_pair(str(key), converted))
    return ScriptCliBinding(cli_args=result, missing=missing, invalid=invalid)


def resolve_placeholder(
    *,
    placeholder: str,
    arguments: Mapping[str, Any],
    runtime_context: Any = None,
) -> Tuple[Optional[Any], Optional[str]]:
    """Resolve one flat-catalog placeholder to ``(value, matched_key)``."""
    stripped = str(placeholder or "").strip()
    raw_runtime_key = runtime_placeholder_key(stripped)
    if raw_runtime_key is not None:
        runtime_key = script_parameters_module.runtime_parameter_field(
            {"runtime": True, "placeholder": stripped}
        )
        if runtime_key is None:
            return None, None
        value = context_lookup(runtime_context, runtime_context_field(runtime_key) or runtime_key)
        return (value, None) if value is not None else (None, None)

    candidates: List[str] = []
    if stripped.startswith("<") and stripped.endswith(">"):
        placeholder_key = stripped[1:-1].strip()
        if placeholder_key.startswith("?"):
            placeholder_key = placeholder_key[1:]
        candidates.extend(
            [
                placeholder_key,
                placeholder_key.replace("-", "_"),
                placeholder_key.replace("_", "-"),
            ]
        )
    for candidate in candidates:
        if candidate in arguments:
            return arguments[candidate], candidate
    if stripped.startswith("--") or stripped.startswith("<"):
        return None, None
    if stripped:
        # Legacy catalogs may carry fixed literal values alongside placeholders,
        # for example ["--mode", "standard"]. Preserve them in both entries.
        return stripped, None
    return None, None


# ---------------------------------------------------------------------------
# Extraction / protection helpers used by routing and deterministic admission
# ---------------------------------------------------------------------------


def extract_business_placeholder_keys(
    script_args: Sequence[str] = (),
    script_parameters: Sequence[Mapping[str, Any]] = (),
) -> Set[str]:
    """Extract declared business placeholder keys from script definitions."""
    if script_parameters:
        keys: Set[str] = set()
        for parameter in script_parameters:
            if not script_parameters_module.is_runtime_parameter(parameter):
                keys.update(script_parameters_module.script_parameter_argument_keys(parameter))
        return keys

    keys = set()
    for item in script_args:
        stripped = str(item).strip()
        if stripped.startswith("--"):
            flag_key = stripped.lstrip("-")
            keys.update({stripped, flag_key, flag_key.replace("-", "_")})
            continue
        if not stripped.startswith("<") or not stripped.endswith(">"):
            continue
        if is_runtime_placeholder(stripped):
            continue
        key = stripped[1:-1].strip()
        if key.startswith("?"):
            key = key[1:]
        if key:
            keys.update({key, key.replace("-", "_"), key.replace("_", "-")})
    return keys


def extract_runtime_requirements(
    script_args: Sequence[str] = (),
    script_parameters: Sequence[Mapping[str, Any]] = (),
) -> List[str]:
    """Extract required runtime context fields for routing admission."""
    if script_parameters:
        requirements: List[str] = []
        for parameter in script_parameters:
            if not bool(parameter.get("required", True)) or not script_parameters_module.is_runtime_parameter(
                parameter
            ):
                continue
            field_name = script_parameters_module.runtime_parameter_field(parameter)
            requirements.append(
                field_name or "unsupported_runtime:{}".format(parameter_name(parameter) or "<unnamed>")
            )
        return requirements

    requirements = []
    for item in script_args:
        raw_key = runtime_placeholder_key(str(item))
        if raw_key is None:
            continue
        canonical_key = canonical_runtime_key(raw_key)
        if runtime_context_field(canonical_key) is not None:
            requirements.append(canonical_key)
    return requirements


def extract_runtime_argument_keys(
    script_args: Sequence[str] = (),
    script_parameters: Sequence[Mapping[str, Any]] = (),
) -> Set[str]:
    """Return every request-facing key reserved for runtime injection."""
    if script_parameters:
        keys: Set[str] = set()
        for parameter in script_parameters:
            if not script_parameters_module.is_runtime_parameter(parameter):
                continue
            keys.update(script_parameters_module.script_parameter_argument_keys(parameter))
            runtime_field = script_parameters_module.runtime_parameter_field(parameter)
            if runtime_field:
                keys.update(runtime_placeholder_argument_keys("<runtime.{}>".format(runtime_field)))
        return keys

    keys = set()
    args_list = list(script_args)
    for index, item in enumerate(args_list):
        placeholder = str(item).strip()
        if not is_runtime_placeholder(placeholder):
            continue
        flag = ""
        if index > 0 and str(args_list[index - 1]).strip().startswith("--"):
            flag = str(args_list[index - 1]).strip()
        keys.update(runtime_placeholder_argument_keys(placeholder, flag=flag))
    return keys


def protect_deterministic_runtime_parameters(
    script_parameters: Sequence[Mapping[str, Any]],
) -> List[Mapping[str, Any]]:
    """Force identity-bearing catalog aliases to use trusted runtime values."""
    protected_parameters: List[Mapping[str, Any]] = []
    for parameter in script_parameters:
        reserved_field = script_parameters_module.runtime_reserved_parameter_field(parameter)
        if reserved_field is None:
            protected_parameters.append(parameter)
            continue
        protected = dict(parameter)
        protected["runtime"] = reserved_field
        protected["source"] = "runtime"
        protected_parameters.append(protected)
    return protected_parameters


def protect_deterministic_script_args(script_args: Sequence[str]) -> List[str]:
    """Convert reserved legacy flags/placeholders to runtime placeholders."""
    protected: List[str] = []
    args = [str(item) for item in script_args]
    index = 0
    while index < len(args):
        item = args[index]
        flag_field = script_parameters_module.runtime_reserved_parameter_field({"flag": item})
        if item.startswith("--") and flag_field is not None:
            protected.extend([item, "<runtime.{}>".format(flag_field)])
            index += 1
            if index < len(args) and not args[index].startswith("--"):
                index += 1
            continue
        placeholder_field = script_parameters_module.runtime_reserved_parameter_field(
            {"placeholder": item}
        )
        if placeholder_field is not None:
            protected.append("<runtime.{}>".format(placeholder_field))
        else:
            protected.append(item)
        index += 1
    return protected


# ---------------------------------------------------------------------------
# Value conversion helpers
# ---------------------------------------------------------------------------


def parameter_name(parameter: Mapping[str, Any]) -> str:
    return str(parameter.get("name") or "").strip()


def parameter_label(parameter: Mapping[str, Any]) -> str:
    description = str(parameter.get("description") or "").strip()
    return description or parameter_name(parameter)


def resolve_parameter_value(
    parameter: Mapping[str, Any],
    arguments: Mapping[str, Any],
) -> Tuple[Optional[Any], Optional[str]]:
    for candidate in script_parameters_module.script_parameter_argument_keys(parameter):
        if candidate in arguments:
            return arguments[candidate], candidate
    return None, None


def coerce_multiple_values(value: Any) -> List[Any]:
    if isinstance(value, (list, tuple, set)):
        return [item for item in value if item is not None]
    return [value]


# Declared JSON parameter type -> (required container, failure label).  A
# ``None`` container accepts any JSON document, which is what ``json`` means.
_JSON_PARAMETER_SHAPES: Mapping[str, Tuple[Optional[type], str]] = {
    "array": (list, "expected array"),
    "list": (list, "expected array"),
    "object": (dict, "expected object"),
    "dict": (dict, "expected object"),
    "json": (None, "expected JSON"),
}


def _parameter_type(parameter: Mapping[str, Any]) -> str:
    return str(parameter.get("type") or "string").strip().lower()


def _json_parameter_shape(parameter_type: str) -> Optional[Tuple[Optional[type], str]]:
    """Return the container contract for one declared type, or ``None``."""
    shape = _JSON_PARAMETER_SHAPES.get(parameter_type)
    if shape is None and parameter_type.endswith("[]"):
        shape = _JSON_PARAMETER_SHAPES["array"]
    return shape


def _convert_json_parameter_value(
    value: Any,
    *,
    container: Optional[type],
    error: str,
    canonicalize_structured: bool,
) -> Tuple[Optional[str], Optional[str]]:
    """Convert one value for a declared JSON parameter, reporting *error* on any mismatch."""
    parsed = value
    if isinstance(value, str):
        try:
            parsed = json.loads(value)
        except json.JSONDecodeError:
            return None, error
    if container is list and isinstance(parsed, (tuple, set)):
        parsed = list(parsed)
    if container is not None and not isinstance(parsed, container):
        return None, error
    try:
        return serialize_json_cli_value(parsed, canonicalize=canonicalize_structured), None
    except (TypeError, ValueError):
        return None, error


def convert_parameter_value(
    value: Any,
    parameter: Mapping[str, Any],
    *,
    canonicalize_structured: bool = False,
) -> Tuple[Optional[str], Optional[str]]:
    """Convert a resolved parameter to its CLI string representation."""
    parameter_type = _parameter_type(parameter)
    if parameter_type == "string" and isinstance(value, (list, tuple, set, dict)):
        serializable = list(value) if isinstance(value, (tuple, set)) else value
        try:
            return serialize_json_cli_value(serializable, canonicalize=canonicalize_structured), None
        except (TypeError, ValueError):
            return None, "expected string or JSON-serializable structured value"
    shape = _json_parameter_shape(parameter_type)
    if shape is not None:
        container, error = shape
        return _convert_json_parameter_value(
            value,
            container=container,
            error=error,
            canonicalize_structured=canonicalize_structured,
        )
    if parameter_type in ("int", "integer"):
        try:
            return str(int(value)), None
        except (TypeError, ValueError):
            return None, "expected integer"
    if parameter_type in ("float", "number"):
        try:
            return script_parameters_module.format_script_number(value), None
        except (TypeError, ValueError, OverflowError):
            return None, "expected number"
    if parameter_type in {"bool", "boolean"}:
        if isinstance(value, bool):
            return str(value).lower(), None
        normalized = str(value).strip().lower()
        if normalized in {"true", "1", "yes", "y"}:
            return "true", None
        if normalized in {"false", "0", "no", "n"}:
            return "false", None
        return None, "expected boolean"
    return str(value), None


def convert_legacy_value(
    value: Any,
    *,
    canonicalize_structured: bool,
) -> Tuple[str, Optional[str]]:
    if canonicalize_structured and isinstance(value, (list, tuple, set, dict)):
        serializable = list(value) if isinstance(value, (tuple, set)) else value
        try:
            return serialize_json_cli_value(serializable, canonicalize=True), None
        except (TypeError, ValueError):
            return "", "legacy argument is not canonical JSON"
    # Legacy metadata may omit a parameter type. Normalize native numeric
    # values consistently, but leave numeric-looking strings untouched.
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        try:
            return script_parameters_module.format_script_number(value), None
        except (TypeError, ValueError, OverflowError):
            return "", "legacy numeric argument is invalid"
    return str(value), None


def serialize_json_cli_value(value: Any, *, canonicalize: bool) -> str:
    if canonicalize:
        from ontology.operation_execution import canonical_json_bytes

        return canonical_json_bytes(value).decode("utf-8")
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def is_json_collection_parameter(parameter: Mapping[str, Any]) -> bool:
    return _json_parameter_shape(_parameter_type(parameter)) is not None


def accepts_structured_value(parameter: Mapping[str, Any]) -> bool:
    return _parameter_type(parameter) == "string" or is_json_collection_parameter(parameter)


def _flag_value_pair(key: str, value: str) -> List[str]:
    flag = key if key.startswith("--") else "--{}".format(key.replace("_", "-"))
    return [flag, value]
