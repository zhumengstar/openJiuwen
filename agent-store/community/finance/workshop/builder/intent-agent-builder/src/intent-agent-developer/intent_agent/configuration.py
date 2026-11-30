"""Public IntentAgent configuration envelope and secret-safe resolution."""

from __future__ import annotations

import copy
import re
from collections.abc import Mapping
from dataclasses import dataclass
from types import MappingProxyType
from typing import Any

from .contracts import IntentMode
from .descriptor import RouterDescriptorError, RouterDescriptorRegistry
from .router import RouterConfigurationError
from .schema_contract import RouterConfigContract, RouterContractError


class IntentAgentConfigurationError(RouterConfigurationError):
    """The public configuration envelope or selected Router config is invalid."""


_PUBLIC_FIELDS = {"schema_version", "mode", "router"}
_ROUTER_FIELDS = {"type", "config"}
_ENV_PLACEHOLDER = re.compile(r"^\$\{([A-Z_][A-Z0-9_]*)\}$")
_PUBLIC_PLACEHOLDERS = frozenset(
    {
        "__YOUR_API_KEY__",
        "__YOUR_BASE_URL__",
        "__YOUR_LLM_PROVIDER__",
        "__YOUR_MODEL_ID__",
        "__YOUR_TOKEN__",
    }
)
_PUBLIC_SAFE_VALUES = frozenset({"/path/to/cert.pem", "OpenAI"})


def _freeze(value: Any) -> Any:
    if isinstance(value, Mapping):
        return MappingProxyType({str(key): _freeze(item) for key, item in value.items()})
    if isinstance(value, list):
        return tuple(_freeze(item) for item in value)
    return value


def _exact_fields(
    value: Mapping[str, Any],
    expected: set[str],
    path: str,
) -> None:
    fields = set(value)
    if fields == expected:
        return
    missing = sorted(expected - fields)
    unknown = sorted(fields - expected)
    details: list[str] = []
    if missing:
        details.append(f"missing {', '.join(missing)}")
    if unknown:
        details.append(f"unknown {', '.join(unknown)}")
    raise IntentAgentConfigurationError(f"{path}: {'; '.join(details)}")


def _resolve_environment(
    value: Any,
    schema: Mapping[str, Any],
    environment: Mapping[str, str],
    path: str,
) -> Any:
    if schema.get("x-env-placeholder") is True:
        if not isinstance(value, str):
            raise IntentAgentConfigurationError(f"{path}: environment placeholder must be a string")
        if value in _PUBLIC_PLACEHOLDERS or value in _PUBLIC_SAFE_VALUES:
            return value
        matched = _ENV_PLACEHOLDER.fullmatch(value)
        if matched is None:
            raise IntentAgentConfigurationError(f"{path}: value must use ${{ENV_NAME}} or a public placeholder")
        variable = matched.group(1)
        if variable not in environment:
            raise IntentAgentConfigurationError(f"{path}: required environment variable is missing")
        return environment[variable]

    if isinstance(value, Mapping):
        properties = schema.get("properties", {})
        return {
            key: _resolve_environment(
                item,
                properties.get(key, {}),
                environment,
                f"{path}.{key}",
            )
            for key, item in value.items()
        }
    if isinstance(value, list):
        item_schema = schema.get("items", {})
        return [
            _resolve_environment(item, item_schema, environment, f"{path}[{index}]") for index, item in enumerate(value)
        ]
    return copy.deepcopy(value)


@dataclass(frozen=True, slots=True)
class IntentAgentConfiguration:
    """Validated runtime selection with an immutable resolved Router config."""

    schema_version: str
    mode: IntentMode
    router_type: str
    contract_version: str
    router_config: Mapping[str, Any]


class IntentAgentConfigLoader:
    """Validate the public envelope against the selected Router contract."""

    def __init__(
        self,
        registry: RouterDescriptorRegistry,
        *,
        supported_schema_version: str = "1",
    ) -> None:
        self._registry = registry
        self._supported_schema_version = supported_schema_version
        self._contracts: dict[str, RouterConfigContract] = {}

    def _contract(self, router_type: str) -> RouterConfigContract:
        if router_type not in self._contracts:
            try:
                descriptor = self._registry.get(router_type)
                self._contracts[router_type] = RouterConfigContract.from_descriptor(descriptor)
            except (RouterDescriptorError, RouterContractError) as exc:
                raise IntentAgentConfigurationError(str(exc)) from exc
        return self._contracts[router_type]

    def load(
        self,
        value: Mapping[str, Any],
        *,
        environment: Mapping[str, str] | None = None,
    ) -> IntentAgentConfiguration:
        if not isinstance(value, Mapping):
            raise IntentAgentConfigurationError("$: configuration must be an object")
        _exact_fields(value, _PUBLIC_FIELDS, "$")

        schema_version = value["schema_version"]
        if not isinstance(schema_version, str) or schema_version != self._supported_schema_version:
            raise IntentAgentConfigurationError("$.schema_version: unsupported version")

        raw_mode = value["mode"]
        if not isinstance(raw_mode, str):
            raise IntentAgentConfigurationError("$.mode: mode must be a string")
        try:
            mode = IntentMode(raw_mode.replace("-", "_").upper())
        except ValueError as exc:
            raise IntentAgentConfigurationError("$.mode: unsupported mode") from exc

        router = value["router"]
        if not isinstance(router, Mapping):
            raise IntentAgentConfigurationError("$.router: router must be an object")
        _exact_fields(router, _ROUTER_FIELDS, "$.router")

        router_type = router["type"]
        if not isinstance(router_type, str) or not router_type.strip():
            raise IntentAgentConfigurationError("$.router.type: type must be a non-empty string")
        raw_router_config = router["config"]
        if not isinstance(raw_router_config, Mapping):
            raise IntentAgentConfigurationError("$.router.config: config must be an object")

        contract = self._contract(router_type)
        if contract.descriptor.contract_version != schema_version:
            raise IntentAgentConfigurationError("$.schema_version: incompatible Router contract version")
        try:
            validated = contract.validate(raw_router_config)
        except RouterContractError as exc:
            raise IntentAgentConfigurationError(str(exc)) from exc

        resolved = _resolve_environment(
            validated,
            contract.schema,
            environment or {},
            "$.router.config",
        )
        return IntentAgentConfiguration(
            schema_version=schema_version,
            mode=mode,
            router_type=router_type,
            contract_version=contract.descriptor.contract_version,
            router_config=_freeze(resolved),
        )
