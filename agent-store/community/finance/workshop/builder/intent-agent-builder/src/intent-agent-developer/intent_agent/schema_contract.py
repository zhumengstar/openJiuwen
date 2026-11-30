"""Strict Router configuration schema and template validation."""

from __future__ import annotations

import copy
import json
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path
from types import MappingProxyType
from typing import Any

import yaml  # type: ignore[import-untyped]
from jsonschema import Draft202012Validator  # type: ignore[import-untyped]
from jsonschema.exceptions import SchemaError  # type: ignore[import-untyped]

from .descriptor import RouterDescriptor


class RouterContractError(ValueError):
    """A schema, template, or Router configuration violates its contract."""


_SUPPORTED_KEYWORDS = {
    "$defs",
    "$id",
    "$ref",
    "$schema",
    "additionalProperties",
    "allOf",
    "anyOf",
    "const",
    "default",
    "description",
    "enum",
    "examples",
    "exclusiveMaximum",
    "exclusiveMinimum",
    "format",
    "items",
    "maxItems",
    "maxLength",
    "maximum",
    "minItems",
    "minLength",
    "minimum",
    "not",
    "oneOf",
    "pattern",
    "properties",
    "required",
    "title",
    "type",
    "x-env-placeholder",
}
_SCHEMA_MAP_KEYWORDS = {"$defs", "properties"}
_SCHEMA_LIST_KEYWORDS = {"allOf", "anyOf", "oneOf"}
_SCHEMA_SINGLE_KEYWORDS = {"items", "not"}


def _read_only_object(entries: list[tuple[str, Any]]) -> Mapping[str, Any]:
    return MappingProxyType(dict(entries))


def _mutable_object(entries: list[tuple[str, Any]]) -> dict[str, Any]:
    return dict(entries)


def _json_convert(
    value: Any,
    *,
    sequence_types: tuple[type[Any], ...],
    object_factory: Callable[[list[tuple[str, Any]]], Any],
    sequence_factory: Callable[[list[Any]], Any],
    copy_leaves: bool,
) -> Any:
    if isinstance(value, Mapping):
        entries: list[tuple[str, Any]] = []
        for key, nested_value in value.items():
            entries.append(
                (
                    str(key),
                    _json_convert(
                        nested_value,
                        sequence_types=sequence_types,
                        object_factory=object_factory,
                        sequence_factory=sequence_factory,
                        copy_leaves=copy_leaves,
                    ),
                )
            )
        return object_factory(entries)

    if isinstance(value, sequence_types):
        converted_items = [
            _json_convert(
                nested_value,
                sequence_types=sequence_types,
                object_factory=object_factory,
                sequence_factory=sequence_factory,
                copy_leaves=copy_leaves,
            )
            for nested_value in value
        ]
        return sequence_factory(converted_items)

    return copy.deepcopy(value) if copy_leaves else value


def _freeze_json(value: Any) -> Any:
    """Build the read-only representation stored by a Router contract."""

    return _json_convert(
        value,
        sequence_types=(list,),
        object_factory=_read_only_object,
        sequence_factory=tuple,
        copy_leaves=False,
    )


def _thaw_json(value: Any) -> Any:
    """Build the mutable validation payload from a Router contract value."""

    return _json_convert(
        value,
        sequence_types=(list, tuple),
        object_factory=_mutable_object,
        sequence_factory=list,
        copy_leaves=True,
    )


def _schema_path(parts: Sequence[str]) -> str:
    return "$" + "".join(f".{part}" for part in parts)


def _check_supported_schema(schema: object, path: tuple[str, ...] = ()) -> None:
    if isinstance(schema, bool):
        return
    if not isinstance(schema, Mapping):
        raise RouterContractError(f"schema at {_schema_path(path)} must be an object")

    unknown = set(schema) - _SUPPORTED_KEYWORDS
    if unknown:
        raise RouterContractError(f"unsupported schema keyword at {_schema_path(path)}: {', '.join(sorted(unknown))}")

    declares_object_type = schema.get("type") == "object"
    declares_properties = "properties" in schema
    is_object_schema = declares_object_type or declares_properties
    forbids_extra_properties = schema.get("additionalProperties") is False
    if is_object_schema and not forbids_extra_properties:
        raise RouterContractError(f"object schema at {_schema_path(path)} must set additionalProperties to false")

    has_env_placeholder = "x-env-placeholder" in schema
    placeholder_is_enabled = schema.get("x-env-placeholder") is True
    is_string_schema = schema.get("type") == "string"
    if has_env_placeholder and not all((placeholder_is_enabled, is_string_schema)):
        raise RouterContractError(f"x-env-placeholder at {_schema_path(path)} requires type string and value true")

    for keyword in _SCHEMA_MAP_KEYWORDS:
        values = schema.get(keyword)
        if values is None:
            continue
        if not isinstance(values, Mapping):
            raise RouterContractError(f"{keyword} at {_schema_path(path)} must be an object")
        for name, nested in values.items():
            _check_supported_schema(nested, (*path, str(name)))

    for keyword in _SCHEMA_LIST_KEYWORDS:
        values = schema.get(keyword)
        if values is None:
            continue
        if not isinstance(values, Sequence) or isinstance(values, (str, bytes)):
            raise RouterContractError(f"{keyword} at {_schema_path(path)} must be an array")
        for index, nested in enumerate(values):
            _check_supported_schema(nested, (*path, f"{keyword}[{index}]"))

    for keyword in _SCHEMA_SINGLE_KEYWORDS:
        nested = schema.get(keyword)
        if nested is not None:
            _check_supported_schema(nested, (*path, keyword))


def _load_json_schema(path: Path) -> Mapping[str, Any]:
    try:
        loaded = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise RouterContractError(f"{path}: schema cannot be read") from exc
    if not isinstance(loaded, Mapping):
        raise RouterContractError(f"{path}: schema must be an object")
    return loaded


def _load_yaml_template(path: Path) -> Mapping[str, Any]:
    try:
        loaded = yaml.safe_load(path.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError) as exc:
        raise RouterContractError(f"{path}: template cannot be read") from exc
    if not isinstance(loaded, Mapping):
        raise RouterContractError(f"{path}: template must be an object")
    return loaded


def _validation_path(error: Any) -> str:
    parts = [str(part) for part in error.absolute_path]
    if error.validator == "required" and isinstance(error.instance, Mapping):
        missing = [str(name) for name in error.validator_value if name not in error.instance]
        if missing:
            parts.append(min(missing))
    elif error.validator == "additionalProperties" and isinstance(
        error.instance,
        Mapping,
    ):
        allowed = set(error.schema.get("properties", {}))
        unknown = sorted(str(name) for name in set(error.instance) - allowed)
        if unknown:
            parts.append(unknown[0])
    return _schema_path(parts)


@dataclass(frozen=True, slots=True)
class RouterConfigContract:
    """One descriptor's strict schema and validated minimal template."""

    descriptor: RouterDescriptor
    schema: Mapping[str, Any]
    template: Mapping[str, Any]
    _validator: Draft202012Validator

    @classmethod
    def from_descriptor(cls, descriptor: RouterDescriptor) -> RouterConfigContract:
        schema = _load_json_schema(descriptor.schema_path)
        _check_supported_schema(schema)
        if schema.get("type") != "object":
            raise RouterContractError("Router configuration schema must use type object")
        try:
            Draft202012Validator.check_schema(schema)
        except SchemaError as exc:
            raise RouterContractError("Router configuration schema is invalid") from exc

        validator = Draft202012Validator(schema)
        template = _load_yaml_template(descriptor.template_path)
        contract = cls(
            descriptor=descriptor,
            schema=_freeze_json(copy.deepcopy(dict(schema))),
            template=_freeze_json(copy.deepcopy(dict(template))),
            _validator=validator,
        )
        contract.validate(template)
        return contract

    def validate(self, value: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(value, Mapping):
            raise RouterContractError("configuration at $ must be an object")
        normalized = _thaw_json(value)
        errors = sorted(
            self._validator.iter_errors(normalized),
            key=lambda error: tuple(str(part) for part in error.absolute_path),
        )
        if errors:
            first = errors[0]
            raise RouterContractError(f"configuration violates {first.validator} at {_validation_path(first)}")
        return normalized
