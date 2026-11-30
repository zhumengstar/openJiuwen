from __future__ import annotations

import shutil
from pathlib import Path

import pytest
import yaml
from intent_agent.descriptor import (
    RouterDescriptor,
    RouterDescriptorError,
    RouterDescriptorRegistry,
)

FIXTURE_ROOT = Path(__file__).parent / "fixtures" / "routers"


def _copy_valid(tmp_path: Path, name: str = "valid") -> Path:
    destination = tmp_path / name
    shutil.copytree(FIXTURE_ROOT / "valid", destination)
    return destination


def _descriptor_value(router_root: Path) -> dict[str, object]:
    return yaml.safe_load((router_root / "router-descriptor.yaml").read_text(encoding="utf-8"))


def _write_descriptor(router_root: Path, value: dict[str, object]) -> None:
    (router_root / "router-descriptor.yaml").write_text(
        yaml.safe_dump(value, sort_keys=False),
        encoding="utf-8",
    )


def test_discovers_valid_descriptor_without_importing_implementation() -> None:
    registry = RouterDescriptorRegistry.discover(FIXTURE_ROOT)

    assert registry.registered_types == ("valid",)
    descriptor = registry.get("valid")
    assert descriptor.contract_version == "1"
    assert descriptor.schema_path.name == "config.schema.json"
    assert descriptor.template_path.name == "config.template.yaml"
    assert descriptor.implementation_path.name == "implementation"


def test_rejects_duplicate_type() -> None:
    router_root = FIXTURE_ROOT / "valid"
    with pytest.raises(RouterDescriptorError, match="duplicate Router Type: valid"):
        RouterDescriptorRegistry.from_directories([router_root, router_root])


def test_rejects_directory_identity_mismatch(tmp_path: Path) -> None:
    router_root = _copy_valid(tmp_path, "renamed")
    with pytest.raises(RouterDescriptorError, match="must match Router directory"):
        RouterDescriptor.from_directory(router_root)


@pytest.mark.parametrize(
    ("field", "value", "message"),
    [
        ("schema", "missing.json", "schema resource is missing"),
        ("schema", "../outside.json", "schema escapes"),
        ("schema", "C:/absolute.json", "schema must be relative"),
    ],
)
def test_rejects_missing_or_unconfined_resource(
    tmp_path: Path,
    field: str,
    value: str,
    message: str,
) -> None:
    router_root = _copy_valid(tmp_path)
    (tmp_path / "outside.json").write_text("{}", encoding="utf-8")
    descriptor = _descriptor_value(router_root)
    descriptor[field] = value
    _write_descriptor(router_root, descriptor)

    with pytest.raises(RouterDescriptorError, match=message):
        RouterDescriptor.from_directory(router_root)


def test_rejects_unknown_descriptor_field(tmp_path: Path) -> None:
    router_root = _copy_valid(tmp_path)
    descriptor = _descriptor_value(router_root)
    descriptor["entrypoint"] = "implementation:Router"
    _write_descriptor(router_root, descriptor)

    with pytest.raises(RouterDescriptorError, match="unknown entrypoint"):
        RouterDescriptor.from_directory(router_root)


def test_missing_registry_lookup_is_explicit() -> None:
    registry = RouterDescriptorRegistry.discover(FIXTURE_ROOT)
    with pytest.raises(RouterDescriptorError, match="not registered: absent"):
        registry.get("absent")
