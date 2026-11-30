"""Trusted local Router descriptor discovery without importing implementations."""

from __future__ import annotations

from collections.abc import Iterable, Iterator, Mapping
from dataclasses import dataclass
from pathlib import Path
from types import MappingProxyType
from typing import Any

import yaml  # type: ignore[import-untyped]


class RouterDescriptorError(ValueError):
    """A Router descriptor or discovery root violates the public contract."""


_DESCRIPTOR_NAME = "router-descriptor.yaml"
_DESCRIPTOR_FIELDS = {
    "type",
    "contract_version",
    "schema",
    "template",
    "implementation",
}


def _non_blank(value: object, field: str, descriptor_path: Path) -> str:
    if not isinstance(value, str) or not value.strip():
        raise RouterDescriptorError(f"{descriptor_path}: {field} must be a non-empty string")
    return value


def _resource_path(
    router_root: Path,
    raw_value: object,
    field: str,
    *,
    require_directory: bool,
) -> Path:
    descriptor_path = router_root / _DESCRIPTOR_NAME
    relative = Path(_non_blank(raw_value, field, descriptor_path))
    if relative.is_absolute():
        raise RouterDescriptorError(f"{descriptor_path}: {field} must be relative")

    resolved_root = router_root.resolve()
    resolved = (resolved_root / relative).resolve()
    if not resolved.is_relative_to(resolved_root):
        raise RouterDescriptorError(f"{descriptor_path}: {field} escapes the Router directory")
    if not resolved.exists():
        raise RouterDescriptorError(f"{descriptor_path}: {field} resource is missing")
    if require_directory and not resolved.is_dir():
        raise RouterDescriptorError(f"{descriptor_path}: {field} must be a directory")
    if not require_directory and not resolved.is_file():
        raise RouterDescriptorError(f"{descriptor_path}: {field} must be a file")
    return resolved


def _load_descriptor_mapping(path: Path) -> Mapping[str, Any]:
    try:
        loaded = yaml.safe_load(path.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError) as exc:
        raise RouterDescriptorError(f"{path}: descriptor cannot be read") from exc
    if not isinstance(loaded, Mapping):
        raise RouterDescriptorError(f"{path}: descriptor must be an object")
    return loaded


@dataclass(frozen=True, slots=True)
class RouterDescriptor:
    """Validated paths and identity for one locally installed Router Type."""

    router_type: str
    contract_version: str
    router_root: Path
    schema_path: Path
    template_path: Path
    implementation_path: Path

    @classmethod
    def from_directory(cls, router_root: Path | str) -> RouterDescriptor:
        root = Path(router_root).resolve()
        descriptor_path = root / _DESCRIPTOR_NAME
        if not root.is_dir() or not descriptor_path.is_file():
            raise RouterDescriptorError(f"{descriptor_path}: Router directory or descriptor is missing")

        value = _load_descriptor_mapping(descriptor_path)
        fields = set(value)
        if fields != _DESCRIPTOR_FIELDS:
            missing = sorted(_DESCRIPTOR_FIELDS - fields)
            unknown = sorted(fields - _DESCRIPTOR_FIELDS)
            details: list[str] = []
            if missing:
                details.append(f"missing {', '.join(missing)}")
            if unknown:
                details.append(f"unknown {', '.join(unknown)}")
            raise RouterDescriptorError(f"{descriptor_path}: {'; '.join(details)}")

        router_type = _non_blank(value["type"], "type", descriptor_path)
        if router_type != root.name:
            raise RouterDescriptorError(f"{descriptor_path}: type must match Router directory name")
        contract_version = _non_blank(
            value["contract_version"],
            "contract_version",
            descriptor_path,
        )
        return cls(
            router_type=router_type,
            contract_version=contract_version,
            router_root=root,
            schema_path=_resource_path(
                root,
                value["schema"],
                "schema",
                require_directory=False,
            ),
            template_path=_resource_path(
                root,
                value["template"],
                "template",
                require_directory=False,
            ),
            implementation_path=_resource_path(
                root,
                value["implementation"],
                "implementation",
                require_directory=True,
            ),
        )


class RouterDescriptorRegistry:
    """Immutable registry discovered from trusted local Router directories."""

    def __init__(self, descriptors: Mapping[str, RouterDescriptor]) -> None:
        self._descriptors = MappingProxyType(dict(descriptors))

    @classmethod
    def from_directories(
        cls,
        router_directories: Iterable[Path | str],
    ) -> RouterDescriptorRegistry:
        descriptors: dict[str, RouterDescriptor] = {}
        for directory in router_directories:
            descriptor = RouterDescriptor.from_directory(directory)
            if descriptor.router_type in descriptors:
                raise RouterDescriptorError(f"duplicate Router Type: {descriptor.router_type}")
            descriptors[descriptor.router_type] = descriptor
        return cls(descriptors)

    @classmethod
    def discover(cls, routers_root: Path | str) -> RouterDescriptorRegistry:
        root = Path(routers_root).resolve()
        if not root.is_dir():
            raise RouterDescriptorError(f"{root}: Router discovery root is missing")
        directories = sorted(
            (child for child in root.iterdir() if child.is_dir() and (child / _DESCRIPTOR_NAME).is_file()),
            key=lambda child: child.name,
        )
        return cls.from_directories(directories)

    def get(self, router_type: str) -> RouterDescriptor:
        try:
            return self._descriptors[router_type]
        except KeyError as exc:
            raise RouterDescriptorError(f"Router Type is not registered: {router_type}") from exc

    @property
    def registered_types(self) -> tuple[str, ...]:
        return tuple(self._descriptors)

    def __iter__(self) -> Iterator[RouterDescriptor]:
        return iter(self._descriptors.values())
